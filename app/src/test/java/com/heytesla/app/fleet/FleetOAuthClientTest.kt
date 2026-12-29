package com.heytesla.app.fleet

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.crypto.KeyGenerator

class FleetOAuthClientTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var tokenStore: FleetTokenStore
    private var wallClock = 1_700_000_000_000L

    private val config = FleetConfig(
        clientId = "client-id-12345678",
        clientSecret = "client-secret-12345678",
        domain = "owner.example.com",
    )

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        tokenStore = FleetTokenStore(tempFolder.newFolder("oauth"), { key }, {})
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun newClient() = FleetOAuthClient(
        tokenStore = tokenStore,
        httpClient = OkHttpClient(),
        wallClockMs = { wallClock },
        tokenUrlOverride = server.url("/oauth2/v3/token").toString(),
        fleetBaseUrlOverride = server.url("").toString().trimEnd('/'),
    )

    @Test
    fun pkceAuthorizeAndCodeExchangePersistsTokensAndRejectsWrongState() = runBlocking {
        val client = newClient()
        val authUrl = client.createAuthorizationUrl(config).toHttpUrl()
        assertEquals("code", authUrl.queryParameter("response_type"))
        assertEquals("S256", authUrl.queryParameter("code_challenge_method"))
        assertNotNull(authUrl.queryParameter("code_challenge"))
        val state = requireNotNull(authUrl.queryParameter("state"))

        // state 불일치 거절
        val wrong = client.exchangeAuthorizationCode("auth-code-1", "wrong-state", null)
        assertTrue(wrong is FleetTokenResult.ReloginRequired)

        // 정상 교환
        val authUrl2 = client.createAuthorizationUrl(config).toHttpUrl()
        val state2 = requireNotNull(authUrl2.queryParameter("state"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"acc-1","refresh_token":"ref-1","expires_in":3600}""",
            ),
        )
        val exchanged = client.exchangeAuthorizationCode("auth-code-2", state2, null)
        assertEquals(FleetTokenResult.Valid("acc-1", refreshed = true), exchanged)
        assertEquals("ref-1", tokenStore.read()?.refreshToken)
        val reqBody = server.takeRequest().body.readUtf8()
        assertTrue(reqBody.contains("grant_type=authorization_code"))
        assertTrue(reqBody.contains("code_verifier="))
    }

    @Test
    fun proactiveRefreshSerializesConcurrentCallersAndRotatesRefreshTokenAtomically() = runBlocking {
        val client = newClient()
        // 만료 10분 전 (사전 갱신 임계치 15분 이내)
        tokenStore.save(FleetTokens("acc-old", "ref-old", wallClock + 10 * 60_000L))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"acc-new","refresh_token":"ref-rotated","expires_in":28800}""",
            ),
        )

        val results = (1..4).map { async { client.validAccessToken(config) } }.awaitAll()
        assertEquals(1, server.requestCount)
        assertTrue(results.all { (it as? FleetTokenResult.Valid)?.accessToken == "acc-new" })
        assertEquals("ref-rotated", tokenStore.read()?.refreshToken)
    }

    @Test
    fun invalidGrantClearsTokensFailClosed() = runBlocking {
        val client = newClient()
        tokenStore.save(FleetTokens("acc-old", "ref-revoked", wallClock + 5 * 60_000L))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"invalid_grant"}"""))

        val result = client.validAccessToken(config)
        assertTrue(result is FleetTokenResult.ReloginRequired)
        assertNull(tokenStore.read())
    }

    @Test
    fun partnerDomainRegistrationPostsClientCredentialsAndDomain() = runBlocking {
        val client = newClient()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"access_token":"partner-tok"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"response":{"domain":"owner.example.com"}}"""))

        val res = client.registerPartnerDomain(config)
        assertEquals(PartnerRegistrationResult.Registered, res)
        val first = server.takeRequest()
        assertTrue(first.body.readUtf8().contains("grant_type=client_credentials"))
        val second = server.takeRequest()
        assertEquals("/api/1/partner_accounts", second.path)
        assertEquals("Bearer partner-tok", second.getHeader("Authorization"))
        assertTrue(second.body.readUtf8().contains("owner.example.com"))
    }
}
