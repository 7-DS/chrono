package com.chrono.ssh.core.vnc.protocol

import android.util.Log
import com.chrono.ssh.core.vnc.VncSession
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

private const val TAG = "VncHandshaker"

// --- RFB security types ---
private const val SEC_NONE = 1
private const val SEC_VNC_AUTH = 2
private const val SEC_VENCRYPT = 19

// --- VeNCrypt sub-types ---
private const val VENCRYPT_PLAIN = 256
private const val VENCRYPT_TLS_NONE = 257
private const val VENCRYPT_TLS_VNC = 258
private const val VENCRYPT_TLS_PLAIN = 259
private const val VENCRYPT_X509_NONE = 260
private const val VENCRYPT_X509_VNC = 261
private const val VENCRYPT_X509_PLAIN = 262

/**
 * Performs the VNC handshake: protocol version, security type, authentication.
 */
object Handshaker {

    fun handshake(session: VncSession, socket: Socket, host: String) {
        negotiateProtocolVersion(session)
        negotiateSecurityType(session, socket, host)
    }

    private fun negotiateProtocolVersion(session: VncSession) {
        val serverVersion = ProtocolVersion.decode(session.inputStream)
        if (serverVersion.major < 3 || (serverVersion.major == 3 && serverVersion.minor < 3)) {
            throw HandshakingFailedException("Server version too old: $serverVersion")
        }
        val clientVersion = when {
            serverVersion.major > 3 -> ProtocolVersion(3, 8)
            serverVersion.minor >= 8 -> ProtocolVersion(3, 8)
            serverVersion.minor == 7 -> ProtocolVersion(3, 7)
            else -> ProtocolVersion(3, 3)
        }
        clientVersion.encode(session.outputStream)
        session.protocolVersion = clientVersion
    }

    private fun negotiateSecurityType(session: VncSession, socket: Socket, host: String) {
        val version = session.protocolVersion
            ?: throw HandshakingFailedException("Protocol version not negotiated")
        val d = DataInputStream(session.inputStream)

        if (version.atLeast(3, 7)) {
            val count = d.readUnsignedByte()
            if (count == 0) {
                throw HandshakingFailedException(readLengthPrefixedError(d))
            }
            val types = (0 until count).map { d.readUnsignedByte() }
            Log.d(TAG, "Server security types: $types")

            // Prefer VeNCrypt only when the user supplied a username (otherwise
            // plain VncAuth password-only is what most users expect).
            val hasUsername = session.config.usernameSupplier?.invoke()?.isNotEmpty() == true
            var mustReadSecurityResult = version.atLeast(3, 8)
            when {
                SEC_VENCRYPT in types && hasUsername -> {
                    session.outputStream.write(SEC_VENCRYPT)
                    session.outputStream.flush()
                    if (negotiateVeNCrypt(session, socket, host)) {
                        mustReadSecurityResult = true
                    }
                }
                SEC_VNC_AUTH in types -> {
                    session.outputStream.write(SEC_VNC_AUTH)
                    session.outputStream.flush()
                    authenticateVnc(session)
                    mustReadSecurityResult = true
                }
                SEC_VENCRYPT in types -> {
                    session.outputStream.write(SEC_VENCRYPT)
                    session.outputStream.flush()
                    if (negotiateVeNCrypt(session, socket, host)) {
                        mustReadSecurityResult = true
                    }
                }
                SEC_NONE in types -> {
                    session.outputStream.write(SEC_NONE)
                    session.outputStream.flush()
                }
                else -> throw HandshakingFailedException("No supported security types: $types")
            }

            if (mustReadSecurityResult) {
                readSecurityResult(session)
            }
        } else {
            val type = d.readInt()
            when (type) {
                0 -> throw HandshakingFailedException(readLengthPrefixedError(d))
                SEC_NONE -> { /* no auth */ }
                SEC_VNC_AUTH -> authenticateVnc(session)
                else -> throw HandshakingFailedException("Unsupported security type: $type")
            }
        }
    }

    private fun readLengthPrefixedError(d: DataInputStream): String {
        val errLen = d.readInt()
        if (errLen < 0 || errLen > MAX_VNC_ERROR_BYTES) {
            return "Server returned invalid error length: $errLen"
        }
        val errBytes = ByteArray(errLen)
        d.readFully(errBytes)
        return String(errBytes, Charsets.US_ASCII)
    }

    // --- VeNCrypt (type 19) ---

    private fun negotiateVeNCrypt(session: VncSession, socket: Socket, host: String): Boolean {
        val d = DataInputStream(session.inputStream)
        val o = DataOutputStream(session.outputStream)

        val serverMajor = d.readUnsignedByte()
        val serverMinor = d.readUnsignedByte()
        Log.d(TAG, "Server VeNCrypt version: $serverMajor.$serverMinor")

        val clientMajor = 0
        val clientMinor = if (serverMajor == 0 && serverMinor < 2) serverMinor else 2
        o.writeByte(clientMajor)
        o.writeByte(clientMinor)
        o.flush()

        if (clientMajor == 0 && clientMinor < 2) {
            throw HandshakingFailedException("VeNCrypt version too old: $clientMajor.$clientMinor")
        }

        // Server ACK: 0 = accepted, non-zero = refused
        val ack = d.readUnsignedByte()
        if (ack != 0) throw HandshakingFailedException("VeNCrypt version negotiation refused")

        val subCount = d.readUnsignedByte()
        if (subCount == 0) throw HandshakingFailedException("VeNCrypt server offered no sub-types")
        val subTypes = (0 until subCount).map { d.readInt() }
        Log.d(TAG, "VeNCrypt sub-types: $subTypes")

        val chosen = when {
            VENCRYPT_X509_PLAIN in subTypes -> VENCRYPT_X509_PLAIN
            VENCRYPT_TLS_PLAIN in subTypes -> VENCRYPT_TLS_PLAIN
            VENCRYPT_X509_VNC in subTypes -> VENCRYPT_X509_VNC
            VENCRYPT_TLS_VNC in subTypes -> VENCRYPT_TLS_VNC
            VENCRYPT_X509_NONE in subTypes -> VENCRYPT_X509_NONE
            VENCRYPT_TLS_NONE in subTypes -> VENCRYPT_TLS_NONE
            VENCRYPT_PLAIN in subTypes -> VENCRYPT_PLAIN
            else -> throw HandshakingFailedException(
                "No supported VeNCrypt sub-type (offered: $subTypes)",
            )
        }
        Log.d(TAG, "Chose VeNCrypt sub-type $chosen")
        o.writeInt(chosen)
        o.flush()

        val isX509 = chosen in listOf(VENCRYPT_X509_NONE, VENCRYPT_X509_VNC, VENCRYPT_X509_PLAIN)
        val needsTls = isX509 || chosen in listOf(VENCRYPT_TLS_NONE, VENCRYPT_TLS_VNC, VENCRYPT_TLS_PLAIN)
        if (needsTls) {
            // Per VeNCrypt 0.2 spec: 1 = accepted, 0 = refused before TLS handshake begins.
            val tlsAck = d.readUnsignedByte()
            if (tlsAck != 1) throw HandshakingFailedException("VeNCrypt sub-type refused: ack=$tlsAck")
            upgradeToTls(session, socket, host, allowAnonCiphers = !isX509)
        }

        return when (chosen) {
            VENCRYPT_TLS_NONE, VENCRYPT_X509_NONE -> false
            VENCRYPT_PLAIN, VENCRYPT_TLS_PLAIN, VENCRYPT_X509_PLAIN -> {
                authenticatePlain(session)
                true
            }
            VENCRYPT_TLS_VNC, VENCRYPT_X509_VNC -> {
                authenticateVnc(session)
                true
            }
            else -> false
        }
    }

    private fun upgradeToTls(
        session: VncSession,
        socket: Socket,
        host: String,
        allowAnonCiphers: Boolean,
    ) {
        Log.d(TAG, "Upgrading socket to TLS (allowAnonCiphers=$allowAnonCiphers)")
        val ctx = SSLContext.getInstance("TLS")
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        ctx.init(null, trustAll, java.security.SecureRandom())

        val factory: SSLSocketFactory = ctx.socketFactory
        val sslSocket = factory.createSocket(socket, host, socket.port, true) as SSLSocket
        sslSocket.useClientMode = true

        if (allowAnonCiphers) {
            try {
                val anonSuites = sslSocket.supportedCipherSuites.filter {
                    it.contains("anon", ignoreCase = true)
                }
                val regularSuites = sslSocket.enabledCipherSuites.toList()
                val combined = (anonSuites + regularSuites).distinct().toTypedArray()
                if (combined.isNotEmpty()) {
                    sslSocket.enabledCipherSuites = combined
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to enable anon cipher suites: ${e.message}")
            }
        }

        sslSocket.startHandshake()
        Log.d(TAG, "TLS handshake complete: ${sslSocket.session.protocol} ${sslSocket.session.cipherSuite}")

        // Update socket reference so kill() closes the SSLSocket directly.
        session.socket = sslSocket
        session.inputStream = BufferedInputStream(sslSocket.inputStream)
        session.outputStream = sslSocket.outputStream
    }

    private fun authenticatePlain(session: VncSession) {
        val username = session.config.usernameSupplier?.invoke().orEmpty()
        val password = session.config.passwordSupplier?.invoke().orEmpty()
        val uBytes = username.toByteArray(Charsets.UTF_8)
        val pBytes = password.toByteArray(Charsets.UTF_8)

        val o = DataOutputStream(session.outputStream)
        o.writeInt(uBytes.size)
        o.writeInt(pBytes.size)
        o.write(uBytes)
        o.write(pBytes)
        o.flush()
        pBytes.fill(0)
    }

    // --- Classic VncAuth (type 2) ---

    private fun authenticateVnc(session: VncSession) {
        val d = DataInputStream(session.inputStream)
        val challenge = ByteArray(16)
        d.readFully(challenge)

        val password = session.config.passwordSupplier?.invoke()
            ?: throw AuthenticationFailedException("Password required")

        val keyBytes = ByteArray(8)
        val pwBytes = password.toByteArray(Charsets.US_ASCII)
        System.arraycopy(pwBytes, 0, keyBytes, 0, minOf(pwBytes.size, 8))
        pwBytes.fill(0)

        for (i in keyBytes.indices) {
            keyBytes[i] = reverseBits(keyBytes[i])
        }

        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "DES"))
        keyBytes.fill(0)
        val response = cipher.doFinal(challenge)

        session.outputStream.write(response)
        session.outputStream.flush()

        val version = session.protocolVersion
            ?: throw HandshakingFailedException("Protocol version not negotiated")
        if (!version.atLeast(3, 8)) {
            readSecurityResult(session)
        }
    }

    private fun readSecurityResult(session: VncSession) {
        val d = DataInputStream(session.inputStream)
        val result = d.readInt()
        if (result != 0) {
            val version = session.protocolVersion
            val errMsg = if (version != null && version.atLeast(3, 8)) {
                readLengthPrefixedError(d)
            } else {
                "Authentication failed"
            }
            throw AuthenticationFailedException(errMsg)
        }
    }

    private fun reverseBits(b: Byte): Byte {
        var v = b.toInt() and 0xFF
        var result = 0
        for (i in 0 until 8) {
            result = (result shl 1) or (v and 1)
            v = v shr 1
        }
        return result.toByte()
    }
}
