package com.directconnect.sdk.security

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement

/**
 * Ephemeral ECDH on curve P-256 (secp256r1).
 *
 * A new key pair is generated for every connection and the private key never leaves
 * the device. Only [publicKey] is sent to the peer.
 *
 * Wire format for a public key is the 65-byte SEC1 uncompressed point:
 * 0x04 || X (32 bytes, big endian) || Y (32 bytes, big endian).
 */
class KeyExchange internal constructor(keyPair: KeyPair) {

    constructor() : this(generateKeyPair())

    private var keyPair: KeyPair? = keyPair

    val publicKey: ByteArray = encodePublicKey(keyPair.public)

    fun computeSharedSecret(remotePublicKey: ByteArray): ByteArray {
        val pair = keyPair ?: throw IllegalStateException("Key exchange already destroyed")
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(pair.private)
        agreement.doPhase(decodePublicKey(remotePublicKey), true)
        return agreement.generateSecret()
    }

    /** Drops the ephemeral private key so it cannot be used for another session. */
    fun destroy() {
        keyPair = null
    }

    companion object {
        const val CURVE = "secp256r1"
        const val PUBLIC_KEY_SIZE = 65
        private const val COORDINATE_SIZE = 32
        private const val UNCOMPRESSED_POINT_TAG: Byte = 0x04

        private fun generateKeyPair(): KeyPair {
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec(CURVE))
            return generator.generateKeyPair()
        }

        fun encodePublicKey(key: PublicKey): ByteArray {
            val point = (key as ECPublicKey).w
            return byteArrayOf(UNCOMPRESSED_POINT_TAG) +
                toFixedLength(point.affineX) +
                toFixedLength(point.affineY)
        }

        fun decodePublicKey(bytes: ByteArray): PublicKey {
            if (bytes.size != PUBLIC_KEY_SIZE || bytes[0] != UNCOMPRESSED_POINT_TAG) {
                throw IllegalArgumentException("Public key must be a $PUBLIC_KEY_SIZE byte uncompressed P-256 point")
            }
            val x = BigInteger(1, bytes.copyOfRange(1, 1 + COORDINATE_SIZE))
            val y = BigInteger(1, bytes.copyOfRange(1 + COORDINATE_SIZE, PUBLIC_KEY_SIZE))
            val spec = ECPublicKeySpec(ECPoint(x, y), curveParameters())
            return KeyFactory.getInstance("EC").generatePublic(spec)
        }

        fun curveParameters(): ECParameterSpec {
            val parameters = AlgorithmParameters.getInstance("EC")
            parameters.init(ECGenParameterSpec(CURVE))
            return parameters.getParameterSpec(ECParameterSpec::class.java)
        }

        private fun toFixedLength(value: BigInteger): ByteArray {
            val bytes = value.toByteArray()
            if (bytes.size == COORDINATE_SIZE) return bytes
            val fixed = ByteArray(COORDINATE_SIZE)
            if (bytes.size > COORDINATE_SIZE) {
                System.arraycopy(bytes, bytes.size - COORDINATE_SIZE, fixed, 0, COORDINATE_SIZE)
            } else {
                System.arraycopy(bytes, 0, fixed, COORDINATE_SIZE - bytes.size, bytes.size)
            }
            return fixed
        }
    }
}
