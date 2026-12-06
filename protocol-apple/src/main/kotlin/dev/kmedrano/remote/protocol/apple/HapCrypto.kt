package dev.kmedrano.remote.protocol.apple

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/** Long-term pairing keys, stored as pyatv does: "ltpk:ltsk:atvId:clientId" in hex. */
internal data class HapCredentials(
    val ltpk: ByteArray, // Apple TV's Ed25519 public key
    val ltsk: ByteArray, // our Ed25519 seed
    val atvId: ByteArray,
    val clientId: ByteArray,
) {
    fun encode(): ByteArray =
        listOf(ltpk, ltsk, atvId, clientId).joinToString(":") { it.hex() }.toByteArray(Charsets.UTF_8)

    companion object {
        fun decode(bytes: ByteArray): HapCredentials? {
            val parts = bytes.toString(Charsets.UTF_8).split(":")
            if (parts.size != 4) return null
            val (a, b, c, d) = parts.map { it.unhex() }
            return HapCredentials(a, b, c, d)
        }
    }
}

internal object HapCrypto {
    val random = SecureRandom()

    fun hkdf(salt: String, info: String, secret: ByteArray): ByteArray {
        val gen = HKDFBytesGenerator(SHA512Digest())
        gen.init(HKDFParameters(secret, salt.toByteArray(), info.toByteArray()))
        return ByteArray(32).also { gen.generateBytes(it, 0, 32) }
    }

    /** ChaCha20-Poly1305; output/input is ciphertext followed by the 16-byte tag. */
    fun chacha(encrypt: Boolean, key: ByteArray, nonce12: ByteArray, data: ByteArray, aad: ByteArray? = null): ByteArray {
        val c = ChaCha20Poly1305()
        c.init(encrypt, AEADParameters(KeyParameter(key), 128, nonce12, aad))
        val out = ByteArray(c.getOutputSize(data.size))
        val n = c.processBytes(data, 0, data.size, out, 0)
        val total = n + c.doFinal(out, n) // throws InvalidCipherTextException on a bad tag
        return out.copyOf(total)
    }

    /** Named nonces like "PS-Msg05" are left-padded with zeros to 12 bytes. */
    fun namedNonce(name: String): ByteArray = ByteArray(4) + name.toByteArray()

    fun ed25519Public(seed: ByteArray): ByteArray = Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded

    fun ed25519Sign(seed: ByteArray, message: ByteArray): ByteArray =
        Ed25519Signer().run {
            init(true, Ed25519PrivateKeyParameters(seed, 0))
            update(message, 0, message.size)
            generateSignature()
        }

    fun ed25519Verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean =
        Ed25519Signer().run {
            init(false, Ed25519PublicKeyParameters(publicKey, 0))
            update(message, 0, message.size)
            verifySignature(signature)
        }

    class X25519KeyPair {
        private val secret = X25519PrivateKeyParameters(HapCrypto.random)
        val public: ByteArray = secret.generatePublicKey().encoded

        fun agree(peerPublic: ByteArray): ByteArray = ByteArray(32).also {
            X25519Agreement().apply { init(secret) }.calculateAgreement(X25519PublicKeyParameters(peerPublic, 0), it, 0)
        }
    }
}

/**
 * SRP-6a client for HAP pair-setup (3072-bit group, SHA-512, user "Pair-Setup").
 *
 * Byte encodings deliberately match srptools 1.0.1, the library pyatv pairs real Apple TVs
 * with: integers hash as minimal big-endian bytes except where PAD() is written. Like pyatv,
 * the device's M4 proof isn't checked; wrong keys fail the encrypted M5/M6 exchange anyway.
 */
internal class SrpClient(pin: String, salt: ByteArray, serverPublic: ByteArray, privateKey: ByteArray) {
    val publicKey: ByteArray
    val sessionKey: ByteArray
    val proof: ByteArray

    init {
        val a = BigInteger(1, privateKey)
        val bigB = BigInteger(1, serverPublic)
        require(bigB.mod(N).signum() != 0) { "Invalid SRP public key from device" }
        val k = hInt(bytes(N), pad(G))
        val x = hInt(salt, h("$USER:$pin".toByteArray()))
        val bigA = G.modPow(a, N)
        val u = hInt(pad(bigA), pad(bigB))
        val s = bigB.subtract(k.multiply(G.modPow(x, N))).mod(N).modPow(a.add(u.multiply(x)), N)
        sessionKey = h(bytes(s))
        publicKey = bytes(bigA)
        proof = h(bytes(hInt(bytes(N)).xor(hInt(bytes(G)))), bytes(hInt(USER.toByteArray())), salt, publicKey, bytes(bigB), sessionKey)
    }

    private companion object {
        const val USER = "Pair-Setup"
        val G: BigInteger = BigInteger.valueOf(5)
        val N = BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
                "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
                "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
                "83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
                "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA0510" +
                "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
                "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
                "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
            16,
        )
        val PAD_LEN = bytes(N).size

        fun h(vararg parts: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-512").apply { parts.forEach { update(it) } }.digest()
        fun hInt(vararg parts: ByteArray) = BigInteger(1, h(*parts))

        /** Minimal big-endian bytes (srptools int_to_bytes): no sign byte, 0 -> [0]. */
        fun bytes(v: BigInteger): ByteArray {
            val raw = v.toByteArray()
            return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
        }
        fun pad(v: BigInteger): ByteArray = bytes(v).let { ByteArray(PAD_LEN - it.size) + it }
    }
}

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
internal fun String.unhex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
