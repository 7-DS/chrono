package com.chrono.ssh.core.service

import com.chrono.ssh.core.model.ServerProfile
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ReachabilityResult(
    val reachable: Boolean,
    val latencyMs: Int?,
    val message: String
)

class TcpReachabilityProbe(
    private val timeoutMs: Int = 1500
) {
    suspend fun probe(profile: ServerProfile): ReachabilityResult = withContext(Dispatchers.IO) {
        var connected = false
        var errorMessage: String? = null
        val effectiveTimeoutMs = timeoutMs.coerceAtLeast(100)
        val elapsed = measureTimeMillis {
            if (profile.port !in 1..65535) {
                errorMessage = "Invalid port ${profile.port}"
            } else {
                var activeSocket: Socket? = null
                try {
                    kotlinx.coroutines.withTimeout(effectiveTimeoutMs.toLong() + 250L) {
                        val address = java.net.InetAddress.getByName(profile.host)
                        val socket = Socket()
                        activeSocket = socket
                        socket.use {
                            it.connect(InetSocketAddress(address, profile.port), effectiveTimeoutMs)
                            connected = true
                        }
                    }
                } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                    errorMessage = "Timed out after $effectiveTimeoutMs ms"
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (error: Exception) {
                    errorMessage = error.message ?: error::class.java.simpleName
                } finally {
                    runCatching { activeSocket?.close() }
                }
            }
        }.toInt()

        if (connected) {
            ReachabilityResult(
                reachable = true,
                latencyMs = elapsed.coerceAtLeast(1),
                message = "TCP reachable at ${profile.host}:${profile.port} in ${elapsed.coerceAtLeast(1)} ms"
            )
        } else {
            ReachabilityResult(
                reachable = false,
                latencyMs = null,
                message = "TCP probe failed for ${profile.host}:${profile.port}: ${errorMessage ?: "unreachable"}"
            )
        }
    }
}
