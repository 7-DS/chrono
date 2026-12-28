package com.chrono.ssh.core.vnc

import com.chrono.ssh.core.vnc.protocol.ClientCutText
import com.chrono.ssh.core.vnc.protocol.Encodable
import com.chrono.ssh.core.vnc.protocol.FramebufferUpdateRequest
import com.chrono.ssh.core.vnc.protocol.KeyEvent
import com.chrono.ssh.core.vnc.protocol.PixelFormat
import com.chrono.ssh.core.vnc.protocol.PointerEvent
import com.chrono.ssh.core.vnc.protocol.ProtocolVersion
import com.chrono.ssh.core.vnc.protocol.ServerInit
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Holds the state of an active VNC session.
 */
class VncSession(
    val config: VncConfig,
    inputStream: InputStream,
    outputStream: OutputStream,
    socket: Socket? = null,
) {
    /** Streams and socket are volatile because the handshaker can swap in TLS-wrapped versions for VeNCrypt. */
    @Volatile
    var inputStream: InputStream = inputStream
        internal set

    @Volatile
    var outputStream: OutputStream = outputStream
        internal set

    @Volatile
    var socket: Socket? = socket
        internal set

    @Volatile
    var protocolVersion: ProtocolVersion? = null

    @Volatile
    var serverInit: ServerInit? = null

    @Volatile
    var pixelFormat: PixelFormat? = null

    /**
     * Set by [VncClient] post-handshake to the [com.chrono.ssh.core.vnc.io.CountingInputStream]
     * that wraps [inputStream]. Used by the bandwidth-suggestion feature
     * (#107) to estimate session throughput.
     */
    @Volatile
    var bandwidthCounter: com.chrono.ssh.core.vnc.io.CountingInputStream? = null
        internal set

    @Volatile var framebufferWidth: Int = 0
    @Volatile var framebufferHeight: Int = 0

    /** Set by Framebuffer.processUpdate — true when the last update contained rectangles with pixel data. */
    @Volatile var lastUpdateHadRectangles: Boolean = false

    /** Set after DESKTOP_SIZE resize so the client loop requests a fresh full frame. */
    @Volatile var needsFullRefresh: Boolean = false

    /** Optional hook invoked when a socket write fails, so the client can tear down cleanly. */
    @Volatile var onWriteError: ((IOException) -> Unit)? = null

    @Volatile private var closed = false

    private val outputLock = ReentrantLock(true)
    private val fbLock = ReentrantLock()
    private val fbCondition = fbLock.newCondition()
    @Volatile private var fbUpdated = false

    private val inputLock = ReentrantLock()
    private val inputCondition = inputLock.newCondition()
    @Volatile private var inputPending = false

    // Mouse state guarded by pointerLock
    private val pointerLock = Any()
    private val buttons = BooleanArray(8)
    private var mouseX = 0
    private var mouseY = 0

    fun waitForFramebufferUpdate() {
        fbLock.lock()
        try {
            while (!fbUpdated && !closed) fbCondition.await()
            fbUpdated = false
        } finally {
            fbLock.unlock()
        }
    }

    /**
     * Wait for a framebuffer update with a timeout.
     * Returns true if an update was received, false if timed out or closed.
     */
    fun waitForFramebufferUpdate(timeoutMs: Long): Boolean {
        fbLock.lock()
        try {
            var remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
            while (!fbUpdated && !closed && remainingNanos > 0L) {
                remainingNanos = fbCondition.awaitNanos(remainingNanos)
            }
            val got = fbUpdated
            fbUpdated = false
            return got
        } finally {
            fbLock.unlock()
        }
    }

    fun framebufferUpdated() {
        fbLock.lock()
        try {
            fbUpdated = true
            fbCondition.signalAll()
        } finally {
            fbLock.unlock()
        }
    }

    /**
     * Wait for input to be sent by the UI, up to [timeoutMs].
     * Returns true if input was signalled, false on timeout or closed. The client loop uses
     * this as a reactive pacing primitive: normally waits out the frame interval,
     * but wakes immediately after the user clicks / types so the next
     * FramebufferUpdateRequest goes out without delay.
     */
    fun waitForInput(timeoutMs: Long): Boolean {
        inputLock.lock()
        try {
            var remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
            while (!inputPending && !closed && remainingNanos > 0L) {
                remainingNanos = inputCondition.awaitNanos(remainingNanos)
            }
            val signalled = inputPending
            inputPending = false
            return signalled
        } finally {
            inputLock.unlock()
        }
    }

    private fun signalInputSent() {
        inputLock.lock()
        try {
            inputPending = true
            inputCondition.signalAll()
        } finally {
            inputLock.unlock()
        }
    }

    fun requestFramebufferUpdate(incremental: Boolean) {
        val w = framebufferWidth
        val h = framebufferHeight
        if (closed || w <= 0 || h <= 0) return
        val msg = FramebufferUpdateRequest(incremental, 0, 0, w, h)
        sendMessage(msg)
    }

    fun sendPointerEvent(x: Int, y: Int) {
        if (closed) return
        val msg = synchronized(pointerLock) {
            mouseX = clampCoordinate(x, framebufferWidth)
            mouseY = clampCoordinate(y, framebufferHeight)
            PointerEvent(mouseX, mouseY, buildButtonMask())
        }
        sendMessage(msg)
        signalInputSent()
    }

    fun updateMouseButton(button: Int, pressed: Boolean) {
        if (closed || button !in 1..buttons.size) return
        val msg = synchronized(pointerLock) {
            buttons[button - 1] = pressed
            PointerEvent(mouseX, mouseY, buildButtonMask())
        }
        sendMessage(msg)
        signalInputSent()
    }

    /** Current pointer position (in framebuffer coords). */
    fun pointerPosition(): Pair<Int, Int> = synchronized(pointerLock) { mouseX to mouseY }

    private fun buildButtonMask(): Int {
        var mask = 0
        for (i in buttons.indices) {
            if (buttons[i]) mask = mask or (1 shl i)
        }
        return mask
    }

    private fun clampCoordinate(value: Int, bound: Int): Int {
        return if (bound > 0) value.coerceIn(0, minOf(bound - 1, 0xFFFF)) else value.coerceIn(0, 0xFFFF)
    }

    fun sendKeyEvent(keySym: Int, pressed: Boolean) {
        if (closed) return
        sendMessage(KeyEvent(keySym, pressed))
        signalInputSent()
    }

    fun sendClientCutText(text: String) {
        if (closed) return
        sendMessage(ClientCutText(text))
        signalInputSent()
    }

    fun sendMessage(msg: Encodable) {
        if (closed) return
        var writeError: IOException? = null
        outputLock.lock()
        try {
            if (closed) return
            val out = outputStream
            msg.encode(out)
            out.flush()
        } catch (e: IOException) {
            if (!closed) {
                writeError = e
            }
        } finally {
            outputLock.unlock()
        }
        if (writeError != null && !closed) {
            onWriteError?.invoke(writeError)
        }
    }

    fun kill() {
        closed = true
        // Close socket first so blocked reads/writes unblock immediately.
        try { socket?.close() } catch (_: Exception) {}
        try { inputStream.close() } catch (_: Exception) {}
        try { outputStream.close() } catch (_: Exception) {}
        fbLock.lock()
        try {
            fbCondition.signalAll()
        } finally {
            fbLock.unlock()
        }
        inputLock.lock()
        try {
            inputCondition.signalAll()
        } finally {
            inputLock.unlock()
        }
    }
}
