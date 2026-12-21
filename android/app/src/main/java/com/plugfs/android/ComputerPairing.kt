package com.plugfs.android

import android.content.Context
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec

internal class ComputerPairing(
    private val context: Context,
    private val connection: StorageAccess.Connection,
) {
    private data class Challenge(val key: ECPublicKey, val nonce: ByteArray)

    private var challenge: Challenge? = null
    private var verified = false

    @Synchronized
    fun challenge(encodedKey: ByteArray): ByteArray {
        require(!verified && encodedKey.size == 91)
        challenge = null
        val key = try {
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encodedKey)) as ECPublicKey
        } catch (_: GeneralSecurityException) {
            throw IllegalArgumentException("Invalid computer key")
        }
        require(key.params.order.bitLength() == 256)
        val nonce = ByteArray(32).also { random.nextBytes(it) }
        challenge = Challenge(key, nonce)
        return nonce
    }

    @Synchronized
    fun verify(proof: ByteArray): ByteArray {
        val pending = challenge ?: throw SecurityException("No pairing challenge")
        challenge = null
        require(proof.size in 8..80)
        val valid = try {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(pending.key)
                update(DOMAIN)
                update(pending.nonce)
                verify(proof)
            }
        } catch (_: GeneralSecurityException) {
            false
        }
        if (!valid) throw SecurityException("Invalid computer proof")
        verified = true
        val fingerprint = MessageDigest.getInstance("SHA-256")
            .digest(pending.key.encoded).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        StorageAccess.verifiedComputer(context, connection, fingerprint)
        return byteArrayOf()
    }

    companion object {
        const val CHALLENGE = 0x40
        const val PROOF = 0x41
        private val DOMAIN = "PlugFS computer authentication v2\u0000".toByteArray(Charsets.UTF_8)
        private val random = SecureRandom()
    }
}
