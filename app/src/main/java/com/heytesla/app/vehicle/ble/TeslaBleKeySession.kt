package com.heytesla.app.vehicle.ble

import com.google.protobuf.CodedInputStream
import com.heytesla.app.fleet.FleetVehicleSnapshot
import com.tesla.generated.universalmessage.UniversalMessage.Domain
import com.tesla.generated.vcsec.Vcsec

internal class TeslaBleKeySession(
    private val link: BleLink,
    private val credential: TeslaBleCredential,
    private val vin: String,
    private val now: () -> Long,
) : AutoCloseable {
    private val body = TeslaBleProtocol(link, credential, vin, Domain.DOMAIN_VEHICLE_SECURITY, now)

    suspend fun status(): Body {
        body.handshake()
        val request = Vcsec.UnsignedMessage.newBuilder().setInformationRequest(
            Vcsec.InformationRequest.newBuilder()
                .setInformationRequestType(Vcsec.InformationRequestType.INFORMATION_REQUEST_TYPE_GET_STATUS),
        ).build()
        return body.exchange(request.toByteArray()) { bytes ->
            val response = Vcsec.FromVCSECMessage.parseFrom(bytes)
            require(!response.hasNominalError())
            if (!response.hasVehicleStatus()) return@exchange null
            val status = response.vehicleStatus
            // SDK의 proto3 getter는 미수신도 CLOSED(0)로 보인다. wire에 실제로 실린 값만 인정한다.
            val front = field(bytes, 1)?.let { field(it, 1) }?.let { scalar(it, 6) }
            Body(status.vehicleSleepStatusValue, front?.takeIf { it in 0L..6L }?.toInt(), now())
        }
    }

    suspend fun drive(): FleetVehicleSnapshot =
        TeslaBleProtocol(link, credential, vin, Domain.DOMAIN_INFOTAINMENT, now).use { drive ->
            drive.handshake()
            // CarServer.Action.vehicleAction.getVehicleData.getDriveState. Bolt에는 CarServer 타입이 없다.
            drive.exchange(byteArrayOf(0x12, 4, 0x0a, 2, 0x22, 0)) {
                parseDrive(it, System.currentTimeMillis(), now())
            }
        }

    suspend fun open(deadline: Long) {
        val request = Vcsec.UnsignedMessage.newBuilder().setClosureMoveRequest(
            Vcsec.ClosureMoveRequest.newBuilder().setFrontTrunk(Vcsec.ClosureMoveType_E.CLOSURE_MOVE_TYPE_MOVE),
        ).build()
        body.exchange(request.toByteArray(), actuator = true, deadline = deadline) { bytes ->
            val reply = Vcsec.FromVCSECMessage.parseFrom(bytes)
            require(!reply.hasNominalError())
            when {
                bytes.isEmpty() -> Unit // 인증된 빈 terminal ACK. 물리적 열림 확인은 아니다.
                reply.hasCommandStatus() -> {
                    val status = reply.commandStatus
                    require(status.signedMessageStatus.signedMessageInformationValue == 0)
                    when (status.operationStatus) {
                        Vcsec.OperationStatus_E.OPERATIONSTATUS_WAIT -> null
                        Vcsec.OperationStatus_E.OPERATIONSTATUS_OK -> Unit
                        else -> error("BLE_ACTION_REJECTED")
                    }
                }
                reply.hasVehicleStatus() && reply.vehicleStatus.closureStatuses.frontTrunkValue == 1 -> Unit
                else -> null
            }
        }
    }

    override fun close() = body.close()
}

internal class Body(val sleep: Int, val front: Int?, val receivedAt: Long)

/** 필요한 필드만 읽는다. 중복·잘못된 wire type·불완전한 메시지를 허용하지 않는다. */
private fun <T : Any> extract(bytes: ByteArray, number: Int, wire: Int, read: CodedInputStream.() -> T): T? {
    val input = CodedInputStream.newInstance(bytes)
    var value: T? = null
    while (!input.isAtEnd) {
        val tag = input.readTag()
        if (tag ushr 3 == number) {
            require(value == null && tag and 7 == wire)
            value = input.read()
        } else require(input.skipField(tag))
    }
    return value
}

internal fun field(bytes: ByteArray, number: Int) = extract(bytes, number, 2) { readByteArray() }
internal fun scalar(bytes: ByteArray, number: Int) = extract(bytes, number, 0) { readInt64() }

internal fun parseDrive(bytes: ByteArray, wallMs: Long, now: Long): FleetVehicleSnapshot {
    val status = requireNotNull(field(bytes, 1))
    require((scalar(status, 1) ?: 0L) == 0L)
    val drive = requireNotNull(field(requireNotNull(field(bytes, 2)), 5))
    val stamp = requireNotNull(field(drive, 4))
    val seconds = requireNotNull(scalar(stamp, 1))
    val nanos = scalar(stamp, 2) ?: 0L
    require(seconds in 1..253402300799L && nanos in 0..999999999L)
    val age = wallMs - (seconds * 1000 + nanos / 1_000_000)
    require(age in -2000..5000L)
    val shift = CodedInputStream.newInstance(requireNotNull(field(drive, 1)))
    val tag = shift.readTag()
    require(tag and 7 == 2 && shift.readByteArray().isEmpty() && shift.isAtEnd)
    val gear = when (tag ushr 3) { 2 -> "P"; 3 -> "R"; 4 -> "N"; 5 -> "D"; else -> null }
    val speed = scalar(drive, 102)
    val precise = extract(drive, 106, 5) { readFloat() }
    return FleetVehicleSnapshot(true, gear, speed != null || precise != null, null, null, null,
        now - age.coerceAtLeast(0), moving = (speed ?: 0L) != 0L || (precise ?: 0f) != 0f)
}
