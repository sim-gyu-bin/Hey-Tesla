package com.heytesla.app.fleet

import com.boltfortesla.teslafleetsdk.TeslaFleetApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class FleetConfigAndTokenStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun testKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun fleetConfigValidationNormalizesDomainAndRedactsToString() {
        val parsed = FleetConfig.parse(
            clientId = "  test-client-id-12345  ",
            clientSecret = "  test-secret-abcdef12345  ",
            domain = "https://MyUser.GitHub.io/",
            region = TeslaFleetApi.Region.NA_APAC,
        )
        assertNotNull(parsed)
        assertEquals("myuser.github.io", parsed!!.domain)
        assertEquals("heytesla://oauth/callback", parsed.redirectUri)
        assertEquals("FleetConfig(REDACTED)", parsed.toString())
        assertFalse(parsed.toString().contains("test-secret"))

        assertNull(FleetConfig.parse("short", "test-secret-abcdef12345", "example.com"))
        assertNull(FleetConfig.parse("valid-client-id", "short", "example.com"))
        assertNull(FleetConfig.parse("valid-client-id", "valid-secret-12345", "invalid host"))
        assertNull(FleetConfig.parse("valid-client-id", "valid-secret-12345", "example.com", "http://insecure.example"))
    }

    @Test
    fun configStoreEncryptsAtomicallyAndRejectsTamperedCiphertext() {
        val root = tempFolder.newFolder("cfg")
        var secret: SecretKey? = testKey()
        val store = FleetConfigStore(root, { secret ?: testKey().also { secret = it } }, { secret = null })

        assertEquals(FleetConfigStatus.UNCONFIGURED, store.status().first)
        val input = FleetConfig("client-id-12345678", "super-secret-value-9999", "owner.example.com")
        assertTrue(store.save(input))

        val diskFile = File(root, "tesla-fleet-config-v1.enc")
        assertTrue(diskFile.isFile)
        val raw = diskFile.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(raw.contains("super-secret-value-9999"))
        assertFalse(raw.contains("client-id-12345678"))

        val (status, loaded) = store.status()
        assertEquals(FleetConfigStatus.READY, status)
        assertEquals(input, loaded)

        // 1비트 변조 시 GCM 인증 실패(평문 fallback 없음)
        val tampered = diskFile.readBytes().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        diskFile.writeBytes(tampered)
        assertEquals(FleetConfigStatus.UNREADABLE, store.status().first)

        // 삭제 시 암호문과 키 제거
        assertTrue(store.save(null))
        assertFalse(diskFile.exists())
        assertEquals(FleetConfigStatus.UNCONFIGURED, store.status().first)
    }

    @Test
    fun tokenAndSessionStoresRoundTripAndRedact() {
        val root = tempFolder.newFolder("tok")
        val key1 = testKey()
        val key2 = testKey()
        val tokenStore = FleetTokenStore(root, { key1 }, {})
        val sessionStore = FleetSessionCacheStore(root, { key2 }, {})

        val tokens = FleetTokens("access-token-123", "refresh-token-456", 1_900_000_000_000L)
        assertEquals("FleetTokens(REDACTED)", tokens.toString())
        assertTrue(tokenStore.save(tokens))
        assertEquals(tokens, tokenStore.read())
        assertFalse(File(root, "tesla-fleet-tokens-v1.enc").readBytes().toString(Charsets.ISO_8859_1).contains("refresh-token-456"))

        assertTrue(sessionStore.save("base64-session-payload"))
        assertEquals("base64-session-payload", sessionStore.read())
        assertFalse(File(root, "tesla-fleet-session-v1.enc").readBytes().toString(Charsets.ISO_8859_1).contains("base64-session-payload"))
    }
}
