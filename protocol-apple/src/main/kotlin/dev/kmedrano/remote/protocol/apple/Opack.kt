package dev.kmedrano.remote.protocol.apple

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Apple's OPACK serialization, ported from pyatv's `support/opack.py`.
 * Supported values: null, Boolean, Int/Long, Double, String, ByteArray, List, Map<String, *>.
 * Decoded integers are always [Long].
 */
internal object Opack {

    // shortcut: pack never emits back-references (pyatv dedupes repeated values); receivers
    // accept plain values, so only add this if a device ever rejects our messages.
    fun pack(value: Any?): ByteArray = ByteArrayOutputStream().also { write(it, value) }.toByteArray()

    fun unpack(data: ByteArray): Any? = Reader(data).read()

    private fun write(out: ByteArrayOutputStream, value: Any?) {
        when (value) {
            null -> out.write(0x04)
            is Boolean -> out.write(if (value) 0x01 else 0x02)
            is Int -> writeInt(out, value.toLong())
            is Long -> writeInt(out, value)
            is Double -> { out.write(0x36); out.write(le(java.lang.Double.doubleToLongBits(value), 8)) }
            is String -> writeSized(out, value.toByteArray(Charsets.UTF_8), small = 0x40, sized = 0x60)
            is ByteArray -> writeSized(out, value, small = 0x70, sized = 0x90)
            is List<*> -> {
                out.write(0xD0 + minOf(value.size, 0xF))
                value.forEach { write(out, it) }
                if (value.size >= 0xF) out.write(0x03)
            }
            is Map<*, *> -> {
                out.write(0xE0 + minOf(value.size, 0xF))
                value.forEach { (k, v) -> write(out, k); write(out, v) }
                if (value.size >= 0xF) out.write(0x03)
            }
            else -> throw IllegalArgumentException("OPACK can't encode ${value::class}")
        }
    }

    private fun writeInt(out: ByteArrayOutputStream, v: Long) {
        require(v >= 0) { "OPACK negative ints aren't supported" }
        when {
            v < 0x28 -> out.write((v + 8).toInt())
            v <= 0xFF -> { out.write(0x30); out.write(le(v, 1)) }
            v <= 0xFFFF -> { out.write(0x31); out.write(le(v, 2)) }
            v <= 0xFFFFFFFFL -> { out.write(0x32); out.write(le(v, 4)) }
            else -> { out.write(0x33); out.write(le(v, 8)) }
        }
    }

    /** Strings (0x40/0x61..) and bytes (0x70/0x91..) share the same length scheme. */
    private fun writeSized(out: ByteArrayOutputStream, bytes: ByteArray, small: Int, sized: Int) {
        val n = bytes.size.toLong()
        when {
            n <= 0x20 -> out.write(small + bytes.size)
            n <= 0xFF -> { out.write(sized + 1); out.write(le(n, 1)) }
            n <= 0xFFFF -> { out.write(sized + 2); out.write(le(n, 2)) }
            // Strings use 0x63 = 3-byte length, bytes use 0x93 = 4-byte length.
            else -> if (small == 0x40) { out.write(0x63); out.write(le(n, 3)) } else { out.write(0x93); out.write(le(n, 4)) }
        }
        out.write(bytes)
    }

    private fun le(v: Long, size: Int) = ByteArray(size) { i -> (v ushr (8 * i)).toByte() }

    private class Reader(private val d: ByteArray) {
        private var p = 0
        private val objects = mutableListOf<Any?>()

        private fun u8() = d[p++].toInt() and 0xFF
        private fun leInt(size: Int): Long {
            var v = 0L
            for (i in 0 until size) v = v or ((d[p + i].toLong() and 0xFF) shl (8 * i))
            p += size
            return v
        }
        private fun take(n: Int) = d.copyOfRange(p, p + n).also { p += n }

        fun read(): Any? {
            val t = u8()
            var remember = true
            val value: Any? = when {
                t == 0x01 -> true.also { remember = false }
                t == 0x02 -> false.also { remember = false }
                t == 0x04 -> null.also { remember = false }
                t == 0x05 -> take(16) // UUID, kept as raw bytes
                t == 0x06 -> leInt(8) // absolute time, as pyatv: just an integer
                t in 0x08..0x2F -> (t - 8).toLong().also { remember = false }
                t == 0x35 -> ByteBuffer.wrap(take(4)).order(ByteOrder.LITTLE_ENDIAN).float.toDouble()
                t == 0x36 -> ByteBuffer.wrap(take(8)).order(ByteOrder.LITTLE_ENDIAN).double
                (t and 0xF0) == 0x30 -> leInt(1 shl (t and 0xF))
                t in 0x40..0x60 -> String(take(t - 0x40), Charsets.UTF_8)
                t in 0x61..0x64 -> String(take(leInt(t and 0xF).toInt()), Charsets.UTF_8)
                t in 0x70..0x90 -> take(t - 0x70)
                t in 0x91..0x94 -> take(leInt(1 shl ((t and 0xF) - 1)).toInt())
                t in 0xA0..0xC0 -> objects[t - 0xA0]
                t in 0xC1..0xC4 -> objects[leInt(t - 0xC0).toInt()]
                (t and 0xF0) == 0xD0 -> readList(t and 0xF).also { remember = false }
                (t and 0xE0) == 0xE0 -> readMap(t and 0xF).also { remember = false }
                else -> throw IllegalArgumentException("Unknown OPACK tag 0x${t.toString(16)}")
            }
            // Mirrors pyatv: every non-trivial value is remembered once for back-references.
            if (remember && objects.none { same(it, value) }) objects.add(value)
            return value
        }

        private fun readList(count: Int): List<Any?> {
            val out = mutableListOf<Any?>()
            if (count == 0xF) {
                while ((d[p].toInt() and 0xFF) != 0x03) out.add(read())
                p++
            } else repeat(count) { out.add(read()) }
            return out
        }

        private fun readMap(count: Int): Map<Any?, Any?> {
            val out = LinkedHashMap<Any?, Any?>()
            if (count == 0xF) {
                while ((d[p].toInt() and 0xFF) != 0x03) out[read()] = read()
                p++
            } else repeat(count) { out[read()] = read() }
            return out
        }

        private fun same(a: Any?, b: Any?) =
            if (a is ByteArray && b is ByteArray) a.contentEquals(b) else a == b
    }
}

/** HAP TLV8: values over 255 bytes are split into consecutive chunks with the same tag. */
internal object Tlv8 {
    const val METHOD = 0x00
    const val IDENTIFIER = 0x01
    const val SALT = 0x02
    const val PUBLIC_KEY = 0x03
    const val PROOF = 0x04
    const val ENCRYPTED_DATA = 0x05
    const val SEQ_NO = 0x06
    const val ERROR = 0x07
    const val SIGNATURE = 0x0A
    const val NAME = 0x11

    fun write(vararg items: Pair<Int, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((tag, value) in items) {
            var pos = 0
            while (pos < value.size) {
                val size = minOf(255, value.size - pos)
                out.write(tag); out.write(size); out.write(value, pos, size)
                pos += size
            }
        }
        return out.toByteArray()
    }

    fun read(data: ByteArray): Map<Int, ByteArray> {
        val out = LinkedHashMap<Int, ByteArray>()
        var p = 0
        while (p + 2 <= data.size) {
            val tag = data[p].toInt() and 0xFF
            val len = data[p + 1].toInt() and 0xFF
            val chunk = data.copyOfRange(p + 2, p + 2 + len)
            out[tag] = out[tag]?.plus(chunk) ?: chunk
            p += 2 + len
        }
        return out
    }
}
