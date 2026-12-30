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
import java.util.Base64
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

    private fun newClient(onRefreshedScopes: (List<String>) -> Unit = {}) = FleetOAuthClient(
        onRefreshedScopes = onRefreshedScopes,
        tokenStore = tokenStore,
        httpClient = OkHttpClient(),
        wallClockMs = { wallClock },
        tokenUrlOverride = server.url("/oauth2/v3/token").toString(),
        fleetBaseUrlOverride = server.url("").toString().trimEnd('/'),
    )

    private fun syntheticJwt(payload: String): String {
        fun encode(text: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())
        return "${encode("""{"alg":"RS256"}""")}.${encode(payload)}.${encode("fixture")}"
    }

    @Test
    fun diagnosticScopesOnlyIncludeRecognizedClaimsWithoutDuplicatesOrTokenText() {
        val token = syntheticJwt(
            """{"scp":["vehicle_device_data","vehicle_location",false,"private",null,"vehicle_cmds",
            "vehicle_location",{"value":"user_data"}],"scope":"energy_cmds","sub":"openid","email":"offline_access","aud":"energy_device_data"}""",
        )
        val valid = FleetTokenResult.Valid(token, refreshed = true)
        assertEquals(listOf("vehicle_device_data", "vehicle_location", "vehicle_cmds"), valid.grantedScopes)
        assertTrue(!valid.toString().contains(token))
        assertEquals(
            listOf("openid", "offline_access", "user_data", "vehicle_charging_cmds", "energy_device_data", "energy_cmds"),
            extractGrantedScopes(syntheticJwt("""{"scope":"openid  offline_access user_data vehicle_charging_cmds energy_device_data energy_cmds other"}""")),
        )
    }

    @Test
    fun opaqueMalformedAndMissingScopeClaimsAreUnconfirmed() {
        for (token in listOf("", "opaque", "x.!.y", "x.a.y", syntheticJwt("{"), syntheticJwt("{}") + ".extra",
            syntheticJwt("""{"sub":"vehicle_location","scp":false,"scope":["openid"]}"""),
            syntheticJwt("""{"scp":["vehicle_location.extra","VEHICLE_CMDS","openid "] }"""),
            syntheticJwt("""{"scp":["openid"]} trailing"""))) {
            assertTrue(extractGrantedScopes(token).isEmpty())
        }
    }

    @Test
    fun rotationPublishesOnlyNewGrantsAndClearsThemWhenRefreshIsRevoked() = runBlocking {
        val received = mutableListOf<List<String>>()
        val client = newClient { received.add(it) }
        val previous = syntheticJwt("""{"scp":["vehicle_device_data"]}""")
        tokenStore.save(FleetTokens(previous, "ref-old", wallClock + 3_600_000L))
        val restored = client.validAccessToken(config) as FleetTokenResult.Valid
        assertEquals(listOf("vehicle_device_data"), restored.grantedScopes)
        val rotated = syntheticJwt("""{"scp":["vehicle_location","unknown"]}""")
        server.enqueue(MockResponse().setBody("""{"access_token":"$rotated","refresh_token":"rotated","expires_in":3600}"""))
        client.validAccessToken(config, forceRefresh = true)
        assertEquals(listOf(listOf("vehicle_location")), received)
        server.enqueue(MockResponse().setResponseCode(401))
        client.validAccessToken(config, forceRefresh = true)
        assertTrue(received.last().isEmpty())
    }

    @Test
    fun pkceAuthorizeAndCodeExchangePersistsTokensAndRejectsWrongState() = runBlocking {
        val client = newClient()
        val authUrl = client.createAuthorizationUrl(config).toHttpUrl()
        assertEquals("code", authUrl.queryParameter("response_type"))
        assertEquals("true", authUrl.queryParameter("prompt_missing_scopes"))
        assertEquals("true", authUrl.queryParameter("require_requested_scopes"))
        assertEquals("openid offline_access vehicle_device_data vehicle_location vehicle_cmds", authUrl.queryParameter("scope"))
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
    fun overlappingUnauthorizedReadsReuseRotationAndStaleFailureCannotClearNewToken() = runBlocking {
        val client = newClient()
        tokenStore.save(FleetTokens("old", "original", wallClock + 3_600_000L))
        server.enqueue(MockResponse().setBody("""{"access_token":"new","refresh_token":"next","expires_in":3600}"""))
        val results = List(2) {
            async { client.validAccessToken(config, forceRefresh = true, rejectedAccessToken = "old") }
        }.awaitAll()
        assertEquals(1, server.requestCount)
        assertTrue(results.all { it is FleetTokenResult.Valid && it.accessToken == "new" })
        client.clearSession("old")
        assertTrue(tokenStore.read()?.refreshToken == "next")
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
        val form = first.body.readUtf8().split('&').associate {
            it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        assertEquals("client_credentials", form["grant_type"])
        assertEquals("openid vehicle_device_data vehicle_location vehicle_cmds", form["scope"])
        val second = server.takeRequest()
        assertEquals("/api/1/partner_accounts", second.path)
        assertEquals("Bearer partner-tok", second.getHeader("Authorization"))
        assertTrue(second.body.readUtf8().contains("owner.example.com"))
    }
}
