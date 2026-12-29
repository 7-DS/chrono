package sh.haven.mosh.network

import sh.haven.mosh.crypto.MoshCrypto
import sh.haven.mosh.crypto.MoshCrypto.Companion.DIRECTION_TO_CLIENT
import sh.haven.mosh.crypto.MoshCrypto.Companion.DIRECTION_TO_SERVER
import sh.haven.mosh.crypto.MoshCrypto.Companion.getBE64
import sh.haven.mosh.crypto.MoshCrypto.Companion.putBE64
import sh.haven.mosh.proto.Transportinstruction.Instruction as TransportInstruction
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * UDP connection with mosh packet encryption, timestamps, zlib compression,
 * and fragment reassembly.
 *
 * Packet wire format: [8-byte nonce][AES-128-OCB(plaintext) + 16-byte tag]
 * Plaintext: [2-byte timestamp][2-byte timestamp_reply][fragment data]
 * Fragment: [8-byte fragment_id][2-byte (final<<15 | frag_num)][payload]
 *
 * After fragment reassembly, the payload is zlib-decompressed, then parsed
 * as a TransportBuffers::Instruction protobuf.
 */
class MoshConnection(
    serverIp: String,
    port: Int,
    private val crypto: MoshCrypto,
    private val socketProvider: UdpSocketProvider = UdpSocketProvider { AndroidUdpAdapter() },
) : Closeable {

    private val serverHost: String = serverIp
    private val serverPort = port
    // @Volatile so the receive loop sees a rebind performed on another thread
    // without needing its own synchronization, and the rebind itself is
    // serialized under socketLock so a concurrent send never observes a
    // half-closed / half-created socket.
    @Volatile
    private var socket: UdpSocketAdapter = socketProvider.create()
    private val socketLock = Any()

    private var sendNonceSeq = 0L
    private var fragmentIdCounter = 0

    private val deflateLock = Any()
    private val inflateLock = Any()
    @Volatile private var closed = false
    // Reuse zlib instances — send is single-threaded, receive is single-threaded, locked against close()
    private val deflater = Deflater()
    private val inflater = Inflater()
    // Reuse buffers for zlib work
    private val deflateBuf = ByteArray(1024)
    private val inflateBuf = ByteArray(4096)
    // Reuse receive buffer; the adapter fills it from offset 0 each call
    // and reports the actual datagram length via UdpReceivedPacket.length.
    private val recvBuf = ByteArray(RECV_BUF_SIZE)

    // Timestamp tracking for RTT estimation
    @Volatile var lastReceivedTimestamp: Int = 0
        private set

    // Fragment reassembly buffer (insertion-ordered for oldest eviction)
    private val fragmentBuffer = LinkedHashMap<Long, FragmentAssembly>()

    private class FragmentAssembly {
        var totalExpected: Int = -1
        var totalBytes: Int = 0
        val fragments = mutableMapOf<Int, ByteArray>()
    }

    /**
     * Send a TransportInstruction, compressing and fragmenting as needed.
     */
    fun sendInstruction(instruction: TransportInstruction) {
        if (closed) return
        val serialized = instruction.toByteArray()
        val payload = zlibCompress(serialized)
        val fragId = (fragmentIdCounter++).toLong() and 0xFFFFL

        if (payload.size <= MAX_FRAG_PAYLOAD) {
            sendFragment(fragId, 0, true, payload)
        } else {
            val numFragments = (payload.size + MAX_FRAG_PAYLOAD - 1) / MAX_FRAG_PAYLOAD
            for (i in 0 until numFragments) {
                val start = i * MAX_FRAG_PAYLOAD
                val end = minOf(start + MAX_FRAG_PAYLOAD, payload.size)
                sendFragment(fragId, i, i == numFragments - 1,
                    payload.copyOfRange(start, end))
            }
        }
    }

    private fun sendFragment(
        fragmentId: Long, fragmentNum: Int, isFinal: Boolean, data: ByteArray,
    ) {
        // Build fragment: 8-byte ID + 2-byte combined + payload
        val fragData = ByteArray(FRAG_HEADER_LEN + data.size)
        putBE64(fragData, 0, fragmentId)
        val combined = ((if (isFinal) 1 else 0) shl 15) or (fragmentNum and 0x7FFF)
        fragData[8] = (combined ushr 8).toByte()
        fragData[9] = combined.toByte()
        System.arraycopy(data, 0, fragData, FRAG_HEADER_LEN, data.size)

        // Prepend 4-byte timestamps to the plaintext
        val timestamp = (System.currentTimeMillis() % 65536).toInt()
        val plaintext = ByteArray(TIMESTAMP_LEN + fragData.size)
        plaintext[0] = (timestamp ushr 8).toByte()
        plaintext[1] = timestamp.toByte()
        plaintext[2] = (lastReceivedTimestamp ushr 8).toByte()
        plaintext[3] = lastReceivedTimestamp.toByte()
        System.arraycopy(fragData, 0, plaintext, TIMESTAMP_LEN, fragData.size)

        // Encrypt with client→server direction
        val nonceVal = DIRECTION_TO_SERVER or sendNonceSeq++
        val packet = crypto.encrypt(nonceVal, plaintext)
        // Serialize with rebindSocket/close so we never send through a closed socket.
        synchronized(socketLock) {
            if (closed) return
            socket.send(packet, serverHost, serverPort)
        }
    }

    /**
     * Receive and reassemble a complete TransportInstruction.
     * @return the instruction, or null on timeout
     */
    fun receiveInstruction(timeoutMs: Int): TransportInstruction? {
        while (!closed) {
            val activeSocket = synchronized(socketLock) {
                if (closed) return null
                socket
            }
            val received = try {
                activeSocket.receive(recvBuf, timeoutMs) ?: return null
            } catch (e: Exception) {
                val rebound = synchronized(socketLock) { !closed && socket !== activeSocket }
                if (rebound) continue
                throw e
            }

            val packet = recvBuf.copyOf(received.length)

            val (nonceVal, plaintext) = try {
                crypto.decrypt(packet)
            } catch (_: Exception) {
                continue // auth failure or malformed
            }

            // Validate direction: must be server→client (high bit set)
            if (nonceVal and DIRECTION_TO_CLIENT == 0L) continue

            // Need at least timestamp (4 bytes) + fragment header (10 bytes)
            if (plaintext.size < TIMESTAMP_LEN + FRAG_HEADER_LEN) continue

            // Extract timestamps
            val timestamp = ((plaintext[0].toInt() and 0xFF) shl 8) or
                (plaintext[1].toInt() and 0xFF)
            lastReceivedTimestamp = timestamp

            // Parse fragment (after timestamp bytes)
            val fragStart = TIMESTAMP_LEN
            val fragmentId = getBE64(plaintext, fragStart)
            val combined = ((plaintext[fragStart + 8].toInt() and 0xFF) shl 8) or
                (plaintext[fragStart + 9].toInt() and 0xFF)
            val isFinal = (combined and 0x8000) != 0
            val fragmentNum = combined and 0x7FFF
            val fragPayload = plaintext.copyOfRange(
                fragStart + FRAG_HEADER_LEN, plaintext.size
            )

            // Single-fragment message (common case)
            if (isFinal && fragmentNum == 0) {
                return try {
                    val decompressed = zlibDecompress(fragPayload)
                    TransportInstruction.parseFrom(decompressed)
                } catch (_: Exception) {
                    continue
                }
            }

            // Multi-fragment reassembly (evict oldest incomplete assemblies on insert)
            val assembly = fragmentBuffer.getOrPut(fragmentId) {
                while (fragmentBuffer.size >= MAX_PENDING_ASSEMBLIES) {
                    val oldestKey = fragmentBuffer.keys.firstOrNull() ?: break
                    fragmentBuffer.remove(oldestKey)
                }
                FragmentAssembly()
            }
            val prev = assembly.fragments.put(fragmentNum, fragPayload)
            assembly.totalBytes += fragPayload.size - (prev?.size ?: 0)
            if (assembly.fragments.size > MAX_FRAGMENTS_PER_ASSEMBLY || assembly.totalBytes > MAX_DECOMPRESSED_BYTES) {
                fragmentBuffer.remove(fragmentId)
                continue
            }
            if (isFinal) {
                assembly.totalExpected = fragmentNum + 1
            }

            if (assembly.totalExpected > 0 &&
                assembly.fragments.size == assembly.totalExpected
            ) {
                val full = ByteArrayOutputStream()
                var complete = true
                for (i in 0 until assembly.totalExpected) {
                    val part = assembly.fragments[i]
                    if (part == null) {
                        complete = false
                        break
                    }
                    full.write(part)
                }
                fragmentBuffer.remove(fragmentId)
                if (!complete) continue
                return try {
                    val decompressed = zlibDecompress(full.toByteArray())
                    TransportInstruction.parseFrom(decompressed)
                } catch (_: Exception) {
                    continue
                }
            }
        }
        return null
    }

    /**
     * Recreate the UDP socket to recover from network changes (IP roaming).
     */
    fun rebindSocket() {
        val oldSocket: UdpSocketAdapter?
        synchronized(socketLock) {
            if (closed) return
            val next = try {
                socketProvider.create()
            } catch (_: Exception) {
                return
            }
            oldSocket = socket
            socket = next
        }
        try { oldSocket?.close() } catch (_: Exception) {}
    }

    override fun close() {
        synchronized(socketLock) {
            if (closed) return
            closed = true
            try { socket.close() } catch (_: Exception) {}
        }
        synchronized(deflateLock) {
            try { deflater.end() } catch (_: Exception) {}
        }
        synchronized(inflateLock) {
            try { inflater.end() } catch (_: Exception) {}
        }
    }

    private fun zlibCompress(data: ByteArray): ByteArray = synchronized(deflateLock) {
        if (closed) throw IllegalStateException("MoshConnection is closed")
        deflater.reset()
        deflater.setInput(data)
        deflater.finish()
        val out = ByteArrayOutputStream(data.size)
        while (!deflater.finished()) {
            val n = deflater.deflate(deflateBuf)
            if (n > 0) out.write(deflateBuf, 0, n)
        }
        out.toByteArray()
    }

    private fun zlibDecompress(data: ByteArray): ByteArray = synchronized(inflateLock) {
        if (closed) throw IllegalStateException("MoshConnection is closed")
        inflater.reset()
        inflater.setInput(data)
        val out = ByteArrayOutputStream(minOf(data.size * 2, MAX_DECOMPRESSED_BYTES))
        var total = 0
        while (!inflater.finished()) {
            val n = inflater.inflate(inflateBuf)
            if (n == 0) {
                if (inflater.needsInput() || inflater.needsDictionary()) break
                continue
            }
            total += n
            if (total > MAX_DECOMPRESSED_BYTES) {
                throw IllegalStateException("Decompressed mosh payload exceeded limit ($MAX_DECOMPRESSED_BYTES bytes)")
            }
            out.write(inflateBuf, 0, n)
        }
        out.toByteArray()
    }

    companion object {
        const val FRAG_HEADER_LEN = 10
        const val TIMESTAMP_LEN = 4
        // MTU 1280 - IP(40) - UDP(8) - nonce(8) - tag(16) - timestamp(4) - frag_hdr(10) = 1194
        const val MAX_FRAG_PAYLOAD = 1194
        const val RECV_BUF_SIZE = 2048
        const val MAX_PENDING_ASSEMBLIES = 16
        const val MAX_FRAGMENTS_PER_ASSEMBLY = 4096
        const val MAX_DECOMPRESSED_BYTES = 4 * 1024 * 1024
    }
}
