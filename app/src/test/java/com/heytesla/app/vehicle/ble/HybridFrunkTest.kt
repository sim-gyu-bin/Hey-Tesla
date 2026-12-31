package com.heytesla.app.vehicle.ble

import com.google.protobuf.ByteString
import com.tesla.generated.signatures.Signatures
import com.tesla.generated.universalmessage.UniversalMessage
import com.tesla.generated.vcsec.Vcsec
import java.io.ByteArrayOutputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class HybridFrunkTest {
    @Test fun connectedGattPrefersNameSkipsClassicAndScansOnlyAfterAllMisses() = runBlocking {
        val calls = mutableListOf<String>()
        suspend fun select(hit: String?) = selectBleLink(
            connected = listOf("watch", "classic", "match", "other"),
            classic = { it == "classic" },
            nameMatches = { it == "match" },
            probe = { device -> calls.add(device); device.takeIf { it == hit } },
            scan = { calls.add("scan"); "scan" },
        )
        assertEquals("match", select("match"))
        assertEquals(listOf("match"), calls)
        calls.clear()
        assertEquals("other", select("other"))
        assertEquals(listOf("match", "watch", "other"), calls)
        calls.clear()
        assertEquals("scan", select(null))
        assertEquals(listOf("match", "watch", "other", "scan"), calls)
    }

    @Test fun softwareScanAcceptsOnlyRecentConnectableMatchingAdvertisements() {
        val now = 5_000_000_000L
        assertTrue(matchesAdvertisement(now, now - 2_000_000_000L, true, "car", "car"))
        assertTrue(matchesAdvertisement(now, now + 1, true, "car", "car"))
        assertFalse(matchesAdvertisement(now, now - 2_000_000_001L, true, "car", "car"))
        assertFalse(matchesAdvertisement(now, now, false, "car", "car"))
        assertFalse(matchesAdvertisement(now, now, true, null, "car"))
        assertFalse(matchesAdvertisement(now, now, true, "other", "car"))
    }

    @Test fun advertisedNameAndFragmentedFrames() {
        assertEquals("Sc1f6ea8523102b1bC", TeslaBleAdvertisement.localName("0".repeat(17)))
        assertNull(TeslaBleAdvertisement.localName("invalid"))
        val decoder = TeslaBleFrameDecoder()
        val bytes = ByteArray(300) { it.toByte() }
        val encoded = frame(bytes)
        assertArrayEquals(byteArrayOf(1, 44), encoded.copyOf(2))
        assertTrue(decoder.append(encoded.copyOf(1)).isEmpty())
        val frames = decoder.append(encoded.copyOfRange(1, encoded.size) + frame(byteArrayOf(7)))
        assertArrayEquals(bytes, frames.first())
        assertArrayEquals(byteArrayOf(7), frames.last())
    }

    private fun drive(gear: String?, moving: Boolean = false) =
        VehicleStatusSnapshot(true, gear, true, false, null, null, 1000, moving)

    @Test fun asleepClosedUsesOnlyFreshBodyAndDoesNotInventPark() = runBlocking {
        var writes = 0
        val result = BleAttempt({ 5000 }, { true }).execute { a ->
            a.authorize(Body(2, 0, 1000), { fail("unexpected DRIVE"); null }) { deadline ->
                assertEquals(6000L, deadline)
                a.beforeWrite(true)
                writes++
            }
        }
        assertTrue(result is FrunkCommandResult.Acknowledged)
        assertEquals(1, writes)
        val state = requireNotNull(result.diagnostic.snapshot)
        assertEquals("asleep", state.onlineState)
        assertEquals(1000L, state.observedElapsedMs)
        assertEquals(false, state.frontTrunkOpen)
        assertNull(state.locked)
        assertFalse(state.driveStatePresent)
        assertNull(state.shiftState)
        assertFalse(state.speedPresent)
    }

    @Test fun asleepStaleFutureOpenOrUnknownNeverWritesOrFallsBack() = runBlocking {
        for ((body, reason) in listOf(
            Body(2, 0, 999) to "DRIVE_STATE_UNAVAILABLE",
            Body(2, 0, 1999) to "DRIVE_STATE_UNAVAILABLE", // 999 ms만 남음
            Body(2, 0, 6001) to "DRIVE_STATE_UNAVAILABLE",
            Body(2, 1, 6000) to "FRUNK_ALREADY_OPEN",
            Body(2, 2, 6000) to "FRUNK_ALREADY_OPEN",
            Body(2, 5, 6000) to "FRUNK_ALREADY_OPEN",
            Body(2, null, 6000) to "VEHICLE_STATE_UNAVAILABLE",
            Body(2, 3, 6000) to "VEHICLE_STATE_UNAVAILABLE",
            Body(0, 0, 6000) to "DRIVE_STATE_UNAVAILABLE",
            Body(3, 0, 6000) to "DRIVE_STATE_UNAVAILABLE",
        )) {
            val result = BleAttempt({ 6000 }, { true }).execute { a ->
                a.authorize(body, { fail("unexpected DRIVE"); null }) { fail("unsafe open") }
            }
            assertTrue(result is FrunkCommandResult.Blocked)
            assertEquals(reason, result.diagnostic.reason)
        }
    }

    @Test fun noFallbackForOpenDrivingMovingOrStale() = runBlocking {
        for ((front, state, reason) in listOf(Triple(1, drive("P"), "FRUNK_ALREADY_OPEN"),
            Triple(0, drive("D"), "GEAR_NOT_PARK"), Triple(0, drive("P", true), "GEAR_NOT_PARK"),
            Triple(0, drive("R"), "GEAR_NOT_PARK"), Triple(0, drive("N"), "GEAR_NOT_PARK"),
            Triple(0, drive(null), "DRIVE_STATE_UNAVAILABLE"),
            Triple(0, VehicleStatusSnapshot(false, "P", false, false, null, null, 1000), "DRIVE_STATE_UNAVAILABLE"),
            Triple(0, null, "DRIVE_STATE_UNAVAILABLE"), Triple(null, drive("P"), "VEHICLE_STATE_UNAVAILABLE"))) {
            val result = BleAttempt({ 1000 }, { true }).execute { a ->
                a.authorize(Body(1, front, 1000), { assertEquals(0, front); state }) { fail("unsafe") }
            }
            assertEquals(reason, result.diagnostic.reason)
        }
        val stale = BleAttempt({ 7000 }, { true }).authorize(Body(1, 0, 7000), { drive("P") }) { error("stale") }
        assertEquals("DRIVE_STATE_UNAVAILABLE", stale.diagnostic.reason)
    }

    @Test fun setupFailureStopsAndPostDispatchTimeoutNeverResends() = runBlocking {
        for (phase in listOf("setup", "afterWrite", "asleepAfterWrite", "off")) {
            var current = true
            val result = BleAttempt({ 1000 }, { current }).execute { a ->
                if (phase == "setup") {
                    a.stage = "BLE_SCAN_FAILED"
                    error("scan")
                }
                val sleep = if (phase == "asleepAfterWrite") 2 else 1
                a.authorize(Body(sleep, 0, 1000), { drive("P") }) {
                    if (phase == "off") current = false
                    a.beforeWrite(true)
                    throw java.net.SocketTimeoutException()
                }
            }
            when (phase) {
                "setup" -> {
                    assertTrue(result is FrunkCommandResult.Failed)
                    assertEquals("BLE_SCAN_FAILED", result.diagnostic.reason)
                }
                "off" -> assertTrue(result is FrunkCommandResult.Blocked)
                else -> assertTrue(result is FrunkCommandResult.TimeoutUnknown)
            }
        }
    }

    @Test fun encryptedPeerWaitBodyDriveOnlyWhenAwakeAndSingleAction() = runBlocking {
        for (sleep in listOf(1, 2)) {
            Peer(sleep).use { peer ->
                TeslaBleKeySession(peer, peer.client, "0".repeat(17)) { 1000L }.use { session ->
                    val status = session.status()
                    assertEquals(0, status.front)
                    val result = peer.attempt.authorize(status, session::drive, session::open)
                    assertTrue(result is FrunkCommandResult.Acknowledged)
                    assertEquals(if (sleep == 1) "P" else null, result.diagnostic.snapshot?.shiftState)
                    assertEquals(1, peer.actions)
                    assertEquals(if (sleep == 1) 2 else 1, peer.hellos)
                }
            }
        }
    }

    @Test fun asleepWithOmittedFrontTagOrOmittedClosuresSendsOneAction() = runBlocking {
        for (front in listOf(0, null)) {
            Peer(sleep = 2, front = front).use { peer ->
                TeslaBleKeySession(peer, peer.client, "0".repeat(17)) { 1000L }.use { session ->
                    val body = session.status()
                    assertEquals(0, body.front)
                    val result = peer.attempt.authorize(body, session::drive, session::open)
                    assertTrue(result is FrunkCommandResult.Acknowledged)
                    assertEquals("asleep", result.diagnostic.snapshot?.onlineState)
                    assertEquals(1, peer.hellos)
                    assertEquals(1, peer.actions)
                }
            }
        }
    }

    @Test fun nonClosedFrontOrEmptyVehicleStatusNeverSendsAnAction() = runBlocking {
        for (front in listOf(1, 2, 3, 4, 5, 6, 7, null)) {
            val reason = when (front) {
                1, 2, 5 -> "FRUNK_ALREADY_OPEN"
                null -> "DRIVE_STATE_UNAVAILABLE" // 빈 VehicleStatus: 절전 상태도 생략됨
                else -> "VEHICLE_STATE_UNAVAILABLE"
            }
            Peer(sleep = if (front == null) 0 else 2, front = front).use { peer ->
                TeslaBleKeySession(peer, peer.client, "0".repeat(17)) { 1000L }.use { session ->
                    val result = peer.attempt.authorize(session.status(), session::drive, session::open)
                    assertTrue(result is FrunkCommandResult.Blocked)
                    assertEquals(reason, result.diagnostic.reason)
                    assertEquals(0, peer.actions)
                }
            }
        }
    }

    private class Peer(private val sleep: Int, private val front: Int? = 0) : BleLink {
        val attempt = BleAttempt({ 1000L }, { true })
        val queue = ArrayDeque<ByteArray>()
        var actions = 0
        var hellos = 0
        private var count = 0
        override suspend fun receive() = queue.removeFirst()
        override suspend fun write(payload: ByteArray, actuator: Boolean) {
            attempt.beforeWrite(actuator)
            val request = UniversalMessage.RoutableMessage.parseFrom(payload)
            if (request.payloadCase == UniversalMessage.RoutableMessage.PayloadCase.SESSION_INFO_REQUEST) {
                hellos++
                queue.add(helloAck(request, 1).toByteArray())
                queue.add(handshake(request).toByteArray())
                return
            }
            val reply = when {
                actuator -> {
                    assertEquals(Vcsec.ClosureMoveType_E.CLOSURE_MOVE_TYPE_MOVE,
                        decryptRequest(request).closureMoveRequest.frontTrunk)
                    actions++
                    byteArrayOf()
                }
                request.toDestination.domain == UniversalMessage.Domain.DOMAIN_INFOTAINMENT -> {
                    assertArrayEquals(byteArrayOf(18, 4, 10, 2, 34, 0), decryptRequestPayload(request))
                    val timestamp = encoded { writeInt64(1, System.currentTimeMillis() / 1000) }
                    val drive = byteArrayOf(10, 2, 18, 0, 34, timestamp.size.toByte()) + timestamp
                    byteArrayOf(10, 0, 18, (drive.size + 2).toByte(), 42, drive.size.toByte()) + drive
                }
                else -> {
                    assertTrue(decryptRequest(request).hasInformationRequest())
                    val status = Vcsec.VehicleStatus.newBuilder().setVehicleSleepStatusValue(sleep)
                    if (front != null) {
                        status.setClosureStatuses(Vcsec.ClosureStatuses.newBuilder().setFrontTrunkValue(front))
                    }
                    Vcsec.FromVCSECMessage.newBuilder().setVehicleStatus(status).build().toByteArray()
                }
            }
            queue.add(encryptResponse(request, reply, ++count).toByteArray())
        }
        val vin = ByteArray(17) { '0'.code.toByte() }
        val client = JvmCredential(newPair())
        private val vehicle = newPair()
        private val sessionKey = derive(vehicle, client.publicKeyBytes())
        private val epoch = ByteArray(16) { 7 }
        fun handshake(request: UniversalMessage.RoutableMessage, counter: Int = 6): UniversalMessage.RoutableMessage {
            val info = sessionInfo(SESSION_INFO_OK, counter)
            return sessionInfoResponse(request, info, sessionInfoTag(info, request))
        }

        /** payload 없는 명목 ACK. fault/operation 값만 바꿔 차량 응답 모양을 재현한다. */
        fun helloAck(request: UniversalMessage.RoutableMessage, operation: Int = 0, fault: Int = 0): UniversalMessage.RoutableMessage =
            baseResponse(request).setSignedMessageStatus(UniversalMessage.MessageStatus.newBuilder()
                .setOperationStatusValue(operation).setSignedMessageFaultValue(fault)).build()

        fun sessionInfo(status: Int, counter: Int = 6, epochBytes: Int = 16, publicKeyBytes: Int = 65): ByteArray =
            Signatures.SessionInfo.newBuilder().setCounter(counter).setClockTime(100)
                .setPublicKey(ByteString.copyFrom(p256PublicKeyBytes(vehicle.public as ECPublicKey).copyOf(publicKeyBytes)))
                .setEpoch(ByteString.copyFrom(ByteArray(epochBytes) { epoch[it % epoch.size] }))
                .setStatusValue(status).build().toByteArray()

        fun sessionInfoTag(info: ByteArray, request: UniversalMessage.RoutableMessage): ByteArray {
            val derived = testHmac(sessionKey, "session info".toByteArray(Charsets.US_ASCII))
            val metadata = tlv(0 to byteArrayOf(6), 2 to vin, 6 to request.uuid.toByteArray())
            val tag = testHmac(derived, metadata, info)
            derived.fill(0)
            return tag
        }

        fun sessionInfoResponse(request: UniversalMessage.RoutableMessage, info: ByteArray,
            tag: ByteArray?): UniversalMessage.RoutableMessage {
            val builder = baseResponse(request).setSessionInfo(ByteString.copyFrom(info))
            if (tag != null) builder.setSignatureData(Signatures.SignatureData.newBuilder()
                .setSessionInfoTag(Signatures.HMAC_Signature_Data.newBuilder().setTag(ByteString.copyFrom(tag))))
            return builder.build()
        }

        fun decryptRequest(request: UniversalMessage.RoutableMessage): Vcsec.UnsignedMessage {
            val plaintext = decryptRequestPayload(request)
            return try { Vcsec.UnsignedMessage.parseFrom(plaintext) } finally { plaintext.fill(0) }
        }

        fun decryptRequestPayload(request: UniversalMessage.RoutableMessage): ByteArray {
            assertEquals(16, request.uuid.size())
            assertEquals(16, request.fromDestination.routingAddress.size())
            val signature = request.signatureData.getAESGCMPersonalizedData()
            val metadata = tlv(0 to byteArrayOf(5), 1 to byteArrayOf(request.toDestination.domainValue.toByte()), 2 to vin,
                3 to signature.epoch.toByteArray(), 4 to uint(signature.expiresAt),
                5 to uint(signature.counter), 7 to uint(request.flags))
            return crypt(Cipher.DECRYPT_MODE, sessionKey, signature.nonce.toByteArray(), metadata,
                request.protobufMessageAsBytes.toByteArray() + signature.tag.toByteArray())
        }
        fun baseResponse(request: UniversalMessage.RoutableMessage): UniversalMessage.RoutableMessage.Builder =
            UniversalMessage.RoutableMessage.newBuilder().setFromDestination(request.toDestination)
                .setToDestination(request.fromDestination).setRequestUuid(request.uuid)

        fun encryptResponse(request: UniversalMessage.RoutableMessage, payload: ByteArray,
            counter: Int, requestHash: ByteArray = byteArrayOf(5) + request.signatureData.getAESGCMPersonalizedData().tag.toByteArray(),
            fault: Int = 0, authenticatedDomain: Int = request.toDestination.domainValue): UniversalMessage.RoutableMessage {
            val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
            val metadata = tlv(0 to byteArrayOf(9), 1 to byteArrayOf(authenticatedDomain.toByte()), 2 to vin,
                5 to uint(counter), 7 to uint(0), 8 to requestHash, 9 to uint(fault))
            val encrypted = crypt(Cipher.ENCRYPT_MODE, sessionKey, nonce, metadata, payload)
            return baseResponse(request).setProtobufMessageAsBytes(ByteString.copyFrom(encrypted, 0, encrypted.size - 16))
                .setSignatureData(Signatures.SignatureData.parseFrom(encoded {
                    writeByteArray(9, encoded {
                        writeByteArray(1, nonce)
                        writeUInt32(2, counter)
                        writeByteArray(3, encrypted.takeLast(16).toByteArray())
                    })
                }))
                .setSignedMessageStatus(UniversalMessage.MessageStatus.newBuilder().setSignedMessageFaultValue(fault))
                .build()
        }

        override fun close() {
            sessionKey.fill(0)
            vin.fill(0)
        }
    }

    internal class JvmCredential(private val pair: KeyPair) : TeslaBleCredential {
        override fun publicKeyBytes(): ByteArray = p256PublicKeyBytes(pair.public as ECPublicKey)
        override fun deriveSessionKey(vehiclePublicKey: ByteArray): ByteArray = derive(pair, vehiclePublicKey)
    }

    private companion object {
        const val SESSION_INFO_OK = Signatures.Session_Info_Status.SESSION_INFO_STATUS_OK_VALUE
        fun encoded(block: com.google.protobuf.CodedOutputStream.() -> Unit): ByteArray {
            val bytes = ByteArrayOutputStream()
            com.google.protobuf.CodedOutputStream.newInstance(bytes).apply(block).flush()
            return bytes.toByteArray()
        }
        fun newPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        fun derive(pair: KeyPair, peer: ByteArray): ByteArray {
            val secret = KeyAgreement.getInstance("ECDH").run {
                init(pair.private)
                doPhase(p256PublicKeyFromBytes(peer), true)
                generateSecret()
            }
            val digest = MessageDigest.getInstance("SHA-1").digest(secret)
            secret.fill(0)
            return digest.copyOf(16).also { digest.fill(0) }
        }
        fun testHmac(key: ByteArray, vararg parts: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            parts.forEach(::update)
            doFinal()
        }
        fun crypt(mode: Int, key: ByteArray, nonce: ByteArray, metadata: ByteArray, payload: ByteArray): ByteArray =
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(MessageDigest.getInstance("SHA-256").digest(metadata))
                doFinal(payload)
            }
        fun uint(value: Int): ByteArray = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(),
            (value ushr 8).toByte(), value.toByte())
        fun tlv(vararg fields: Pair<Int, ByteArray>): ByteArray = ByteArrayOutputStream().run {
            for ((tag, value) in fields) { write(tag); write(value.size); write(value) }
            write(255)
            toByteArray()
        }
    }
}
