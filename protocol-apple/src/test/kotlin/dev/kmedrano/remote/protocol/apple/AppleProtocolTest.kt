package dev.kmedrano.remote.protocol.apple

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleProtocolTest {

    /** Vectors generated with srptools 1.0.1 (the version pyatv pins) using a fixed client private key. */
    @Test fun srpMatchesSrptools() {
        val srp = SrpClient("1234", "ff25fb09c6b17e36".unhex(), B.unhex(), "1111111111111111111111111111111111111111111111111111111111111111".unhex())
        assertEquals(A, srp.publicKey.hex())
        assertEquals("a4f240f9b56691cfb247df39c854a3f34da48f8f0b9426c441c9b54eeb138f92b4cf3bfabc515c18905cd73e179a4f955e8ac12da6b764ea1b7b2c5aca738088", srp.sessionKey.hex())
        assertEquals("bf3b6ff119f9d0c7fbcfc980ddb52876ff3653ff69da7a4e8588ce422b9699a3a03ef99963f1a78494a00771d4062df509a4e8b29e888085b66d6d9eff41d7b2", srp.proof.hex())
    }

    @Test fun opackPacksCompanionRequest() {
        val packed = Opack.pack(mapOf("_i" to "_hidC", "_t" to 2, "_c" to mapOf("_hBtS" to 1, "_hidC" to 6), "_x" to 40000L))
        assertEquals(
            "e4" + "425f69" + "455f68696443" + "425f74" + "0a" +
                "425f63" + "e2" + "455f68427453" + "09" + "455f68696443" + "0e" +
                "425f78" + "31409c",
            packed.hex(),
        )
    }

    @Test fun opackScalars() {
        assertEquals("04", Opack.pack(null).hex())
        assertEquals("01", Opack.pack(true).hex())
        assertEquals("73000102", Opack.pack(byteArrayOf(0, 1, 2)).hex())
        assertEquals("30ff", Opack.pack(0xFF).hex())
        assertEquals("2f", Opack.pack(0x27).hex())
        assertEquals("32ffffffff", Opack.pack(0xFFFFFFFFL).hex())
        assertEquals("330000000001000000", Opack.pack(0x100000000L).hex())
        assertEquals("6128" + "78".repeat(40), Opack.pack("x".repeat(40)).hex())
        assertEquals("df" + (0..14).joinToString("") { "%02x".format(it + 8) } + "03", Opack.pack((0..14).toList()).hex())
    }

    @Test fun opackRoundTripAndBackReferences() {
        val decoded = Opack.unpack(Opack.pack(mapOf("_pd" to byteArrayOf(9, 8), "_sid" to 0xDEADBEEFL, "s" to "hi"))) as Map<*, *>
        assertArrayEquals(byteArrayOf(9, 8), decoded["_pd"] as ByteArray)
        assertEquals(0xDEADBEEFL, decoded["_sid"])
        assertEquals("hi", decoded["s"])
        // pyatv/Apple encode a repeated value as a back-reference (0xA0 + index).
        val withRef = Opack.unpack(("e2455f68696443" + "09" + "425f69" + "a0").unhex()) as Map<*, *>
        assertEquals(mapOf("_hidC" to 1L, "_i" to "_hidC"), withRef)
        // Endless list terminated by 0x03.
        assertEquals((0L..14L).toList(), Opack.unpack(Opack.pack((0..14).toList())))
    }

    @Test fun tlv8SplitsLongValues() {
        val value = ByteArray(300) { it.toByte() }
        val written = Tlv8.write(Tlv8.IDENTIFIER to value, Tlv8.SEQ_NO to byteArrayOf(3))
        assertEquals(2 + 255 + 2 + 45 + 3, written.size)
        assertEquals(255, written[1].toInt() and 0xFF)
        val read = Tlv8.read(written)
        assertArrayEquals(value, read[Tlv8.IDENTIFIER])
        assertArrayEquals(byteArrayOf(3), read[Tlv8.SEQ_NO])
    }

    @Test fun cryptoHelpers() {
        val key = ByteArray(32) { 7 }
        val nonce = HapCrypto.namedNonce("PS-Msg05")
        assertEquals("00000000" + "PS-Msg05".toByteArray().hex(), nonce.hex())
        val sealed = HapCrypto.chacha(true, key, nonce, "hello".toByteArray(), aad = byteArrayOf(8, 0, 0, 21))
        assertEquals(5 + 16, sealed.size)
        assertEquals("hello", String(HapCrypto.chacha(false, key, nonce, sealed, aad = byteArrayOf(8, 0, 0, 21))))
        assertTrue(runCatching { HapCrypto.chacha(false, key, nonce, sealed, aad = byteArrayOf(8, 0, 0, 22)) }.isFailure)

        val seed = ByteArray(32) { 1 }
        val sig = HapCrypto.ed25519Sign(seed, "msg".toByteArray())
        assertTrue(HapCrypto.ed25519Verify(HapCrypto.ed25519Public(seed), "msg".toByteArray(), sig))

        val x = HapCrypto.X25519KeyPair()
        val y = HapCrypto.X25519KeyPair()
        assertArrayEquals(x.agree(y.public), y.agree(x.public))
    }

    @Test fun credentialsRoundTrip() {
        val creds = HapCredentials(ByteArray(32) { 1 }, ByteArray(32) { 2 }, "atv".toByteArray(), "client".toByteArray())
        val back = HapCredentials.decode(creds.encode())!!
        assertArrayEquals(creds.ltpk, back.ltpk)
        assertArrayEquals(creds.ltsk, back.ltsk)
        assertArrayEquals(creds.atvId, back.atvId)
        assertArrayEquals(creds.clientId, back.clientId)
    }

    private companion object {
        const val B =
            "23819d29bea0885cdd3c98e2ed1ba85665a147deac18e6e48f96cdfa9e90634e3c45f1dae64f80783bc4461b37c5139d" +
            "ba51d4e3bd2fb07385318ddb542333e6c9abd5d60dba982d5d71b06f5af25f63b8472d774c2da7cbe620cb042cab9bda" +
            "1af33be0f27c722fdec0fa90f5cb262d4fa7489d92ba3dfc3f51fe80cc3d32c1d03f8b1654cb0689edcc9304d7512ed9" +
            "afaf498e967f669266ff8fa430ea1015df641678cb398c88fe74fc7b029c67f586f86c972f4a5e8dbeaad5e250236043" +
            "4d37b1460edcc5bd0ed920506975af61615108163760cc1efeba42cf5a8bcd129cc5647b2bc22fcb78734c2af97165c6" +
            "97bd46f27288b14f671c095d481e6603c7095583a2bf53f20541d3702e6694bc7ffa09f719f1b819ccfd763d7426257c" +
            "cba1e79cf3aeed1c71fdea989a0ff001820d5820ca15c0cfc0e0bc8a5fa8ccbf5bcf2dc103988f0832ba33d09b96cedc" +
            "a844c5d5234db979c91a5b57dd7fa772519e9b4ea333163612ac04d7ae5f51bee94940cdc68253a219a5c6deb309deaa"
        const val A =
            "c95341372ca4d0b469f87c0ae37bda635713223b577ef5e8d64a959a54e5395722fea50e71bbd44306055760924a6488" +
            "5805ae13545fcfc7e65f4e7b75c765a112d267f79bffb8353d96ae81cfa64ca7eb687a5dba4cf223b21e1362489ca3e0" +
            "56254b25f610c00643490ea19944f6d3d0872bdcc5fc338bebc8936f30b695924e117f364a4cfc3898eeaa1a4bb98957" +
            "df8eb046eba3cf42558138ca616a1dc7991426292dd258693bbd4c11816e3064e4a7c536f7255ae61735db25e3cf0349" +
            "eb8b3e9848d0aa572b0f809d8983f1b280581aba96104422fcf088b698f8d899115a5653cc473e87f5e45552a5a126c8" +
            "b7fc273bd2cd12bfb15ff3501a572b17608f16c33f6e971081f3af1be37a0a96748f60d204e935f6a5d2a71303aea434" +
            "b45bcb9ab6b4444208d3fdf7a00c07a3ba2a09b56b578170c78ba1573ca2692406ba8d461e43bb3d160f0024a388d723" +
            "4236537e29c3604f666c69d7244eae29a0e8b9fa5ee490890e5892973fa535707fbe8f06e90dcbb99c7b39b5eb2b45fb"
    }
}
