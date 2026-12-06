package dev.kmedrano.remote.protocol.apple

import android.content.Context
import dev.kmedrano.remote.core.ConnectionState
import dev.kmedrano.remote.core.LaunchableApp
import dev.kmedrano.remote.core.PairingInput
import dev.kmedrano.remote.core.PairingInputKind
import dev.kmedrano.remote.core.PairingResult
import dev.kmedrano.remote.core.RemoteClient
import dev.kmedrano.remote.core.RemoteClientFactory
import dev.kmedrano.remote.core.RemoteCommand
import dev.kmedrano.remote.core.TvDevice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.UUID

/** Needs a [Context] for mDNS: Companion's port is assigned per device. */
fun appleTvRemoteClientFactory(context: Context): RemoteClientFactory {
    val appContext = context.applicationContext
    return RemoteClientFactory { device, storedCredential, onCredentialUpdated ->
        AppleTvRemoteClient(device, storedCredential, onCredentialUpdated) { host ->
            device.port ?: CompanionDiscovery.resolvePort(appContext, host)
        }
    }
}

/**
 * Apple TV over the Companion protocol (what the iOS Control Center remote uses), ported from
 * pyatv: HAP pair-setup with an on-screen PIN once, then pair-verify + encrypted OPACK
 * `_hidC` button presses on every connection.
 */
internal class AppleTvRemoteClient(
    override val device: TvDevice,
    storedCredential: ByteArray?,
    private val onCredentialUpdated: (ByteArray) -> Unit,
    private val resolvePort: suspend (String) -> Int,
) : RemoteClient {

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()
    override val availableApps: List<LaunchableApp> = emptyList()

    private var credentials = storedCredential?.let(HapCredentials::decode)
    private var connection: CompanionConnection? = null
    private val connectLock = Mutex()

    private class PendingPairing(val connection: CompanionConnection, val salt: ByteArray, val serverPublic: ByteArray)
    private var pairing: PendingPairing? = null

    // shortcut: no power-state tracking; the UI's single power button alternates sleep/wake
    // from what this app last sent. Read TVSystemStatus events if it drifts in practice.
    private var asleep = false

    override suspend fun startPairing(): PairingResult = runCatching {
        pairing?.connection?.close()
        _connectionState.value = ConnectionState.Connecting
        val conn = open()
        val tlv = try {
            pairingData(
                conn.exchangeAuth(
                    FrameType.PS_START,
                    mapOf("_pd" to Tlv8.write(Tlv8.METHOD to byteArrayOf(0), Tlv8.SEQ_NO to byteArrayOf(1)), "_pwTy" to 1),
                ),
            )
        } catch (e: Exception) {
            conn.close()
            throw e
        }
        pairing = PendingPairing(conn, tlv.getValue(Tlv8.SALT), tlv.getValue(Tlv8.PUBLIC_KEY))
        _connectionState.value = ConnectionState.AwaitingPairingConfirmation(PairingInputKind.NUMERIC_PIN)
        PairingResult.NeedsInput(PairingInputKind.NUMERIC_PIN)
    }.getOrElse { fail(it) }

    override suspend fun submitPairingInput(input: PairingInput): PairingResult {
        val pin = (input as? PairingInput.Code)?.value?.trim()
            ?: return PairingResult.NeedsInput(PairingInputKind.NUMERIC_PIN)
        val pending = pairing ?: return PairingResult.Failed("Pairing hasn't started")
        return runCatching {
            _connectionState.value = ConnectionState.Connecting
            val conn = pending.connection
            val seed = ByteArray(32).also { HapCrypto.random.nextBytes(it) }
            val publicKey = HapCrypto.ed25519Public(seed)
            val clientId = UUID.randomUUID().toString().toByteArray()
            val srp = SrpClient(pin, pending.salt, pending.serverPublic, ByteArray(32).also { HapCrypto.random.nextBytes(it) })

            // M3 -> M4: SRP proof. A wrong PIN comes back as a TLV error here.
            pairingData(
                conn.exchangeAuth(
                    FrameType.PS_NEXT,
                    mapOf("_pd" to Tlv8.write(Tlv8.SEQ_NO to byteArrayOf(3), Tlv8.PUBLIC_KEY to srp.publicKey, Tlv8.PROOF to srp.proof), "_pwTy" to 1),
                ),
            )

            // M5 -> M6: exchange long-term Ed25519 keys under the SRP session key.
            val signX = HapCrypto.hkdf("Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info", srp.sessionKey)
            val encKey = HapCrypto.hkdf("Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info", srp.sessionKey)
            val m5 = Tlv8.write(
                Tlv8.IDENTIFIER to clientId,
                Tlv8.PUBLIC_KEY to publicKey,
                Tlv8.SIGNATURE to HapCrypto.ed25519Sign(seed, signX + clientId + publicKey),
                Tlv8.NAME to Opack.pack(mapOf("name" to APP_NAME)),
            )
            val m6 = pairingData(
                conn.exchangeAuth(
                    FrameType.PS_NEXT,
                    mapOf(
                        "_pd" to Tlv8.write(
                            Tlv8.SEQ_NO to byteArrayOf(5),
                            Tlv8.ENCRYPTED_DATA to HapCrypto.chacha(true, encKey, HapCrypto.namedNonce("PS-Msg05"), m5),
                        ),
                        "_pwTy" to 1,
                    ),
                ),
            )
            val atv = Tlv8.read(HapCrypto.chacha(false, encKey, HapCrypto.namedNonce("PS-Msg06"), m6.getValue(Tlv8.ENCRYPTED_DATA)))
            val creds = HapCredentials(atv.getValue(Tlv8.PUBLIC_KEY), seed, atv.getValue(Tlv8.IDENTIFIER), clientId)

            credentials = creds
            onCredentialUpdated(creds.encode())
            conn.close()
            pairing = null
            connect().getOrThrow()
            PairingResult.Success
        }.getOrElse {
            // HAP can't resume after a failed step; the next attempt starts again from M1.
            pending.connection.close()
            pairing = null
            fail(it)
        }
    }

    override suspend fun connect(): Result<Unit> = connectLock.withLock {
        if (connection?.isOpen == true) return@withLock Result.success(Unit)
        val creds = credentials ?: return@withLock Result.failure(IllegalStateException("${device.displayName} isn't paired yet"))
        runCatching {
            _connectionState.value = ConnectionState.Connecting
            val conn = open()
            try {
                pairVerify(conn, creds)
                startSession(conn, creds)
            } catch (e: Exception) {
                conn.close()
                throw e
            }
            connection = conn
            _connectionState.value = ConnectionState.Connected
        }.onFailure { fail(it) }
    }

    override suspend fun disconnect() {
        pairing?.connection?.close()
        pairing = null
        connection?.close()
        connection = null
        _connectionState.value = ConnectionState.Disconnected
    }

    override suspend fun sendCommand(command: RemoteCommand): Result<Unit> {
        val hid = when (command) {
            RemoteCommand.DpadUp -> Hid.UP
            RemoteCommand.DpadDown -> Hid.DOWN
            RemoteCommand.DpadLeft -> Hid.LEFT
            RemoteCommand.DpadRight -> Hid.RIGHT
            RemoteCommand.Select -> Hid.SELECT
            RemoteCommand.Back -> Hid.MENU // Apple's "Menu"/"<" button is back
            RemoteCommand.Home -> Hid.HOME
            RemoteCommand.PlayPause -> Hid.PLAY_PAUSE
            RemoteCommand.VolumeUp -> Hid.VOLUME_UP
            RemoteCommand.VolumeDown -> Hid.VOLUME_DOWN
            is RemoteCommand.Power -> if (asleep) Hid.WAKE else Hid.SLEEP
            RemoteCommand.Menu, RemoteCommand.MuteToggle ->
                return Result.failure(UnsupportedOperationException("Apple TV's remote has no ${if (command == RemoteCommand.Menu) "options" else "mute"} button"))
        }
        return runCatching {
            connect().getOrThrow()
            val conn = connection ?: throw IOException("Not connected to ${device.displayName}")
            if (command is RemoteCommand.Power) {
                conn.request("_hidC", mapOf("_hBtS" to 2, "_hidC" to hid)) // pyatv sends wake/sleep as a release only
                asleep = !asleep
            } else {
                conn.request("_hidC", mapOf("_hBtS" to 1, "_hidC" to hid))
                conn.request("_hidC", mapOf("_hBtS" to 2, "_hidC" to hid))
            }
            Unit
        }
    }

    override suspend fun launchApp(app: LaunchableApp): Result<Unit> =
        Result.failure(UnsupportedOperationException("App launching isn't implemented for Apple TV yet"))

    private suspend fun open(): CompanionConnection {
        val port = resolvePort(device.host)
        return CompanionConnection.open(device.host, port) {
            if (_connectionState.value is ConnectionState.Connected) _connectionState.value = ConnectionState.Disconnected
        }
    }

    /** HAP pair-verify: fresh X25519 exchange, both sides sign it with their long-term keys. */
    private suspend fun pairVerify(conn: CompanionConnection, creds: HapCredentials) {
        val ephemeral = HapCrypto.X25519KeyPair()
        val m2 = pairingData(
            conn.exchangeAuth(
                FrameType.PV_START,
                mapOf("_pd" to Tlv8.write(Tlv8.SEQ_NO to byteArrayOf(1), Tlv8.PUBLIC_KEY to ephemeral.public), "_auTy" to 4),
            ),
        )
        val serverPublic = m2.getValue(Tlv8.PUBLIC_KEY)
        val shared = ephemeral.agree(serverPublic)
        val key = HapCrypto.hkdf("Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info", shared)

        val inner = Tlv8.read(HapCrypto.chacha(false, key, HapCrypto.namedNonce("PV-Msg02"), m2.getValue(Tlv8.ENCRYPTED_DATA)))
        val identifier = inner.getValue(Tlv8.IDENTIFIER)
        if (!identifier.contentEquals(creds.atvId)) throw IOException("Unexpected device; remove and re-add ${device.displayName}")
        if (!HapCrypto.ed25519Verify(creds.ltpk, serverPublic + identifier + ephemeral.public, inner.getValue(Tlv8.SIGNATURE))) {
            throw IOException("${device.displayName} failed verification; remove and re-add it")
        }

        val m3 = Tlv8.write(
            Tlv8.IDENTIFIER to creds.clientId,
            Tlv8.SIGNATURE to HapCrypto.ed25519Sign(creds.ltsk, ephemeral.public + creds.clientId + serverPublic),
        )
        pairingData(
            conn.exchangeAuth(
                FrameType.PV_NEXT,
                mapOf("_pd" to Tlv8.write(Tlv8.SEQ_NO to byteArrayOf(3), Tlv8.ENCRYPTED_DATA to HapCrypto.chacha(true, key, HapCrypto.namedNonce("PV-Msg03"), m3))),
            ),
        )
        conn.enableEncryption(
            outputKey = HapCrypto.hkdf("", "ClientEncrypt-main", shared),
            inputKey = HapCrypto.hkdf("", "ServerEncrypt-main", shared),
        )
    }

    private suspend fun startSession(conn: CompanionConnection, creds: HapCredentials) {
        val stableId = creds.clientId.hex().take(12)
        conn.request(
            "_systemInfo",
            mapOf(
                "_bf" to 0, "_cf" to 512, "_clFl" to 128,
                "_i" to stableId, // a null _i stops TVSystemStatus events (pyatv note)
                "_idsID" to creds.clientId,
                "_pubID" to stableId.chunked(2).joinToString(":").uppercase(),
                "_sf" to 256, "_sv" to "170.18",
                "model" to "iPhone14,2", "name" to APP_NAME,
            ),
        )
        conn.request("_sessionStart", mapOf("_srvT" to "com.apple.tvremoteservices", "_sid" to (HapCrypto.random.nextInt().toLong() and 0xFFFFFFFFL)))
    }

    /** Pulls the TLV8 `_pd` blob out of an auth reply, turning a HAP error into a readable failure. */
    private fun pairingData(reply: Map<*, *>): Map<Int, ByteArray> {
        val tlv = Tlv8.read(reply["_pd"] as? ByteArray ?: throw IOException("No pairing data from ${device.displayName}"))
        tlv[Tlv8.ERROR]?.let { code ->
            throw IOException(
                when (code.firstOrNull()?.toInt()) {
                    2 -> "Wrong PIN, try again"
                    3, 5 -> "Too many attempts; wait a bit and try again"
                    4 -> "${device.displayName} has too many paired devices"
                    6, 7 -> "${device.displayName} is busy pairing with something else"
                    else -> "${device.displayName} rejected pairing (error ${code.hex()})"
                },
            )
        }
        return tlv
    }

    private fun fail(e: Throwable): PairingResult {
        _connectionState.value = ConnectionState.Error(e.message ?: "Couldn't reach ${device.host}", recoverable = true)
        return PairingResult.Failed(e.message ?: "Couldn't reach ${device.host}")
    }

    private object Hid {
        const val UP = 1
        const val DOWN = 2
        const val LEFT = 3
        const val RIGHT = 4
        const val MENU = 5
        const val SELECT = 6
        const val HOME = 7
        const val VOLUME_UP = 8
        const val VOLUME_DOWN = 9
        const val SLEEP = 12
        const val WAKE = 13
        const val PLAY_PAUSE = 14
    }

    private companion object {
        const val APP_NAME = "Universal Remote"
    }
}
