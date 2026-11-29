package com.example.btchat

import android.util.Base64
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption for one Bluetooth chat connection.
 *
 * On connect, both phones run an ephemeral Elliptic-Curve Diffie-Hellman
 * (ECDH, curve P-256) key exchange directly over the raw RFCOMM socket, with
 * each side generating a fresh key pair just for this session. From the
 * shared secret they derive an AES-256 key; every chat message is then
 * encrypted with AES/GCM using a random 12-byte IV, so each ciphertext looks
 * different even for repeated text.
 *
 * This keeps the conversation unreadable to anyone who only captures the
 * Bluetooth radio traffic (passive eavesdropping) — the plaintext never goes
 * over the air. It does NOT by itself prove you ended up talking to the
 * device you think you did (no built-in protection against a relay/
 * man-in-the-middle attacker sitting between both phones); [safetyNumber]
 * gives both sides something short to compare out loud or in person to rule
 * that out, the same idea used by Signal-style "safety numbers".
 */
class CryptoSession private constructor(private val aesKey: SecretKeySpec) {

    private val secureRandom = SecureRandom()

    /** Encrypts [plainText] and returns one Base64 line (IV + ciphertext+tag), safe to send as-is. */
    fun encryptToLine(plainText: String): String {
        val iv = ByteArray(IV_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(TAG_LENGTH_BITS, iv))
        val cipherText = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + cipherText, Base64.NO_WRAP)
    }

    /** Reverses [encryptToLine]. Throws if the line is malformed or the tag doesn't verify. */
    fun decryptFromLine(line: String): String {
        val combined = Base64.decode(line, Base64.NO_WRAP)
        if (combined.size <= IV_LENGTH_BYTES) throw IllegalArgumentException("Сообщение повреждено")
        val iv = combined.copyOfRange(0, IV_LENGTH_BYTES)
        val cipherText = combined.copyOfRange(IV_LENGTH_BYTES, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(TAG_LENGTH_BITS, iv))
        return String(cipher.doFinal(cipherText), Charsets.UTF_8)
    }

    /**
     * A short 6-digit code derived from the shared AES key. Both phones
     * compute it independently; if they match, no third device relayed or
     * tampered with the key exchange. Read it out / compare it once per new
     * connection if you want to rule that out.
     */
    fun safetyNumber(): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(aesKey.encoded)
        val code = ((digest[0].toInt() and 0xFF) shl 16) or
            ((digest[1].toInt() and 0xFF) shl 8) or
            (digest[2].toInt() and 0xFF)
        return (code % 1_000_000).toString().padStart(6, '0')
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_LENGTH_BITS = 128
        private const val IV_LENGTH_BYTES = 12
        private const val CURVE_NAME = "secp256r1"
        private const val MAX_KEY_BLOB_SIZE = 4096

        /**
         * Runs the ECDH handshake over [input]/[output] (the Bluetooth
         * socket's raw streams, used before any chat framing begins) and
         * returns a ready-to-use [CryptoSession]. Blocking — call from a
         * background thread. Identical code runs on both sides: whoever is
         * the Bluetooth "server" or "client" makes no difference here.
         */
        fun performHandshake(input: InputStream, output: OutputStream): CryptoSession {
            val dataIn = DataInputStream(input)
            val dataOut = DataOutputStream(output)

            val keyPairGenerator = KeyPairGenerator.getInstance("EC")
            keyPairGenerator.initialize(ECGenParameterSpec(CURVE_NAME))
            val keyPair = keyPairGenerator.generateKeyPair()

            val myPublicBytes = keyPair.public.encoded
            dataOut.writeInt(myPublicBytes.size)
            dataOut.write(myPublicBytes)
            dataOut.flush()

            val peerLength = dataIn.readInt()
            if (peerLength !in 1..MAX_KEY_BLOB_SIZE) {
                throw IllegalArgumentException("Некорректный размер ключа собеседника")
            }
            val peerPublicBytes = ByteArray(peerLength)
            dataIn.readFully(peerPublicBytes)

            val peerPublicKey = KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(peerPublicBytes))

            val keyAgreement = KeyAgreement.getInstance("ECDH")
            keyAgreement.init(keyPair.private)
            keyAgreement.doPhase(peerPublicKey, true)
            val sharedSecret = keyAgreement.generateSecret()

            val aesKeyBytes = MessageDigest.getInstance("SHA-256").digest(sharedSecret)
            return CryptoSession(SecretKeySpec(aesKeyBytes, "AES"))
        }
    }
}
