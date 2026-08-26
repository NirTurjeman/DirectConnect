package com.directconnect.sdk.security

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** HKDF-SHA256 exactly as specified in RFC 5869. */
object Hkdf {
    private const val ALGORITHM = "HmacSHA256"
    private const val HASH_SIZE = 32

    fun extract(salt: ByteArray, inputKeyMaterial: ByteArray): ByteArray =
        hmac(salt, inputKeyMaterial)

    fun expand(pseudoRandomKey: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..(255 * HASH_SIZE)) { "HKDF output length out of range: $length" }
        val output = ByteArray(length)
        var block = ByteArray(0)
        var written = 0
        var counter = 1
        while (written < length) {
            block = hmac(pseudoRandomKey, block + info + byteArrayOf(counter.toByte()))
            val take = minOf(block.size, length - written)
            System.arraycopy(block, 0, output, written, take)
            written += take
            counter += 1
        }
        return output
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(SecretKeySpec(if (key.isEmpty()) ByteArray(HASH_SIZE) else key, ALGORITHM))
        return mac.doFinal(data)
    }
}

/**
 * Everything derived from one ECDH exchange. Keys are directional: what one side
 * transmits with, the other side receives with.
 */
class SessionKeys(
    val transmitKey: ByteArray,
    val receiveKey: ByteArray,
    val transmitNoncePrefix: ByteArray,
    val receiveNoncePrefix: ByteArray,
    val verificationCode: String
)

/**
 * Turns the raw ECDH shared secret into session keys.
 *
 * The salt binds the derivation to this exact pair of ephemeral public keys, so a
 * different session can never produce the same keys. Labels are role based
 * (initiator = the peer that sent CONNECTION_REQUEST) so the scheme also works
 * between two Android devices.
 */
object KeyDerivation {

    const val KEY_SIZE = 32
    const val NONCE_PREFIX_SIZE = 4
    const val VERIFICATION_CODE_DIGITS = 6

    private const val SALT_LABEL = "DirectConnect v1 salt"
    private const val INITIATOR_KEY_LABEL = "DirectConnect v1 initiator-to-responder key"
    private const val INITIATOR_NONCE_LABEL = "DirectConnect v1 initiator-to-responder nonce"
    private const val RESPONDER_KEY_LABEL = "DirectConnect v1 responder-to-initiator key"
    private const val RESPONDER_NONCE_LABEL = "DirectConnect v1 responder-to-initiator nonce"
    private const val VERIFICATION_LABEL = "DirectConnect v1 verification"

    fun deriveSessionKeys(
        sharedSecret: ByteArray,
        initiatorPublicKey: ByteArray,
        responderPublicKey: ByteArray,
        isInitiator: Boolean
    ): SessionKeys {
        val salt = transcriptSalt(initiatorPublicKey, responderPublicKey)
        val pseudoRandomKey = Hkdf.extract(salt, sharedSecret)

        val initiatorKey = Hkdf.expand(pseudoRandomKey, label(INITIATOR_KEY_LABEL), KEY_SIZE)
        val initiatorNonce = Hkdf.expand(pseudoRandomKey, label(INITIATOR_NONCE_LABEL), NONCE_PREFIX_SIZE)
        val responderKey = Hkdf.expand(pseudoRandomKey, label(RESPONDER_KEY_LABEL), KEY_SIZE)
        val responderNonce = Hkdf.expand(pseudoRandomKey, label(RESPONDER_NONCE_LABEL), NONCE_PREFIX_SIZE)

        return SessionKeys(
            transmitKey = if (isInitiator) initiatorKey else responderKey,
            receiveKey = if (isInitiator) responderKey else initiatorKey,
            transmitNoncePrefix = if (isInitiator) initiatorNonce else responderNonce,
            receiveNoncePrefix = if (isInitiator) responderNonce else initiatorNonce,
            verificationCode = verificationCode(pseudoRandomKey)
        )
    }

    /**
     * Six digits both users compare out loud. It comes from the shared secret and both
     * public keys, so a man in the middle holding two different ECDH exchanges cannot
     * make the two devices show the same code.
     */
    fun verificationCode(pseudoRandomKey: ByteArray): String {
        val bytes = Hkdf.expand(pseudoRandomKey, label(VERIFICATION_LABEL), 4)
        var value = 0L
        for (byte in bytes) {
            value = (value shl 8) or (byte.toLong() and 0xFF)
        }
        val code = value % 1_000_000L
        return code.toString().padStart(VERIFICATION_CODE_DIGITS, '0')
    }

    fun transcriptSalt(initiatorPublicKey: ByteArray, responderPublicKey: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(label(SALT_LABEL))
        digest.update(initiatorPublicKey)
        digest.update(responderPublicKey)
        return digest.digest()
    }

    private fun label(text: String): ByteArray = text.toByteArray(StandardCharsets.UTF_8)
}
