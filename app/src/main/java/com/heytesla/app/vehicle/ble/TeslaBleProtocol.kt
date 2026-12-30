package com.heytesla.app.vehicle.ble

import com.google.protobuf.ByteString
import com.tesla.generated.signatures.Signatures
import com.tesla.generated.universalmessage.UniversalMessage
import com.tesla.generated.vcsec.Vcsec
import java.io.Closeable
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.withTimeout

internal interface BleLink : Closeable {
    suspend fun write(payload: ByteArray, actuator: Boolean)
    suspend fun receive(): ByteArray
}

internal fun frame(payload: ByteArray): ByteArray {
    require(payload.size in 1..TESLA_BLE_MAX_FRAME_BYTES)
    return ByteArray(payload.size + 2).also {
        it[0] = (payload.size ushr 8).toByte()
        it[1] = payload.size.toByte()
        payload.copyInto(it, 2)
    }
}

/** 한 GATT 연결·한 도메인에 한정. 세션 정보와 응답은 각각 HMAC과 요청별 AEAD로 검증한다. */
internal class TeslaBleProtocol(
    private val link: BleLink,
    private val credential: TeslaBleCredential,
    vin: String,
    private val domain: UniversalMessage.Domain,
    private val now: () -> Long,
) : Closeable {
    private val personalization = vin.toByteArray(Charsets.US_ASCII)
    private val random = SecureRandom()
    private val publicKey = credential.publicKeyBytes()
    private var route = ByteArray(0)
    private var requestUuid = ByteArray(0)
    private var sessionKey = ByteArray(0)
    private var epoch = ByteArray(0)
    private var requestHash = ByteArray(0)
    private var sessionAt = 0L
    private var vehicleClock = 0L
    private var commandCounter = 0L
    private val responseCounters = HashSet<Long>()

    private fun newRequestIdentity() {
        route = randomBytes(16)
        requestUuid = randomBytes(16)
    }

    suspend fun handshake() = withTimeout(10_000L) {
        check(sessionKey.isEmpty())
        newRequestIdentity()
        val request = requestBuilder().setSessionInfoRequest(
            UniversalMessage.SessionInfoRequest.newBuilder().setPublicKey(ByteString.copyFrom(publicKey)),
        ).build()
        link.write(request.toByteArray(), false)
        while (true) {
            val response = correlated()
            val status = response.signedMessageStatus
            require(status.signedMessageFaultValue == 0 && status.operationStatusValue in 0..1)
            if (response.payloadCase == UniversalMessage.RoutableMessage.PayloadCase.PAYLOAD_NOT_SET) continue
            require(status.operationStatusValue == 0 && response.payloadCase == UniversalMessage.RoutableMessage.PayloadCase.SESSION_INFO)
            establish(response, now())
            break
        }
    }

    private suspend fun correlated(): UniversalMessage.RoutableMessage {
        while (true) {
            val response = UniversalMessage.RoutableMessage.parseFrom(link.receive())
            if (matchesRequest(response)) return response
        }
    }

    private fun establish(response: UniversalMessage.RoutableMessage, receivedAtElapsedRealtime: Long) {
        val encodedInfo = response.sessionInfo.toByteArray()
        val info = Signatures.SessionInfo.parseFrom(encodedInfo)
        require(info.status == Signatures.Session_Info_Status.SESSION_INFO_STATUS_OK)
        require(info.epoch.size() == 16 && info.publicKey.size() == 65 && response.signatureData.hasSessionInfoTag())
        val tag = response.signatureData.sessionInfoTag.tag.toByteArray()
        require(tag.size == SESSION_INFO_TAG_BYTES)
        val peerKey = info.publicKey.toByteArray()
        var candidate = ByteArray(0)
        var hmacKey = ByteArray(0)
        var metadata = ByteArray(0)
        var expected = ByteArray(0)
        try {
            candidate = credential.deriveSessionKey(peerKey)
            require(candidate.size == SESSION_KEY_BYTES)
            hmacKey = hmac(candidate, SESSION_INFO_LABEL)
            metadata = Metadata()
                .byte(0, Signatures.SignatureType.SIGNATURE_TYPE_HMAC_VALUE)
                .bytes(2, personalization).bytes(6, requestUuid).finish()
            expected = hmac(hmacKey, metadata, encodedInfo)
            require(MessageDigest.isEqual(expected, tag))
            sessionKey = candidate
            candidate = ByteArray(0)
            epoch = info.epoch.toByteArray()
            vehicleClock = unsigned(info.clockTime)
            commandCounter = unsigned(info.counter)
            sessionAt = receivedAtElapsedRealtime
        } finally {
            peerKey.fill(0)
            candidate.fill(0)
            hmacKey.fill(0)
            metadata.fill(0)
            expected.fill(0)
            tag.fill(0)
            encodedInfo.fill(0)
        }
    }

    suspend fun <T : Any> exchange(payload: ByteArray, actuator: Boolean = false, deadline: Long = now() + 10_000,
        parse: (ByteArray) -> T?): T = withTimeout(10_000L) {
        link.write(encrypt(now(), payload, deadline), actuator)
        var result: T? = null
        while (result == null) {
            val response = correlated()
            require(response.signedMessageStatus.signedMessageFaultValue == 0)
            require(response.signedMessageStatus.operationStatusValue in 0..1)
            if (response.payloadCase == UniversalMessage.RoutableMessage.PayloadCase.PAYLOAD_NOT_SET) continue
            val plaintext = decrypt(response)
            try {
                if (response.signedMessageStatus.operationStatusValue == 0) result = parse(plaintext)
            } finally { plaintext.fill(0) }
        }
        result
    }

    private fun encrypt(current: Long, plaintext: ByteArray, deadline: Long): ByteArray {
        require(sessionKey.size == SESSION_KEY_BYTES)
        require(commandCounter < UINT32_MAX)
        commandCounter++
        val currentVehicleClock = vehicleClock + (current - sessionAt) / 1_000L
        require(current >= sessionAt && deadline - current >= 1_000)
        val expires = minOf(currentVehicleClock + COMMAND_TTL_SECONDS, vehicleClock + (deadline - sessionAt) / 1_000L)
        require(expires in 1..MAX_EPOCH_SECONDS)
        newRequestIdentity()
        val metadata = Metadata()
            .byte(0, Signatures.SignatureType.SIGNATURE_TYPE_AES_GCM_PERSONALIZED_VALUE)
            .byte(1, domain.number)
            .bytes(2, personalization).bytes(3, epoch).uint(4, expires)
            .uint(5, commandCounter).uint(7, ENCRYPT_RESPONSE_FLAG.toLong()).finish()
        val nonce = randomBytes(12)
        val aad = MessageDigest.getInstance("SHA-256").digest(metadata)
        var encrypted = ByteArray(0)
        try {
            encrypted = aesGcm(Cipher.ENCRYPT_MODE, sessionKey, nonce, aad, plaintext)
            val tagOffset = encrypted.size - 16
            require(tagOffset >= 0)
            val signature = Signatures.AES_GCM_Personalized_Signature_Data.newBuilder()
                .setEpoch(ByteString.copyFrom(epoch)).setNonce(ByteString.copyFrom(nonce))
                .setCounter(commandCounter.toInt()).setExpiresAt(expires.toInt())
                .setTag(ByteString.copyFrom(encrypted, tagOffset, 16))
            requestHash.fill(0)
            requestHash = ByteArray(17)
            requestHash[0] = Signatures.SignatureType.SIGNATURE_TYPE_AES_GCM_PERSONALIZED_VALUE.toByte()
            encrypted.copyInto(requestHash, 1, tagOffset)
            val request = requestBuilder().setFlags(ENCRYPT_RESPONSE_FLAG)
                .setProtobufMessageAsBytes(ByteString.copyFrom(encrypted, 0, tagOffset))
                .setSignatureData(
                    Signatures.SignatureData.newBuilder()
                        .setSignerIdentity(
                            Signatures.KeyIdentity.newBuilder().setPublicKey(ByteString.copyFrom(publicKey)),
                        )
                        .setAESGCMPersonalizedData(signature),
                ).build()
            return request.toByteArray()
        } finally {
            metadata.fill(0)
            aad.fill(0)
            nonce.fill(0)
            encrypted.fill(0)
        }
    }

    private fun decrypt(response: UniversalMessage.RoutableMessage): ByteArray {
        require(response.payloadCase == UniversalMessage.RoutableMessage.PayloadCase.PROTOBUF_MESSAGE_AS_BYTES &&
            response.hasSignatureData())
        // Bolt 3.1.5는 signatures.proto의 AES_GCM_Response_data(9)를 unknown field로 보존한다.
        val signature = requireNotNull(field(response.signatureData.toByteArray(), 9))
        val nonce = requireNotNull(field(signature, 1))
        val counter = scalar(signature, 2) ?: 0L
        val tag = requireNotNull(field(signature, 3))
        require(nonce.size == 12 && tag.size == 16 && counter in 0..UINT32_MAX)
        require(responseCounters.size < MAX_RESPONSES && responseCounters.add(counter))
        val metadata = Metadata()
            .byte(0, AES_GCM_RESPONSE)
            .byte(1, domain.number)
            .bytes(2, personalization).uint(5, counter).uint(7, unsigned(response.flags))
            .bytes(8, requestHash).uint(9, unsigned(response.signedMessageStatus.signedMessageFaultValue)).finish()
        val aad = MessageDigest.getInstance("SHA-256").digest(metadata)
        val encrypted = ByteArray(response.protobufMessageAsBytes.size() + 16)
        response.protobufMessageAsBytes.copyTo(encrypted, 0)
        tag.copyInto(encrypted, response.protobufMessageAsBytes.size())
        return try {
            aesGcm(Cipher.DECRYPT_MODE, sessionKey, nonce, aad, encrypted)
        } finally {
            metadata.fill(0)
            aad.fill(0)
            encrypted.fill(0)
            nonce.fill(0)
        }
    }

    private fun bytesMatch(observed: ByteString, expected: ByteArray): Boolean {
        if (observed.size() != expected.size) return false
        var difference = 0
        var index = 0
        while (index < expected.size) {
            difference = difference or (observed.byteAt(index).toInt() xor expected[index].toInt())
            index++
        }
        return difference == 0
    }
    private fun matchesRequest(message: UniversalMessage.RoutableMessage): Boolean {
        if (!message.hasFromDestination() ||
            message.fromDestination.subDestinationCase != UniversalMessage.Destination.SubDestinationCase.DOMAIN ||
            message.fromDestination.domain != domain
        ) {
            return false
        }
        if (!message.hasToDestination() ||
            message.toDestination.subDestinationCase != UniversalMessage.Destination.SubDestinationCase.ROUTING_ADDRESS ||
            !bytesMatch(message.toDestination.routingAddress, route)
        ) {
            return false
        }
        // 공식 dispatcher.process/Send: UUID 생략 특례는 VCSEC(domain2)만 허용한다.
        // Infotainment(domain3)는 HELLO와 응답 모두 정확한 request_uuid가 필요하다.
        if (bytesMatch(message.requestUuid, requestUuid) ||
            domain == UniversalMessage.Domain.DOMAIN_VEHICLE_SECURITY && message.requestUuid.isEmpty
        ) return true
        return false
    }

    private fun requestBuilder(): UniversalMessage.RoutableMessage.Builder =
        UniversalMessage.RoutableMessage.newBuilder()
            .setToDestination(
                UniversalMessage.Destination.newBuilder().setDomain(domain),
            )
            .setFromDestination(UniversalMessage.Destination.newBuilder().setRoutingAddress(ByteString.copyFrom(route)))
            .setUuid(ByteString.copyFrom(requestUuid))

    private fun randomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)

    override fun close() {
        personalization.fill(0)
        publicKey.fill(0)
        sessionKey.fill(0)
        epoch.fill(0)
        requestHash.fill(0)
        route.fill(0)
        requestUuid.fill(0)
    }

    private companion object {
        const val COMMAND_TTL_SECONDS = 10L
        const val UINT32_MAX = 0xffff_ffffL
        const val MAX_EPOCH_SECONDS = 1L shl 30
        const val MAX_RESPONSES = 32
        const val ENCRYPT_RESPONSE_FLAG = 1 shl 1 // universal_message.proto: FLAG_ENCRYPT_RESPONSE
        const val AES_GCM_RESPONSE = 9
        const val SESSION_KEY_BYTES = 16
        const val SESSION_INFO_TAG_BYTES = 32
        val SESSION_INFO_LABEL = "session info".toByteArray(Charsets.US_ASCII)
    }
}

private fun unsigned(value: Int): Long = value.toLong() and 0xffff_ffffL

private fun hmac(key: ByteArray, vararg data: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        data.forEach(::update)
        doFinal()
    }

private fun aesGcm(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray, input: ByteArray): ByteArray =
    Cipher.getInstance("AES/GCM/NoPadding").run {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        updateAAD(aad)
        doFinal(input)
    }

private class Metadata {
    private val buffer = ByteArray(128)
    private var offset = 0
    private var previousTag = -1

    private fun header(tag: Int, length: Int) {
        require(tag > previousTag && tag < 255 && length <= 255 && offset + length + 3 <= buffer.size)
        previousTag = tag
        buffer[offset++] = tag.toByte()
        buffer[offset++] = length.toByte()
    }

    fun byte(tag: Int, value: Int): Metadata {
        require(value in 0..255)
        header(tag, 1)
        buffer[offset++] = value.toByte()
        return this
    }

    fun uint(tag: Int, value: Long): Metadata {
        require(value in 0..0xffff_ffffL)
        header(tag, 4)
        buffer[offset++] = (value ushr 24).toByte()
        buffer[offset++] = (value ushr 16).toByte()
        buffer[offset++] = (value ushr 8).toByte()
        buffer[offset++] = value.toByte()
        return this
    }

    fun bytes(tag: Int, value: ByteArray): Metadata {
        header(tag, value.size)
        value.copyInto(buffer, offset)
        offset += value.size
        return this
    }

    fun finish(): ByteArray {
        buffer[offset++] = 255.toByte()
        val result = buffer.copyOf(offset)
        buffer.fill(0)
        return result
    }
}

internal const val TESLA_BLE_MAX_FRAME_BYTES = 4_096
internal class TeslaBleFrameException : IllegalArgumentException("차량 BLE 프레임이 올바르지 않습니다")

/** 2-byte BE framing. 프레임 오류 후 clear 전에는 재동기화하지 않는다. */
internal class TeslaBleFrameDecoder {
    private val buffer = ByteArray(TESLA_BLE_MAX_FRAME_BYTES)
    private var headerBytes = 0
    private var expected = 0
    private var received = 0
    private var poisoned = false

    @Synchronized
    fun append(bytes: ByteArray): List<ByteArray> {
        if (poisoned) throw TeslaBleFrameException()
        if (bytes.size > (TESLA_BLE_MAX_FRAME_BYTES + 2) * 16) malformed()
        if (bytes.isEmpty()) return emptyList()
        val frames = ArrayList<ByteArray>()
        var offset = 0
        while (offset < bytes.size) {
            while (headerBytes < 2 && offset < bytes.size) {
                expected = (expected shl 8) or (bytes[offset++].toInt() and 255)
                headerBytes++
            }
            if (headerBytes < 2) break
            if (expected !in 0..TESLA_BLE_MAX_FRAME_BYTES) malformed(frames)
            val count = minOf(expected - received, bytes.size - offset)
            bytes.copyInto(buffer, received, offset, offset + count)
            received += count
            offset += count
            if (received == expected) {
                if (frames.size == 16) malformed(frames)
                frames.add(buffer.copyOf(expected))
                buffer.fill(0, 0, expected)
                headerBytes = 0
                expected = 0
                received = 0
            }
        }
        return frames
    }

    private fun malformed(frames: List<ByteArray> = emptyList()): Nothing {
        frames.forEach { it.fill(0) }
        clear()
        poisoned = true
        throw TeslaBleFrameException()
    }

    @Synchronized
    fun clear() {
        buffer.fill(0)
        headerBytes = 0
        expected = 0
        received = 0
        poisoned = false
    }
}
