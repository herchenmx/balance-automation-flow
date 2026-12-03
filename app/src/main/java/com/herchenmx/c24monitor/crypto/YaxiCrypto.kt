package com.herchenmx.c24monitor.crypto

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.Blake2bDigest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.security.SecureRandom

/**
 * Implements the YAXI routex-settlement encryption protocol:
 * X25519 key exchange + BLAKE2b(HKDF) + ChaCha20-Poly1305
 *
 * This mirrors exactly what routex-settlement v0.3.0 does so our Kotlin
 * code can encrypt requests and decrypt responses without a JS bridge.
 */
object YaxiCrypto {

    data class KeyPair(val privateKey: ByteArray, val publicKey: ByteArray)

    fun generateKeyPair(): KeyPair {
        val gen = X25519KeyPairGenerator()
        gen.init(X25519KeyGenerationParameters(SecureRandom()))
        val pair = gen.generateKeyPair()
        val priv = (pair.private as X25519PrivateKeyParameters).encoded
        val pub = (pair.public as X25519PublicKeyParameters).encoded
        return KeyPair(priv, pub)
    }

    /** Encrypt plaintext so only the holder of serverPublicKey's private key can read it. */
    fun seal(serverPublicKey: ByteArray, plaintext: ByteArray): ByteArray {
        val ephemeral = generateKeyPair()
        val nonce = blake2bNonce(ephemeral.publicKey, serverPublicKey)
        val info = ephemeral.publicKey + serverPublicKey
        val key = deriveSharedKey(serverPublicKey, ephemeral.privateKey, info)
        val encryptedBody = aeadEncrypt(key, nonce, plaintext)
        return ephemeral.publicKey + encryptedBody
    }

    /** Decrypt a ciphertext that was sealed to our clientKeyPair. */
    fun unseal(clientKeyPair: KeyPair, ciphertext: ByteArray): ByteArray {
        val ephemeralPublicKey = ciphertext.copyOfRange(0, 32)
        val clientPublicKey = clientKeyPair.publicKey
        val nonce = blake2bNonce(ephemeralPublicKey, clientPublicKey)
        val info = ephemeralPublicKey + clientPublicKey
        val key = deriveSharedKey(ephemeralPublicKey, clientKeyPair.privateKey, info)
        return aeadDecrypt(key, nonce, ciphertext.copyOfRange(32, ciphertext.size))
    }

    // BLAKE2b of 12 bytes: used as ChaCha20 nonce
    private fun blake2bNonce(a: ByteArray, b: ByteArray): ByteArray {
        val digest = Blake2bDigest(96) // 96 bits = 12 bytes output
        digest.update(a, 0, a.size)
        digest.update(b, 0, b.size)
        val out = ByteArray(12)
        digest.doFinal(out, 0)
        return out
    }

    // X25519 DH then HKDF-BLAKE2b-512 → 32-byte symmetric key
    private fun deriveSharedKey(publicKey: ByteArray, secretKey: ByteArray, info: ByteArray): ByteArray {
        val agreement = X25519Agreement()
        agreement.init(X25519PrivateKeyParameters(secretKey))
        val sharedSecret = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(X25519PublicKeyParameters(publicKey), sharedSecret, 0)

        val hkdf = HKDFBytesGenerator(Blake2bDigest(512)) // 512 bits = 64-byte hash → HKDF
        hkdf.init(HKDFParameters(sharedSecret, ByteArray(0), info)) // empty salt (not null)
        val key = ByteArray(32)
        hkdf.generateBytes(key, 0, 32)
        return key
    }

    private fun aeadEncrypt(key: ByteArray, nonce: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(key), 128, nonce)) // 128-bit (16-byte) MAC
        val out = ByteArray(cipher.getOutputSize(plaintext.size))
        var len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
        len += cipher.doFinal(out, len)
        return out.copyOfRange(0, len)
    }

    private fun aeadDecrypt(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(false, AEADParameters(KeyParameter(key), 128, nonce))
        val out = ByteArray(cipher.getOutputSize(ciphertext.size))
        var len = cipher.processBytes(ciphertext, 0, ciphertext.size, out, 0)
        len += cipher.doFinal(out, len)
        return out.copyOfRange(0, len)
    }
}
