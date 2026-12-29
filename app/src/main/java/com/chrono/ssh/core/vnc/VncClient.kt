package com.chrono.ssh.core.vnc

import android.util.Log
import com.chrono.ssh.core.vnc.io.CountingInputStream
import com.chrono.ssh.core.vnc.io.ThroughputTracker
import com.chrono.ssh.core.vnc.protocol.Handshaker
import com.chrono.ssh.core.vnc.protocol.Initializer
import com.chrono.ssh.core.vnc.rendering.Framebuffer
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.PushbackInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "VncClient"
private const val CONNECT_TIMEOUT_MS = 15_000
private const val HANDSHAKE_SO_TIMEOUT_MS = 15_000
private const val UPDATE_WAIT_TIMEOUT_MS = 2_000L
private const val IDLE_BACKOFF_MS = 50L

/**
 * VNC client that connects to a VNC server and delivers framebuffer updates
 * as Android Bitmaps. Ported from vernacular-vnc (MIT) with AWT replaced
 * by android.graphics.
 */
class VncClient(private val config: VncConfig) : Closeable {

    @Volatile
    private var session: VncSession? = null

    @Volatile
    private var framebuffer: Framebuffer? = null

    @Volatile
    private var serverEventLoop: Thread? = null

    @Volatile
    private var clientEventLoop: Thread? = null

    private val stopping = AtomicBoolean(false)
    private val errorReported = AtomicBoolean(false)
    private val targetFps = VncRuntimeConfigPolicy.normalizeFps(config.targetFps)

    @Volatile
    var running = false
        private set

    @Volatile
    var paused = false

    fun start(host: String, port: Int) {
        VncRuntimeConfigPolicy.validatePort(port)
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) {}
            throw e
        }
        start(socket, host)
    }

    /** Start with an existing socket. [host] is used for TLS SNI / certificate checks. */
    fun start(socket: Socket, host: String = socket.inetAddress?.hostAddress ?: "localhost") {
        synchronized(this) {
            if (running) throw IllegalStateException("VNC client is already running")
            stopping.set(false)
            running = true
        }

        var sess: VncSession? = null
        try {
            runCatching {
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.soTimeout = HANDSHAKE_SO_TIMEOUT_MS
            }
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            sess = VncSession(config, input, output, socket)
            session = sess
            sess.onWriteError = { error ->
                if (running) handleError(error)
            }

            Log.d(TAG, "Handshaking...")
            Handshaker.handshake(sess, socket, host)
            Log.d(TAG, "Initialising...")
            Initializer.initialise(sess)
            // Clear handshake read timeout so idle desktops do not disconnect prematurely.
            runCatching { (sess.socket ?: socket).soTimeout = 0 }
            Log.d(TAG, "Connected: ${sess.serverInit?.name} ${sess.serverInit?.framebufferWidth}x${sess.serverInit?.framebufferHeight}")

            if (stopping.get() || !running) {
                throw IOException("VNC client stopped during handshake")
            }

            // Wrap the (now-final) input stream with a byte counter for the
            // bandwidth-suggestion feature (#107).
            val counter = CountingInputStream(sess.inputStream)
            sess.inputStream = counter
            sess.bandwidthCounter = counter

            val fb = Framebuffer(sess)
            val started = synchronized(this) {
                if (stopping.get() || !running) {
                    false
                } else {
                    framebuffer = fb
                    startServerEventLoop(sess, fb)
                    startClientEventLoop(sess)
                    true
                }
            }
            if (!started) {
                fb.close()
                throw IOException("VNC client stopped during setup")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Connection failed during setup", e)
            running = false
            try { (sess?.socket ?: socket).close() } catch (_: Exception) {}
            sess?.kill()
            session = null
            framebuffer?.close()
            framebuffer = null
            throw e
        }
    }

    /** Move the remote mouse pointer. */
    fun moveMouse(x: Int, y: Int) {
        session?.sendPointerEvent(x, y)
    }

    /** Press or release a mouse button (1=left, 2=middle, 3=right, 4/5=scroll). */
    fun updateMouseButton(button: Int, pressed: Boolean) {
        session?.updateMouseButton(button, pressed)
    }

    /** Click (press + release) a mouse button. */
    fun click(button: Int) {
        updateMouseButton(button, true)
        updateMouseButton(button, false)
    }

    /** Press or release a key by X11 KeySym. */
    fun updateKey(keySym: Int, pressed: Boolean) {
        session?.sendKeyEvent(keySym, pressed)
    }

    /** Type (press + release) a key by X11 KeySym. */
    fun type(keySym: Int) {
        updateKey(keySym, true)
        updateKey(keySym, false)
    }

    /**
     * Type a string of printable characters using explicit shift-pair encoding.
     * Call from a background thread (sleeps between keystrokes for server pacing).
     */
    fun typeText(text: String) {
        var i = 0
        while (i < text.length) {
            if (!running) return
            val sess = session ?: return
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            val (keySym, needsShift) = codePointToKeyEvent(cp)
            if (needsShift) {
                sess.sendKeyEvent(SHIFT_L, true)
                try {
                    if (sleep(10)) return
                    sess.sendKeyEvent(keySym, true)
                    if (sleep(5)) return
                    sess.sendKeyEvent(keySym, false)
                    sleep(5)
                } finally {
                    sess.sendKeyEvent(SHIFT_L, false)
                }
            } else {
                sess.sendKeyEvent(keySym, true)
                if (sleep(5)) return
                sess.sendKeyEvent(keySym, false)
            }
            if (sleep(15)) return
        }
    }

    /** Returns true if interrupted (caller should bail). */
    private fun sleep(ms: Long): Boolean {
        return try { Thread.sleep(ms); false } catch (_: InterruptedException) { true }
    }

    /** Copy text to the remote clipboard. */
    fun copyText(text: String) {
        session?.sendClientCutText(text)
    }

    private fun codePointToKeyEvent(cp: Int): Pair<Int, Boolean> = when {
        cp == '\n'.code || cp == '\r'.code -> RETURN to false
        cp == '\t'.code -> TAB to false
        cp == '\b'.code -> BACKSPACE to false
        cp == ' '.code -> 0x20 to false
        cp in 'a'.code..'z'.code -> cp to false
        cp in 'A'.code..'Z'.code -> cp to true
        cp in '0'.code..'9'.code -> cp to false
        cp in intArrayOf('-'.code, '='.code, '['.code, ']'.code, '\\'.code, ';'.code, '\''.code, ','.code, '.'.code, '/'.code, '`'.code) -> cp to false
        cp in intArrayOf('!'.code, '@'.code, '#'.code, '$'.code, '%'.code, '^'.code, '&'.code, '*'.code, '('.code, ')'.code,
            '_'.code, '+'.code, '{'.code, '}'.code, '|'.code, ':'.code, '"'.code, '<'.code, '>'.code, '?'.code, '~'.code) -> cp to true
        cp > 0xFF -> (0x01000000 or cp) to false
        else -> cp to false
    }

    private companion object {
        const val RETURN = 0xff0d
        const val TAB = 0xff09
        const val BACKSPACE = 0xff08
        const val SHIFT_L = 0xffe1
    }

    override fun close() {
        stop()
    }

    fun stop() {
        val currentSession: VncSession?
        val currentFb: Framebuffer?
        val serverThread: Thread?
        val clientThread: Thread?
        synchronized(this) {
            if (!stopping.compareAndSet(false, true)) return
            running = false
            currentSession = session
            session = null
            currentFb = framebuffer
            framebuffer = null
            serverThread = serverEventLoop
            serverEventLoop = null
            clientThread = clientEventLoop
            clientEventLoop = null
        }

        // Close the socket FIRST so serverEventLoop unblocks immediately instead of waiting for join timeout.
        currentSession?.kill()
        clientThread?.interrupt()
        serverThread?.interrupt()

        val self = Thread.currentThread()
        if (serverThread != null && serverThread !== self) {
            try { serverThread.join(1000) } catch (_: InterruptedException) {}
        }
        if (clientThread != null && clientThread !== self) {
            try { clientThread.join(1000) } catch (_: InterruptedException) {}
        }
        currentFb?.close()
    }

    private fun startServerEventLoop(sess: VncSession, framebuffer: Framebuffer) {
        serverEventLoop = Thread({
            // Keep a single PushbackInputStream for the entire loop so Framebuffer reads the same stream.
            val input = PushbackInputStream(sess.inputStream, 1)
            try {
                while (running) {
                    val messageType = input.read()
                    if (messageType == -1) {
                        if (running) {
                            handleError(EOFException("VNC server closed the connection"))
                        }
                        break
                    }
                    input.unread(messageType)

                    when (messageType) {
                        0x00 -> {
                            val update = com.chrono.ssh.core.vnc.protocol.FramebufferUpdate.decode(input)
                            framebuffer.processUpdate(update, input)
                        }
                        0x01 -> {
                            val colorMap = com.chrono.ssh.core.vnc.protocol.SetColorMapEntries.decode(input)
                            framebuffer.updateColorMap(colorMap)
                        }
                        0x02 -> {
                            input.read() // consume the type byte
                            config.onBell?.invoke()
                        }
                        0x03 -> {
                            val cutText = com.chrono.ssh.core.vnc.protocol.ServerCutText.decode(input)
                            if (cutText.isNotEmpty()) {
                                config.onRemoteClipboard?.invoke(cutText)
                            }
                        }
                        else -> {
                            Log.w(TAG, "Unknown VNC message type: $messageType")
                            if (running) {
                                handleError(IllegalStateException("Unknown VNC message type: $messageType"))
                            }
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                if (running) handleError(e)
            } finally {
                val wasRunning = running
                running = false
                if (wasRunning) {
                    config.onDisconnected?.invoke()
                }
            }
        }, "vnc-server-events").also { it.isDaemon = true; it.start() }
    }

    private fun startClientEventLoop(sess: VncSession) {
        clientEventLoop = Thread({
            try {
                var receivedInitialPixels = false
                val tracker = ThroughputTracker(windowMs = 10_000L)
                val sessionStartMs = System.currentTimeMillis()
                var bandwidthSuggestionFired = false
                while (running) {
                    if (paused || sess.framebufferWidth <= 0 || sess.framebufferHeight <= 0) {
                        Thread.sleep(200)
                        continue
                    }
                    val interval = 1000L / targetFps
                    val now = System.currentTimeMillis()

                    // Request a full framebuffer only on initial connect or after a DESKTOP_SIZE resize.
                    val forceFullRefresh = sess.needsFullRefresh
                    if (forceFullRefresh) sess.needsFullRefresh = false
                    val incremental = receivedInitialPixels && !forceFullRefresh

                    sess.requestFramebufferUpdate(incremental = incremental)

                    val got = sess.waitForFramebufferUpdate(UPDATE_WAIT_TIMEOUT_MS)
                    if (got && sess.lastUpdateHadRectangles) {
                        receivedInitialPixels = true
                    }

                    // Bandwidth check.
                    sess.bandwidthCounter?.let { counter ->
                        tracker.sample(now, counter.bytesRead)
                        if (!bandwidthSuggestionFired &&
                            (now - sessionStartMs) > 10_000L &&
                            tracker.windowSpanMs() >= 10_000L &&
                            config.colorDepth == ColorDepth.BPP_24_TRUE
                        ) {
                            val bps = tracker.throughputBytesPerSec() ?: 0.0
                            if (bps in 1.0..125_000.0) {
                                bandwidthSuggestionFired = true
                                config.onBandwidthSuggestion?.invoke(ColorDepth.BPP_8_INDEXED)
                            }
                        }
                    }

                    if (!running) break
                    if (got) {
                        sess.waitForInput(interval)
                    } else {
                        sess.waitForInput(IDLE_BACKOFF_MS)
                    }
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                if (running) handleError(e)
            } finally {
                running = false
            }
        }, "vnc-client-events").also { it.isDaemon = true; it.start() }
    }

    private fun handleError(e: Exception) {
        if (stopping.get()) return
        Log.e(TAG, "VNC error", e)
        if (errorReported.compareAndSet(false, true)) {
            config.onError?.invoke(e)
        }
        stop()
    }
}
