package com.heytesla.app.fleet

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement

internal inline fun <T> ByteArray.wiping(block: (ByteArray) -> T): T = try { block(this) } finally { fill(0) }

/** 암호화되지 않은 단일 P-256 키만 허용한다. JCA에 전달하기 전 중복·후행 필드도 검사한다. */
internal object FleetSigningPem {
    const val MAX_SIZE = 4096
    private val ec = byteArrayOf(42, -122, 72, -50, 61, 2, 1)
    private val p256 = byteArrayOf(42, -122, 72, -50, 61, 3, 1, 7)
    private val params = AlgorithmParameters.getInstance("EC").apply {
        init(ECGenParameterSpec("secp256r1"))
    }.getParameterSpec(ECParameterSpec::class.java)

    fun parse(input: ByteArray): KeyPair = input.wiping { pem ->
        require(pem.size in 1..MAX_SIZE)
        var pos = 0
        fun space(b: Byte) = b.toInt() in 9..10 || b.toInt() == 13 || b.toInt() == 32
        fun skip() { while (pos < pem.size && space(pem[pos])) pos++ }
        fun consume(marker: String): Boolean {
            if (pos + marker.length > pem.size || marker.indices.any { pem[pos + it].toInt() != marker[it].code }) return false
            pos += marker.length
            return true
        }
        skip()
        // openssl ecparam -genkey는 -noout이 없으면 같은 곡선의 parameters 블록을 앞에 쓴다.
        if (consume("-----BEGIN EC PARAMETERS-----")) {
            skip(); require(consume("BggqhkjOPQMBBw==")); skip(); require(consume("-----END EC PARAMETERS-----")); skip()
        }
        val sec1 = consume("-----BEGIN EC PRIVATE KEY-----")
        if (!sec1) require(consume("-----BEGIN PRIVATE KEY-----"))
        var count = 0
        while (pos < pem.size && pem[pos].toInt() != '-'.code) {
            val b = pem[pos++]
            if (!space(b)) pem[count++] = b
        }
        require(consume(if (sec1) "-----END EC PRIVATE KEY-----" else "-----END PRIVATE KEY-----"))
        skip(); require(pos == pem.size && count > 0 && count % 4 == 0)
        pem.copyOf(count).wiping { encoded ->
            Base64.getDecoder().decode(encoded).wiping { der ->
                Base64.getEncoder().encode(der).wiping { require(it.contentEquals(encoded)) }
                decode(der, sec1)
            }
        }
    }

    fun decode(der: ByteArray, sec1: Boolean = false): KeyPair {
        val root = Der(der).only(0x30)
        val key = if (sec1) root else {
            root.version(0)
            val algorithm = root.next(0x30)
            algorithm.next(6).expect(ec)
            algorithm.only(6).expect(p256)
            root.only(4).only(0x30)
        }
        key.version(1)
        val scalar = key.next(4)
        require(scalar.size in 1..32)
        if (key.peek(0xa0)) key.next(0xa0).only(6).expect(p256)
        val embedded = if (key.peek(0xa1)) key.next(0xa1).only(3) else null
        require(key.size == 0)
        val factory = KeyFactory.getInstance("EC")
        val privateKey = scalar.bytes().wiping { raw ->
            val d = BigInteger(1, raw)
            require(d.signum() > 0 && d < params.order)
            val spec = if (sec1) java.security.spec.ECPrivateKeySpec(d, params) else PKCS8EncodedKeySpec(der)
            val parsed = factory.generatePrivate(spec) as ECPrivateKey
            require(parsed.s == d && parsed.params.order == params.order)
            parsed
        }
        val publicKey = derivePublic(factory, privateKey)
        require(FleetVirtualKeyStore.hasFull32ByteCoordinates(publicKey))
        if (embedded != null) {
            val encoded = publicKey.encoded
            try {
                val info = Der(encoded).only(0x30)
                info.next(0x30)
                info.only(3).bytes().wiping { bits ->
                    require(bits.size == 66 && bits[0].toInt() == 0 && bits[1].toInt() == 4)
                    embedded.expect(bits)
                }
            } finally { encoded.fill(0) }
        }
        return KeyPair(publicKey, privateKey)
    }

    /** JCA로 d·G의 공개 X를 구하고, 두 공개 Y 후보 중 실제 키로 서명 검증되는 점만 선택한다. */
    private fun derivePublic(factory: KeyFactory, key: ECPrivateKey): ECPublicKey {
        fun public(point: ECPoint) = factory.generatePublic(ECPublicKeySpec(point, params)) as ECPublicKey
        val x = KeyAgreement.getInstance("ECDH").run {
            init(key)
            doPhase(public(params.generator), true)
            generateSecret().wiping { BigInteger(1, it) }
        }
        val curve = params.curve
        val p = (curve.field as ECFieldFp).p
        val squared = (x.pow(3) + curve.a * x + curve.b).mod(p)
        val y = squared.modPow((p + BigInteger.ONE).shiftRight(2), p)
        require(y.pow(2).mod(p) == squared)
        val proof = Signature.getInstance("SHA256withECDSA")
        proof.initSign(key)
        proof.update(ec)
        return proof.sign().wiping { signature ->
            for (candidate in listOf(y, p - y)) {
                val point = public(ECPoint(x, candidate))
                proof.initVerify(point)
                proof.update(ec)
                if (proof.verify(signature)) return@wiping point
            }
            throw IllegalArgumentException()
        }
    }

    private class Der(private val data: ByteArray, private var pos: Int = 0, private val end: Int = data.size) {
        val size get() = end - pos
        private fun byte(): Int { require(pos < end); return data[pos++].toInt() and 255 }
        fun peek(tag: Int) = size > 0 && data[pos].toInt() and 255 == tag
        fun next(tag: Int): Der {
            require(byte() == tag)
            val length = when (val first = byte()) {
                in 0..127 -> first
                129 -> byte().also { require(it >= 128) }
                130 -> (byte() * 256 + byte()).also { require(it >= 256) }
                else -> throw IllegalArgumentException()
            }
            require(length <= size)
            return Der(data, pos, pos + length).also { pos += length }
        }
        fun only(tag: Int) = next(tag).also { require(size == 0) }
        fun version(value: Int) = next(2).run { require(size == 1 && byte() == value) }
        fun expect(expected: ByteArray) = require(size == expected.size && expected.indices.all { data[pos + it] == expected[it] })
        fun bytes() = data.copyOfRange(pos, end)
    }
}
