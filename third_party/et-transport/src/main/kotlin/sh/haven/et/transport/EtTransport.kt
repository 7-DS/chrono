package sh.haven.et.transport

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import sh.haven.et.EtLogger
import sh.haven.et.NoOpEtLogger
import sh.haven.et.crypto.EtCrypto
import sh.haven.et.protocol.EtProtocol
import java.io.Closeable
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val TAG = "EtTransport"
private const val STEADY_STATE_READ_TIMEOUT_MS = 20_000
private const val MAX_MISSED_KEEP_ALIVES = 2

/**
 * Pure Kotlin ET client transport.
 *
 * Manages a TCP connection to an Eternal Terminal server using the
 * ET wire protocol (XSalsa20-Poly1305 encrypted, protobuf-framed).
 *
 * Lifecycle:
 * 1. SSH bootstrap runs externally (exec etterminal, get id/passkey)
 * 2. [start] connects TCP, sends ConnectRequest, receives ConnectResponse
 * 3. Exchanges encrypted InitialPayload/InitialResponse
 * 4. Enters steady-state: TERMINAL_BUFFER packets for stdin/stdout,
 *    TERMINAL_INFO for resize, KEEP_ALIVE for heartbeats
 *
 * @param serverHost Host to connect to (IP or hostname)
 * @param port ET server port (default 2022)
 * @param clientId 16-char client ID from etterminal bootstrap
 * @param passkey 32-char passkey from etterminal bootstrap
 * @param onOutput Callback for received terminal data (buffer, offset, length)
 * @param onDisconnect Callback when connection drops (cleanExit: Boolean)
 * @param logger Optional logger implementation
 */
class EtTransport(
    private val serverHost: String,
    private val port: Int,
    private val clientId: String,
    private val passkey: String,
    private val onOutput: (ByteArray, Int, Int) -> Unit,
    private val onDisconnect: ((Boolean) -> Unit)? = null,
    private val logger: EtLogger = NoOpEtLogger,
) : Closeable {

    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile private var socket: Socket? = null
    @Volatile private var outputStream: OutputStream? = null
    @Volatile private var readJob: Job? = null
    @Volatile private var writer: EtCrypto? = null
    @Volatile private var reader: EtCrypto? = null
    private val writeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "et-writer").apply { isDaemon = true }
    }

    /**
     * Start the ET transport. Call from a coroutine scope.
     * Connects TCP, performs handshake, then enters read loop.
     */
    fun start(scope: CoroutineScope) {
        if (closed.get() || !started.compareAndSet(false, true)) return
        logger.d(TAG, "Starting ET transport: $serverHost:$port")

        readJob = scope.launch(Dispatchers.IO) {
            var sock: Socket? = null
            try {
                val s = Socket()
                sock = s
                s.connect(InetSocketAddress(serverHost, port), 10_000)
                s.tcpNoDelay = true
                s.soTimeout = 10_000  // Timeout for all handshake reads
                if (closed.get()) {
                    runCatching { s.close() }
                    return@launch
                }
                socket = s
                val input = s.getInputStream()
                val output = s.getOutputStream()

                // Phase 1: Unencrypted handshake
                logger.d(TAG, "Sending ConnectRequest (clientId=${clientId.take(6)}...)")
                val request = EtProtocol.encodeConnectRequest(clientId, EtProtocol.PROTOCOL_VERSION)
                EtProtocol.writeHandshakeMessage(output, request)

                val responseBytes = EtProtocol.readHandshakeMessage(input)
                val (status, error) = EtProtocol.decodeConnectResponse(responseBytes)
                logger.d(TAG, "ConnectResponse: status=$status error=$error")

                when (status) {
                    EtProtocol.STATUS_NEW_CLIENT -> {}
                    EtProtocol.STATUS_RETURNING_CLIENT -> {
                        logger.d(TAG, "Returning client — recovery not yet implemented")
                    }
                    EtProtocol.STATUS_INVALID_KEY -> throw Exception("ET server rejected key (INVALID_KEY)")
                    EtProtocol.STATUS_MISMATCHED_PROTOCOL -> throw Exception("ET protocol version mismatch")
                    else -> throw Exception("Unknown ConnectResponse status: $status")
                }

                // Phase 2: Set up encryption locally until Phase 3 handshake completes
                val keyBytes = passkey.toByteArray(Charsets.US_ASCII)
                val w: EtCrypto
                val r: EtCrypto
                try {
                    w = EtCrypto(keyBytes, EtCrypto.CLIENT_SERVER_NONCE_MSB)
                    r = EtCrypto(keyBytes, EtCrypto.SERVER_CLIENT_NONCE_MSB)
                } finally {
                    keyBytes.fill(0)
                }

                try {
                    // Phase 3: Send encrypted InitialPayload directly before publishing writer/reader to writeExecutor
                    val initialPayload = EtProtocol.encodeInitialPayload(jumphost = false)
                    val encrypted = w.encrypt(initialPayload)
                    EtProtocol.writeDataPacket(output, true, EtProtocol.HEADER_INITIAL_PAYLOAD, encrypted)

                    val (respEncrypted, respHeader, respPayload) = EtProtocol.readDataPacket(input)
                    if (!respEncrypted) {
                        throw Exception("ET server sent unencrypted InitialResponse")
                    }
                    if (respHeader != EtProtocol.HEADER_INITIAL_RESPONSE) {
                        throw Exception("Unexpected ET header after InitialPayload: ${respHeader.toInt() and 0xFF}")
                    }
                    val decryptedResp = r.decrypt(respPayload)
                    val respError = EtProtocol.decodeInitialResponse(decryptedResp)
                    if (respError != null && respError.isNotEmpty()) {
                        throw Exception("ET InitialResponse error: $respError")
                    }
                } catch (e: Throwable) {
                    w.clear()
                    r.clear()
                    throw e
                }
                logger.d(TAG, "Handshake complete")

                if (closed.get()) {
                    w.clear()
                    r.clear()
                    return@launch
                }
                outputStream = output
                writer = w
                reader = r

                // Use a bounded read timeout in steady state so half-open TCP connections
                // trigger keepalive probes and eventually fail instead of hanging forever.
                s.soTimeout = STEADY_STATE_READ_TIMEOUT_MS
                var missedKeepAlives = 0

                // Phase 4: Steady-state read loop
                while (!closed.get()) {
                    val packet = try {
                        EtProtocol.readDataPacket(input)
                    } catch (_: java.net.SocketTimeoutException) {
                        if (closed.get()) break
                        missedKeepAlives += 1
                        if (missedKeepAlives > MAX_MISSED_KEEP_ALIVES) {
                            throw java.io.IOException("ET connection timed out waiting for keepalive")
                        }
                        sendEncryptedPacket(output, EtProtocol.HEADER_KEEP_ALIVE, ByteArray(0))
                        continue
                    }
                    missedKeepAlives = 0
                    val (pktEncrypted, header, payload) = packet
                    if (!pktEncrypted) {
                        throw Exception("ET server sent unencrypted data packet (header=${header.toInt() and 0xFF})")
                    }
                    val decrypted = synchronized(readerLock) {
                        if (closed.get()) return@launch
                        r.decrypt(payload)
                    }

                    when (header) {
                        EtProtocol.HEADER_TERMINAL_BUFFER -> {
                            val termData = EtProtocol.decodeTerminalBuffer(decrypted)
                            if (termData.isNotEmpty() && !closed.get()) {
                                onOutput(termData, 0, termData.size)
                            }
                        }
                        EtProtocol.HEADER_KEEP_ALIVE -> {
                            sendEncryptedPacket(output, EtProtocol.HEADER_KEEP_ALIVE, ByteArray(0))
                        }
                        EtProtocol.HEADER_TERMINAL_INFO -> {}
                        else -> logger.d(TAG, "Ignoring packet header=${header.toInt() and 0xFF}")
                    }
                }

                if (!closed.get()) {
                    logger.d(TAG, "EOF")
                    notifyDisconnect(true)
                }
            } catch (_: java.io.EOFException) {
                if (!closed.get()) {
                    logger.d(TAG, "EOF")
                    notifyDisconnect(true)
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    logger.e(TAG, "Transport error: ${e.message}", e)
                    notifyDisconnect(false)
                }
            } finally {
                runCatching { sock?.close() }
                close()
            }
        }
    }

    private val readerLock = Any()

    /**
     * Send keyboard input to the ET server.
     * Safe to call from any thread.
     */
    fun sendInput(data: ByteArray) {
        if (closed.get()) return
        if (writer == null || outputStream == null) return
        val copy = data.copyOf()
        try {
            writeExecutor.execute {
                if (closed.get()) return@execute
                val w = writer ?: return@execute
                val out = outputStream ?: return@execute
                try {
                    val payload = EtProtocol.encodeTerminalBuffer(copy)
                    val encrypted = w.encrypt(payload)
                    EtProtocol.writeDataPacket(out, true, EtProtocol.HEADER_TERMINAL_BUFFER, encrypted)
                } catch (e: Exception) {
                    handleWriteFailure("Send error", e)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    /**
     * Notify the ET server of a terminal resize.
     */
    fun resize(cols: Int, rows: Int) {
        if (closed.get()) return
        if (writer == null || outputStream == null) return
        try {
            writeExecutor.execute {
                if (closed.get()) return@execute
                val w = writer ?: return@execute
                val out = outputStream ?: return@execute
                try {
                    val payload = EtProtocol.encodeTerminalInfo(rows = rows, cols = cols)
                    val encrypted = w.encrypt(payload)
                    EtProtocol.writeDataPacket(out, true, EtProtocol.HEADER_TERMINAL_INFO, encrypted)
                } catch (e: Exception) {
                    handleWriteFailure("Resize error", e)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    /** Send an encrypted packet on the IO thread (called from read loop). */
    private fun sendEncryptedPacket(out: OutputStream, header: Byte, plaintext: ByteArray) {
        // Called from the read loop (already on IO thread), must serialize with writeExecutor
        try {
            writeExecutor.execute {
                if (closed.get()) return@execute
                val w = writer ?: return@execute
                try {
                    val encrypted = w.encrypt(plaintext)
                    EtProtocol.writeDataPacket(out, true, header, encrypted)
                } catch (e: Exception) {
                    handleWriteFailure("Send error", e)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    private val disconnectNotified = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun notifyDisconnect(clean: Boolean) {
        if (disconnectNotified.compareAndSet(false, true)) {
            onDisconnect?.invoke(clean)
        }
    }

    private fun handleWriteFailure(label: String, e: Exception) {
        if (closed.get()) return
        logger.e(TAG, label, e)
        notifyDisconnect(false)
        Thread({ close() }, "et-close").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val sock = socket
        socket = null
        outputStream = null
        try { sock?.close() } catch (_: Exception) {}
        readJob?.cancel()
        writeExecutor.shutdownNow()
        try { writeExecutor.awaitTermination(500, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
        writer?.clear()
        synchronized(readerLock) {
            reader?.clear()
            reader = null
        }
        writer = null
    }
}
