package com.heytesla.app.fleet

import com.boltfortesla.teslafleetsdk.TeslaFleetApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

sealed interface FleetTokenResult {
    data class Valid(val accessToken: String, val refreshed: Boolean) : FleetTokenResult
    data class ReloginRequired(val reason: String) : FleetTokenResult
    data class TransientFailure(val reason: String) : FleetTokenResult
}

sealed interface PartnerRegistrationResult {
    data object Registered : PartnerRegistrationResult
    data class Failed(val reason: String) : PartnerRegistrationResult
}

/**
 * 서버 중계 없는 직접 Tesla OAuth 2.0 Authorization Code + PKCE(S256) + Refresh Token Rotation 클라이언트.
 * - 단일 Mutex로 동시 토큰 갱신 경쟁을 직렬화한다.
 * - 회전된 refresh_token은 반환 전 반드시 원자 저장한다.
 * - 401/403/invalid_grant에서는 fail-closed로 저장 토큰을 제거하고 재로그인을 요구한다.
 */
internal class FleetOAuthClient(
    private val tokenStore: FleetTokenStore,
    private val httpClient: OkHttpClient,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
    private val monotonicMs: () -> Long = System::nanoTime,
    private val authorizeBaseUrl: String = OFFICIAL_AUTHORIZE_URL,
    private val tokenUrlOverride: String? = null,
    private val fleetBaseUrlOverride: String? = null,
) {
    private data class PendingAuth(
        val state: String,
        val codeVerifier: String,
        val createdAtMs: Long,
        val config: FleetConfig,
    )

    private val refreshMutex = Mutex()
    private val random = SecureRandom()

    @Volatile
    private var pendingAuth: PendingAuth? = null

    @Volatile
    private var cachedTokens: FleetTokens? = null

    fun createAuthorizationUrl(config: FleetConfig): String {
        val state = randomBase64Url(32)
        val verifier = randomBase64Url(48)
        val challenge = sha256Base64Url(verifier)
        pendingAuth = PendingAuth(state, verifier, nowMs(), config)
        return authorizeBaseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", config.clientId)
            .addQueryParameter("redirect_uri", config.redirectUri)
            .addQueryParameter("scope", OAUTH_SCOPES)
            .addQueryParameter("state", state)
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
            .build()
            .toString()
    }

    fun clearPendingAuth() {
        pendingAuth = null
    }

    suspend fun exchangeAuthorizationCode(code: String?, state: String?, error: String?): FleetTokenResult {
        if (!error.isNullOrBlank()) {
            pendingAuth = null
            return FleetTokenResult.ReloginRequired("OAUTH_DENIED")
        }
        val pending = pendingAuth
        pendingAuth = null
        if (pending == null || code.isNullOrBlank() || state.isNullOrBlank()) {
            return FleetTokenResult.ReloginRequired("OAUTH_STATE_MISSING")
        }
        if (nowMs() - pending.createdAtMs !in 0L..AUTH_EXPIRY_MS) {
            return FleetTokenResult.ReloginRequired("OAUTH_STATE_EXPIRED")
        }
        if (!MessageDigest.isEqual(pending.state.toByteArray(Charsets.US_ASCII), state.toByteArray(Charsets.US_ASCII))) {
            return FleetTokenResult.ReloginRequired("OAUTH_STATE_MISMATCH")
        }

        val config = pending.config
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("client_id", config.clientId)
            .add("client_secret", config.clientSecret)
            .add("code", code)
            .add("code_verifier", pending.codeVerifier)
            .add("redirect_uri", config.redirectUri)
            .add("audience", fleetBaseUrl(config.region))
            .build()

        return refreshMutex.withLock {
            requestToken(tokenUrl(config.region), form, fallbackRefreshToken = null, isRefresh = false)
        }
    }

    suspend fun validAccessToken(config: FleetConfig, forceRefresh: Boolean = false): FleetTokenResult =
        refreshMutex.withLock {
            val current = cachedTokens ?: try {
                tokenStore.read()?.also { cachedTokens = it }
            } catch (_: Exception) {
                return@withLock FleetTokenResult.ReloginRequired("TOKEN_STORE_UNREADABLE")
            } ?: return@withLock FleetTokenResult.ReloginRequired("NOT_SIGNED_IN")

            val now = wallClockMs()
            if (!forceRefresh && current.expiresAtEpochMs - now > PROACTIVE_REFRESH_MARGIN_MS) {
                return@withLock FleetTokenResult.Valid(current.accessToken, refreshed = false)
            }

            val form = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("client_id", config.clientId)
                .add("refresh_token", current.refreshToken)
                .build()
            requestToken(tokenUrl(config.region), form, fallbackRefreshToken = current.refreshToken, isRefresh = true)
        }

    fun clearSession() {
        pendingAuth = null
        cachedTokens = null
        tokenStore.save(null)
    }

    /**
     * Tesla Fleet API 최초 1회 파트너 도메인 등록(`POST /api/1/partner_accounts`).
     * 공개키가 `https://<domain>/.well-known/appspecific/com.tesla.3p.public-key.pem`에 올라간 뒤 호출한다.
     */
    suspend fun registerPartnerDomain(config: FleetConfig): PartnerRegistrationResult = withContext(Dispatchers.IO) {
        try {
            val tokenForm = FormBody.Builder()
                .add("grant_type", "client_credentials")
                .add("client_id", config.clientId)
                .add("client_secret", config.clientSecret)
                .add("scope", PARTNER_SCOPES)
                .add("audience", fleetBaseUrl(config.region))
                .build()
            val tokenReq = Request.Builder().url(tokenUrl(config.region)).post(tokenForm).build()
            val partnerAccessToken = httpClient.newCall(tokenReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext PartnerRegistrationResult.Failed("PARTNER_TOKEN_HTTP_${resp.code}")
                }
                val json = JSONObject(body)
                json.optString("access_token").takeIf(String::isNotBlank)
                    ?: return@withContext PartnerRegistrationResult.Failed("PARTNER_TOKEN_EMPTY")
            }

            val payload = JSONObject().put("domain", config.domain).toString()
            val registerReq = Request.Builder()
                .url("${fleetBaseUrl(config.region)}/api/1/partner_accounts")
                .header("Authorization", "Bearer $partnerAccessToken")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            httpClient.newCall(registerReq).execute().use { resp ->
                if (resp.isSuccessful) PartnerRegistrationResult.Registered
                else PartnerRegistrationResult.Failed("PARTNER_REGISTER_HTTP_${resp.code}")
            }
        } catch (_: Exception) {
            PartnerRegistrationResult.Failed("PARTNER_REGISTER_NETWORK_ERROR")
        }
    }

    private suspend fun requestToken(
        url: String,
        form: FormBody,
        fallbackRefreshToken: String?,
        isRefresh: Boolean,
    ): FleetTokenResult = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder().url(url).post(form).build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.code == 401 || response.code == 403 ||
                    (response.code == 400 && body.contains("invalid_grant", ignoreCase = true))
                ) {
                    if (isRefresh) {
                        cachedTokens = null
                        tokenStore.save(null)
                    }
                    return@withContext FleetTokenResult.ReloginRequired("AUTH_HTTP_${response.code}")
                }
                if (!response.isSuccessful) {
                    return@withContext FleetTokenResult.TransientFailure("TOKEN_HTTP_${response.code}")
                }
                val json = JSONObject(body)
                val access = json.optString("access_token").takeIf(String::isNotBlank)
                    ?: return@withContext FleetTokenResult.TransientFailure("TOKEN_ACCESS_MISSING")
                val refresh = json.optString("refresh_token").takeIf(String::isNotBlank)
                    ?: fallbackRefreshToken
                    ?: return@withContext FleetTokenResult.ReloginRequired("TOKEN_REFRESH_MISSING")
                val expiresInSec = json.optLong("expires_in", 28_800L).coerceAtLeast(60L)
                val tokens = FleetTokens(
                    accessToken = access,
                    refreshToken = refresh,
                    expiresAtEpochMs = wallClockMs() + expiresInSec * 1_000L,
                )
                if (!tokenStore.save(tokens)) {
                    return@withContext FleetTokenResult.TransientFailure("TOKEN_SAVE_FAILED")
                }
                cachedTokens = tokens
                FleetTokenResult.Valid(tokens.accessToken, refreshed = true)
            }
        } catch (_: Exception) {
            FleetTokenResult.TransientFailure("TOKEN_NETWORK_ERROR")
        }
    }

    private fun tokenUrl(region: TeslaFleetApi.Region): String =
        tokenUrlOverride ?: "${region.authBaseUrl}/oauth2/v3/token"

    private fun fleetBaseUrl(region: TeslaFleetApi.Region): String =
        fleetBaseUrlOverride ?: region.baseUrl

    private fun nowMs(): Long = monotonicMs() / 1_000_000L

    private fun randomBase64Url(bytes: Int): String {
        val raw = ByteArray(bytes)
        random.nextBytes(raw)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    private fun sha256Base64Url(input: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hash)
    }

    companion object {
        const val OFFICIAL_AUTHORIZE_URL = "https://auth.tesla.com/oauth2/v3/authorize"
        const val OAUTH_SCOPES = "openid offline_access vehicle_device_data vehicle_cmds"
        const val PARTNER_SCOPES = "openid vehicle_device_data vehicle_cmds"
        const val PROACTIVE_REFRESH_MARGIN_MS = 15L * 60_000L
        const val AUTH_EXPIRY_MS = 10L * 60_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
