package com.chrono.ssh.core.vnc

import android.graphics.Bitmap

/**
 * Configuration for a VNC client connection.
 */
class VncConfig {
    var passwordSupplier: (() -> String)? = null
    var usernameSupplier: (() -> String)? = null
    var onScreenUpdate: ((Bitmap) -> Unit)? = null
    var onError: ((Exception) -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null
    var onBell: (() -> Unit)? = null
    var onRemoteClipboard: ((String) -> Unit)? = null
    /**
     * Called when the server sends a new cursor shape via the Cursor
     * pseudo-encoding. Args: ARGB_8888 bitmap, hotspot x, hotspot y.
     * An empty cursor (0×0) is signalled as a null bitmap and hotspot 0,0.
     */
    var onCursorUpdate: ((Bitmap?, Int, Int) -> Unit)? = null

    /**
     * Fired once per session when measured throughput is sustained below
     * the recommend-downshift threshold (currently <1 Mbps over a 10 s
     * window) AND the current colour depth is higher than the suggestion.
     * Argument is the suggested [ColorDepth] (always
     * [ColorDepth.BPP_8_INDEXED] in v1). The UI shows a non-blocking
     * banner; a clean reconnect at the new depth happens only on user
     * confirmation.
     */
    var onBandwidthSuggestion: ((ColorDepth) -> Unit)? = null
    /**
     * Optional verifier invoked during VeNCrypt TLS upgrades when a server presents
     * a self-signed or hostname-mismatched certificate. Return true to accept
     * (after TOFU match or user approval) or false to reject the handshake.
     */
    var tlsCertVerifier: ((host: String, port: Int, algorithm: String, sha256Fingerprint: String) -> Boolean)? = null
    var shared: Boolean = true
    var targetFps: Int = 30
    var colorDepth: ColorDepth = ColorDepth.BPP_24_TRUE
}

object VncRuntimeConfigPolicy {
    fun normalizeFps(targetFps: Int): Int = targetFps.coerceIn(5, 60)

    fun validatePort(port: Int) {
        require(port in 1..65535) { "VNC port must be between 1 and 65535." }
    }
}

enum class ColorDepth(
    val bitsPerPixel: Int,
    val depth: Int,
    val trueColor: Boolean,
    val redMax: Int,
    val greenMax: Int,
    val blueMax: Int,
    val redShift: Int,
    val greenShift: Int,
    val blueShift: Int,
) {
    BPP_8_INDEXED(8, 8, false, 0, 0, 0, 0, 0, 0),
    // Standard 8-bit true-color (BGR233): 3 bits red, 3 bits green, 2 bits blue
    BPP_8_TRUE(8, 8, true, 7, 7, 3, 0, 3, 6),
    BPP_16_TRUE(16, 16, true, 31, 63, 31, 11, 5, 0),
    BPP_24_TRUE(32, 24, true, 255, 255, 255, 16, 8, 0),
}
