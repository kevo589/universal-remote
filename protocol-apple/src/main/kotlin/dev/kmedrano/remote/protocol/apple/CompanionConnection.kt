package dev.kmedrano.remote.protocol.apple

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/** Companion frame types (subset of pyatv's FrameType that this client uses). */
internal enum class FrameType(val code: Int) { PS_START(3), PS_NEXT(4), PV_START(5), PV_NEXT(6), E_OPACK(8) }

/**
 * One TCP connection to an Apple TV's Companion port: 4-byte frame header (type + 24-bit
 * big-endian length), OPACK payloads, and ChaCha20-Poly1305 once [enableEncryption] is called.
 * Ported from pyatv's protocols/companion/connection.py + protocol.py.
 */
internal class CompanionConnection private constructor(
    private val socket: Socket,
    private val onClosed: () -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val input = DataInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()
    private val writeLock = Mutex()
    private val pending = ConcurrentHashMap<Any, CompletableDeferred<Map<*, *>>>()
    private var xid = HapCrypto.random.nextInt(0x10000).toLong()

    @Volatile private var outKey: ByteArray? = null
    @Volatile private var inKey: ByteArray? = null
    private var outCounter = 0L
    private var inCounter = 0L

    @Volatile var isOpen = true
        private set

    init {
        scope.launch { readLoop() }
    }

    fun enableEncryption(outputKey: ByteArray, inputKey: ByteArray) {
        outKey = outputKey
        inKey = inputKey
    }

    /** PS_* / PV_* exchange. *_Start is only used for the first message; replies always come as *_Next. */
    suspend fun exchangeAuth(type: FrameType, data: Map<String, Any?>): Map<*, *> {
        val replyType = when (type) {
            FrameType.PS_START -> FrameType.PS_NEXT
            FrameType.PV_START -> FrameType.PV_NEXT
            else -> type
        }
        return exchange(type, data, key = replyType)
    }

    /** E_OPACK request (`_t` = 2); the reply is matched on its `_x` transaction id. */
    suspend fun request(identifier: String, content: Map<String, Any?>): Map<*, *> {
        val id = synchronized(this) { xid++ }
        val reply = exchange(FrameType.E_OPACK, mapOf("_i" to identifier, "_t" to 2, "_c" to content, "_x" to id), key = id)
        reply["_em"]?.let { throw IOException("$identifier failed: $it") }
        return reply
    }

    fun close() {
        synchronized(this) {
            if (!isOpen) return
            isOpen = false
        }
        runCatching { socket.close() }
        pending.values.forEach { it.completeExceptionally(IOException("Connection closed")) }
        pending.clear()
        scope.cancel()
        onClosed()
    }

    private suspend fun exchange(type: FrameType, data: Map<String, Any?>, key: Any): Map<*, *> {
        val reply = CompletableDeferred<Map<*, *>>()
        pending[key] = reply
        try {
            send(type, Opack.pack(data))
            return withTimeout(TIMEOUT_MS) { reply.await() }
        } finally {
            pending.remove(key, reply)
        }
    }

    private suspend fun send(type: FrameType, payload: ByteArray) = withContext(Dispatchers.IO) {
        writeLock.withLock {
            val key = outKey
            val length = payload.size + if (key != null && payload.isNotEmpty()) TAG_LENGTH else 0
            val header = byteArrayOf(type.code.toByte(), (length shr 16).toByte(), (length shr 8).toByte(), length.toByte())
            val body = if (key != null && payload.isNotEmpty()) {
                HapCrypto.chacha(true, key, counterNonce(outCounter++), payload, aad = header)
            } else payload
            output.write(header + body)
            output.flush()
        }
    }

    private fun readLoop() {
        try {
            val header = ByteArray(4)
            while (isOpen) {
                input.readFully(header)
                val length = ((header[1].toInt() and 0xFF) shl 16) or ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
                var payload = ByteArray(length).also { input.readFully(it) }
                val key = inKey
                if (key != null && payload.isNotEmpty()) {
                    payload = HapCrypto.chacha(false, key, counterNonce(inCounter++), payload, aad = header)
                }
                dispatch(header[0].toInt() and 0xFF, payload)
            }
        } catch (_: Exception) {
            // Socket closed or a frame failed to decrypt: either way this connection is done.
        } finally {
            close()
        }
    }

    private fun dispatch(type: Int, payload: ByteArray) {
        val message = runCatching { Opack.unpack(payload) as? Map<*, *> }.getOrNull() ?: return
        val key: Any? = when (type) {
            FrameType.PS_NEXT.code -> FrameType.PS_NEXT
            FrameType.PV_NEXT.code -> FrameType.PV_NEXT
            // Only responses (_t = 3) answer a request; events (_t = 1) are ignored for now.
            FrameType.E_OPACK.code -> if (message["_t"] == 3L) message["_x"] else null
            else -> null
        }
        key?.let { pending.remove(it)?.complete(message) }
    }

    /** Session nonce: 64-bit little-endian counter in the first bytes of a 12-byte nonce. */
    private fun counterNonce(counter: Long) = ByteArray(12) { i -> if (i < 8) (counter ushr (8 * i)).toByte() else 0 }

    companion object {
        private const val TAG_LENGTH = 16
        private const val TIMEOUT_MS = 5_000L
        private const val CONNECT_TIMEOUT_MS = 5_000

        suspend fun open(host: String, port: Int, onClosed: () -> Unit): CompanionConnection = withContext(Dispatchers.IO) {
            val socket = Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            }
            CompanionConnection(socket, onClosed)
        }
    }
}
