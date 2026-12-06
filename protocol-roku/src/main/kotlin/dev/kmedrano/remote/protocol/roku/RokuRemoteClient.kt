package dev.kmedrano.remote.protocol.roku

import dev.kmedrano.remote.core.ConnectionState
import dev.kmedrano.remote.core.LaunchableApp
import dev.kmedrano.remote.core.PairingInput
import dev.kmedrano.remote.core.PairingResult
import dev.kmedrano.remote.core.RemoteClient
import dev.kmedrano.remote.core.RemoteClientFactory
import dev.kmedrano.remote.core.RemoteCommand
import dev.kmedrano.remote.core.TvDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

val RokuRemoteClientFactory: RemoteClientFactory =
    RemoteClientFactory { device, _, onCredentialUpdated -> RokuRemoteClient(device, onCredentialUpdated) }

/**
 * Roku External Control Protocol (ECP): stateless HTTP on port 8060, documented by Roku, no
 * pairing. "Connected" just means the last device-info probe answered.
 */
internal class RokuRemoteClient(
    override val device: TvDevice,
    private val onCredentialUpdated: (ByteArray) -> Unit,
) : RemoteClient {

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()
    override val availableApps: List<LaunchableApp> = emptyList()

    private val baseUrl = "http://${device.host}:${device.port ?: ECP_PORT}"

    override suspend fun connect(): Result<Unit> {
        _connectionState.value = ConnectionState.Connecting
        return request("GET", "/query/device-info")
            .onSuccess { _connectionState.value = ConnectionState.Connected }
            .onFailure { _connectionState.value = ConnectionState.Error(it.message ?: "Couldn't reach ${device.host}", recoverable = true) }
    }

    // AppContainer only auto-reconnects devices with a stored credential, so persist a marker.
    override suspend fun startPairing(): PairingResult = connect().fold(
        onSuccess = { onCredentialUpdated(PAIRED_MARKER); PairingResult.Success },
        onFailure = { PairingResult.Failed(it.message ?: "Couldn't reach ${device.host}") },
    )

    override suspend fun submitPairingInput(input: PairingInput): PairingResult = startPairing()

    override suspend fun disconnect() {
        _connectionState.value = ConnectionState.Disconnected
    }

    override suspend fun sendCommand(command: RemoteCommand): Result<Unit> =
        request("POST", "/keypress/${command.toRokuKey()}")

    override suspend fun launchApp(app: LaunchableApp): Result<Unit> =
        Result.failure(UnsupportedOperationException("App launching isn't implemented for Roku yet"))

    private suspend fun request(method: String, path: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = URL(baseUrl + path).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = method
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                if (method == "POST") {
                    conn.doOutput = true
                    conn.setFixedLengthStreamingMode(0)
                }
                when (val code = conn.responseCode) {
                    in 200..299 -> Unit
                    403 -> error(
                        "${device.displayName} refused the command. On the TV, set Settings → System → " +
                            "Advanced system settings → Control by mobile apps → Network access to Default.",
                    )
                    else -> error("${device.displayName} answered HTTP $code")
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    private companion object {
        const val ECP_PORT = 8060
        const val TIMEOUT_MS = 3_000
        val PAIRED_MARKER = "roku-ecp".toByteArray(Charsets.UTF_8)
    }
}

internal fun RemoteCommand.toRokuKey(): String = when (this) {
    RemoteCommand.DpadUp -> "Up"
    RemoteCommand.DpadDown -> "Down"
    RemoteCommand.DpadLeft -> "Left"
    RemoteCommand.DpadRight -> "Right"
    RemoteCommand.Select -> "Select"
    RemoteCommand.Back -> "Back"
    RemoteCommand.Home -> "Home"
    RemoteCommand.Menu -> "Info" // the * options button
    RemoteCommand.PlayPause -> "Play" // Roku's Play is a play/pause toggle
    RemoteCommand.VolumeUp -> "VolumeUp"
    RemoteCommand.VolumeDown -> "VolumeDown"
    RemoteCommand.MuteToggle -> "VolumeMute"
    // The UI power button always sends Power(on = false); a toggle keeps it able to turn the TV back on.
    is RemoteCommand.Power -> "Power"
}
