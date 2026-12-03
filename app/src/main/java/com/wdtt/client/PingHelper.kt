package com.wdtt.client

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import java.io.BufferedReader
import java.io.InputStreamReader

object PingHelper {
    val pingResults = androidx.compose.runtime.mutableStateMapOf<String, Long>()
    val pingingState = androidx.compose.runtime.mutableStateMapOf<String, Boolean>()

    fun usesTunnelLatency(
        profile: ConnectionProfile,
        subscriptions: List<ProfileSubscription>,
        vkAuthMode: String,
    ): Boolean = !vkAuthMode.equals("anonymous", ignoreCase = true) ||
        (profile.groupId.isNotBlank() && subscriptions.any {
            it.groupId == profile.groupId && it.isPrivateerMobile()
        })

    /**
     * Executes a ping command via the proxy-turn-vk Go binary in -ping-only mode.
     * Returns milliseconds, -1 on failure, or null for profiles that use tunnel latency.
     */
    private const val PING_TIMEOUT_MS = 60_000L

    suspend fun measurePing(context: android.content.Context, profile: ConnectionProfile): Long? = withContext(Dispatchers.IO) {
        val store = SettingsStore(context)
        if (!store.vkAuthMode.first().equals("anonymous", ignoreCase = true) ||
            ProfilesStore(context).isPrivateerMobileProfile(profile.id)
        ) return@withContext null
        android.util.Log.d("PingHelper", "=== Starting ping for profile: ${profile.id} peer=${profile.peer} ===")
        try {
            val binaryPath = context.applicationInfo.nativeLibraryDir + "/libclient.so"
            val binaryFile = java.io.File(binaryPath)
            if (!binaryFile.exists()) {
                android.util.Log.e("PingHelper", "Binary not found at $binaryPath")
                return@withContext -1L
            }
            android.util.Log.d("PingHelper", "Binary exists: ${binaryFile.canExecute()}")

            // We use the first hash if there are multiple
            android.util.Log.d("PingHelper", "Raw vkHashes: '${profile.vkHashes}' (len=${profile.vkHashes.length})")
            val parts = profile.vkHashes.split(Regex("[,\\s\\n]+"))
            android.util.Log.d("PingHelper", "Split parts: $parts")
            val firstHash = parts.firstOrNull { it.isNotBlank() } ?: ""
            if (firstHash.isBlank()) {
                android.util.Log.e("PingHelper", "No valid hash found in vkHashes='${profile.vkHashes}'")
                return@withContext -1L
            }
            android.util.Log.d("PingHelper", "Hash: ${firstHash.take(8)}... Peer: ${profile.peer}")

            val manualPorts = store.manualPortsEnabled.first()
            val defaultPort = if (manualPorts) store.serverDtlsPort.first() else 56000
            val peerWithPort = PeerAddress.ensurePort(profile.peer, defaultPort)

            val cmd = mutableListOf(
                binaryPath,
                "-ping-only",
                "-peer", peerWithPort,
                "-vk", firstHash,
                "-password", profile.password
            )
            android.util.Log.d("PingHelper", "Command: ${cmd.joinToString(" ") { if (it == profile.password) "***" else it }}")

            val processBuilder = ProcessBuilder(cmd)
            processBuilder.directory(context.filesDir)
            processBuilder.redirectErrorStream(true) // Merge stderr into stdout
            val env = processBuilder.environment()
            env["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir

            val process = processBuilder.start()
            android.util.Log.d("PingHelper", "Process started, reading output...")

            var timeMs = -1L

            // Read merged stdout+stderr synchronously (since redirectErrorStream=true)
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val outputJob = launch(Dispatchers.IO) {
                try {
                    reader.forEachLine { line ->
                        android.util.Log.d("PingHelper", "OUTPUT: $line")
                        if (line.startsWith("PING_RESULT|")) {
                            val timeStr = line.substringAfter("PING_RESULT|").trim()
                            timeMs = timeStr.toLongOrNull() ?: -1L
                        } else if (line.startsWith("PING_ERROR|")) {
                            android.util.Log.e("PingHelper", "PING_ERROR: $line")
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("PingHelper", "Error reading output", e)
                }
            }

            // Бюджет времени. Прежние 20 секунд не покрывали реальный путь:
            // старт процесса + пять запросов к VK за ключами + дозвон до TURN +
            // рукопожатие DTLS. В боевом подключении на одно только рукопожатие
            // отведено 50 секунд — замер просто не успевал и всегда возвращал -1.
            var exitVal = -1
            try {
                withTimeout(PING_TIMEOUT_MS) {
                    while (process.isAlive) {
                        delay(100)
                    }
                }
                exitVal = process.exitValue()
                // Дожидаемся читателя, а не спим наугад: строка PING_RESULT могла
                // прийти позже фиксированной паузы, и результат терялся.
                outputJob.join()
            } catch (e: TimeoutCancellationException) {
                android.util.Log.e("PingHelper", "Ping process timed out after ${PING_TIMEOUT_MS / 1000}s")
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }

            android.util.Log.d("PingHelper", "Process finished: exitVal=$exitVal timeMs=$timeMs")

            if (timeMs != -1L) {
                return@withContext timeMs
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("PingHelper", "Exception during ping", e)
        }
        return@withContext -1L
    }
}
