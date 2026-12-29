package com.chrono.ssh.core.vnc.rendering

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import com.chrono.ssh.core.vnc.VncSession
import com.chrono.ssh.core.vnc.protocol.ColorMapEntry
import com.chrono.ssh.core.vnc.protocol.Encoding
import com.chrono.ssh.core.vnc.protocol.FramebufferUpdate
import com.chrono.ssh.core.vnc.protocol.PixelFormat
import com.chrono.ssh.core.vnc.protocol.Rectangle
import com.chrono.ssh.core.vnc.protocol.SetColorMapEntries
import com.chrono.ssh.core.vnc.protocol.VncException
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Inflater

private const val MAX_RRE_SUBRECTS = 200_000
private const val MAX_COMPRESSED_BYTES = 64 * 1024 * 1024
private const val MAX_CURSOR_DIMENSION = 1024
private const val MAX_FRAMEBUFFER_DIMENSION = 8192
private const val MAX_RAW_PIXELS = 32 * 1024 * 1024

/**
 * Manages the VNC framebuffer as an Android Bitmap.
 * Renderers decode VNC encoding formats and paint pixels onto the bitmap.
 */
class Framebuffer(private val session: VncSession) : Closeable {

    private val colorMap = ConcurrentHashMap<Long, ColorMapEntry>()
    private var frame: Bitmap = Bitmap.createBitmap(
        session.framebufferWidth.coerceIn(1, MAX_FRAMEBUFFER_DIMENSION),
        session.framebufferHeight.coerceIn(1, MAX_FRAMEBUFFER_DIMENSION),
        Bitmap.Config.ARGB_8888,
    )
    private val frameLock = Any()
    private val zlibLock = Any()
    private val zrleLock = Any()
    @Volatile
    private var closed = false
    private val canvas = Canvas(frame)
    private val paint = Paint()

    // RFB defines separate session-continuous zlib streams per encoding.
    private val zlibInflater = Inflater()
    private val zlibReader = InflaterReader(zlibInflater)
    private val zrleInflater = Inflater()
    private val zrleReader = InflaterReader(zrleInflater)

    // Reusable buffer for bulk pixel reads
    private var rawBuf = ByteArray(0)
    private var pixelBuf = IntArray(0)

    fun processUpdate(update: FramebufferUpdate, input: InputStream = session.inputStream) {
        if (closed) return
        try {
            var pixelsChanged = false
            for (i in 0 until update.numberOfRectangles) {
                if (closed) return
                val rect = Rectangle.decode(input)
                when (rect.encoding) {
                    Encoding.DESKTOP_SIZE -> {
                        if (resizeFramebuffer(rect)) {
                            pixelsChanged = true
                        }
                    }
                    Encoding.RAW -> {
                        renderRaw(input, rect.x, rect.y, rect.width, rect.height)
                        pixelsChanged = true
                    }
                    Encoding.COPYRECT -> {
                        renderCopyRect(input, rect)
                        pixelsChanged = true
                    }
                    Encoding.RRE -> {
                        renderRre(input, rect)
                        pixelsChanged = true
                    }
                    Encoding.HEXTILE -> {
                        renderHextile(input, rect)
                        pixelsChanged = true
                    }
                    Encoding.ZLIB -> {
                        renderZlib(input, rect)
                        pixelsChanged = true
                    }
                    Encoding.ZRLE -> {
                        renderZrle(input, rect)
                        pixelsChanged = true
                    }
                    Encoding.CURSOR -> renderCursor(input, rect)
                    null -> throw VncException("Unsupported encoding in rectangle")
                }
            }
            session.lastUpdateHadRectangles = pixelsChanged
            if (pixelsChanged) {
                notifyUpdate()
            }
            session.framebufferUpdated()
        } catch (e: IOException) {
            throw VncException("Framebuffer update failed", e)
        }
    }

    fun updateColorMap(entries: SetColorMapEntries) {
        for (i in entries.colors.indices) {
            colorMap[(i + entries.firstColor).toLong()] = entries.colors[i]
        }
    }

    private fun notifyUpdate() {
        val listener = session.config.onScreenUpdate ?: return
        // Copy the bitmap for thread-safe delivery to the UI
        val copy = synchronized(frameLock) {
            if (closed || frame.isRecycled) null else frame.copy(Bitmap.Config.ARGB_8888, false)
        }
        if (copy != null) {
            listener(copy)
        }
    }

    private fun resizeFramebuffer(rect: Rectangle): Boolean {
        val w = rect.width
        val h = rect.height
        if (w <= 0 || h <= 0) return false
        if (w > MAX_FRAMEBUFFER_DIMENSION || h > MAX_FRAMEBUFFER_DIMENSION) {
            throw VncException("Framebuffer dimensions exceed limit: ${w}x$h")
        }
        session.framebufferWidth = w
        session.framebufferHeight = h
        session.needsFullRefresh = true
        synchronized(frameLock) {
            if (closed) return false
            val old = frame
            val next = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val newCanvas = Canvas(next)
            if (!old.isRecycled) {
                newCanvas.drawBitmap(old, 0f, 0f, null)
            }
            frame = next
            canvas.setBitmap(frame)
            if (!old.isRecycled) {
                old.recycle()
            }
        }
        return true
    }

    private fun requirePixelFormat(): PixelFormat {
        return session.pixelFormat ?: throw VncException("Pixel format not initialized")
    }

    private fun rectWithinFrame(x: Int, y: Int, w: Int, h: Int): Boolean {
        if (w <= 0 || h <= 0 || closed || frame.isRecycled) return false
        return x >= 0 && y >= 0 && x <= frame.width - w && y <= frame.height - h
    }

    private fun checkedPixelCount(w: Int, h: Int): Int {
        if (w <= 0 || h <= 0) return 0
        val count = w.toLong() * h.toLong()
        if (count > MAX_RAW_PIXELS) {
            throw VncException("Framebuffer rectangle too large: ${w}x$h")
        }
        return count.toInt()
    }

    private fun skipFully(input: InputStream, totalBytes: Long) {
        var remaining = totalBytes
        val scratch = ByteArray(8192)
        while (remaining > 0L) {
            val toRead = minOf(remaining, scratch.size.toLong()).toInt()
            val n = input.read(scratch, 0, toRead)
            if (n < 0) throw IOException("Unexpected end of stream")
            remaining -= n
        }
    }

    // ---- Raw encoding ----

    private fun renderRaw(input: InputStream, x: Int, y: Int, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val pf = requirePixelFormat()
        val numPixels = checkedPixelCount(w, h)
        val totalBytes = numPixels.toLong() * pf.bytesPerPixel.toLong()
        val inBounds = synchronized(frameLock) { rectWithinFrame(x, y, w, h) }
        if (!inBounds) {
            skipFully(input, totalBytes)
            return
        }

        if (pf.bitsPerPixel == 32 && !pf.bigEndian && pf.trueColor &&
            pf.redMax == 255 && pf.greenMax == 255 && pf.blueMax == 255 &&
            pf.redShift == 16 && pf.greenShift == 8 && pf.blueShift == 0
        ) {
            renderRawFast32(input, x, y, w, h)
            return
        }

        renderRawGeneric(input, x, y, w, h, pf)
    }

    private fun renderRawFast32(
        input: InputStream, x: Int, y: Int, w: Int, h: Int,
    ) {
        val rowBytes = w * 4
        if (rawBuf.size < rowBytes) rawBuf = ByteArray(rowBytes)
        if (pixelBuf.size < w) pixelBuf = IntArray(w)
        val bb = ByteBuffer.wrap(rawBuf, 0, rowBytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()

        for (row in 0 until h) {
            readFully(input, rawBuf, rowBytes)
            bb.clear()
            bb.get(pixelBuf, 0, w)
            for (i in 0 until w) {
                pixelBuf[i] = pixelBuf[i] or 0xFF000000.toInt()
            }
            synchronized(frameLock) {
                if (!rectWithinFrame(x, y + row, w, 1)) return
                frame.setPixels(pixelBuf, 0, w, x, y + row, w, 1)
            }
        }
    }

    private fun renderRawGeneric(
        input: InputStream, x: Int, y: Int, w: Int, h: Int, pf: PixelFormat,
    ) {
        if (pixelBuf.size < w) pixelBuf = IntArray(w)
        for (row in 0 until h) {
            for (col in 0 until w) {
                pixelBuf[col] = decodePixelColor(input, pf)
            }
            synchronized(frameLock) {
                if (!rectWithinFrame(x, y + row, w, 1)) return
                frame.setPixels(pixelBuf, 0, w, x, y + row, w, 1)
            }
        }
    }

    // ---- CopyRect encoding ----

    private fun renderCopyRect(input: InputStream, rect: Rectangle) {
        val d = DataInputStream(input)
        val srcX = d.readUnsignedShort()
        val srcY = d.readUnsignedShort()
        synchronized(frameLock) {
            if (!rectWithinFrame(srcX, srcY, rect.width, rect.height)) return
            if (!rectWithinFrame(rect.x, rect.y, rect.width, rect.height)) return
            val src = Bitmap.createBitmap(frame, srcX, srcY, rect.width, rect.height)
            try {
                canvas.drawBitmap(src, rect.x.toFloat(), rect.y.toFloat(), null)
            } finally {
                src.recycle()
            }
        }
    }

    // ---- RRE encoding ----

    private fun renderRre(input: InputStream, rect: Rectangle) {
        val d = DataInputStream(input)
        val pf = requirePixelFormat()
        val numSubrects = d.readInt()
        if (numSubrects < 0 || numSubrects > MAX_RRE_SUBRECTS) {
            throw VncException("Invalid RRE subrect count: $numSubrects")
        }
        val bgColor = decodePixelColor(input, pf)

        synchronized(frameLock) {
            if (closed || frame.isRecycled) return
            paint.color = bgColor
            canvas.drawRect(
                rect.x.toFloat(), rect.y.toFloat(),
                (rect.x + rect.width).toFloat(), (rect.y + rect.height).toFloat(),
                paint,
            )
        }

        for (i in 0 until numSubrects) {
            val color = decodePixelColor(input, pf)
            val sx = d.readUnsignedShort()
            val sy = d.readUnsignedShort()
            val sw = d.readUnsignedShort()
            val sh = d.readUnsignedShort()
            synchronized(frameLock) {
                if (closed || frame.isRecycled) return
                paint.color = color
                canvas.drawRect(
                    (rect.x + sx).toFloat(), (rect.y + sy).toFloat(),
                    (rect.x + sx + sw).toFloat(), (rect.y + sy + sh).toFloat(),
                    paint,
                )
            }
        }
    }

    // ---- Hextile encoding ----

    private fun renderHextile(input: InputStream, rect: Rectangle) {
        val d = DataInputStream(input)
        val pf = requirePixelFormat()
        val tileSize = 16

        val hTiles = (rect.width + tileSize - 1) / tileSize
        val vTiles = (rect.height + tileSize - 1) / tileSize

        var lastBg = 0xFF000000.toInt()
        var lastFg = 0xFFFFFFFF.toInt()

        for (tileY in 0 until vTiles) {
            for (tileX in 0 until hTiles) {
                if (closed) return
                val tx = rect.x + tileX * tileSize
                val ty = rect.y + tileY * tileSize
                val tw = tileWidth(tileX, hTiles, rect.width, tileSize)
                val th = tileWidth(tileY, vTiles, rect.height, tileSize)

                val subencoding = d.readUnsignedByte()
                val raw = (subencoding and 0x01) != 0

                if (raw) {
                    renderRaw(input, tx, ty, tw, th)
                } else {
                    val hasBg = (subencoding and 0x02) != 0
                    val hasFg = (subencoding and 0x04) != 0
                    val hasSubrects = (subencoding and 0x08) != 0
                    val subrectsColored = (subencoding and 0x10) != 0

                    if (hasBg) lastBg = decodePixelColor(input, pf)
                    if (hasFg) lastFg = decodePixelColor(input, pf)

                    synchronized(frameLock) {
                        if (closed || frame.isRecycled) return
                        paint.color = lastBg
                        canvas.drawRect(
                            tx.toFloat(), ty.toFloat(),
                            (tx + tw).toFloat(), (ty + th).toFloat(),
                            paint,
                        )
                    }

                    if (hasSubrects) {
                        val count = d.readUnsignedByte()
                        for (s in 0 until count) {
                            val color = if (subrectsColored) decodePixelColor(input, pf) else lastFg
                            val coords = d.readUnsignedByte()
                            val dims = d.readUnsignedByte()
                            val sx = coords shr 4
                            val sy = coords and 0x0f
                            val sw = (dims shr 4) + 1
                            val sh = (dims and 0x0f) + 1
                            synchronized(frameLock) {
                                if (closed || frame.isRecycled) return
                                paint.color = color
                                canvas.drawRect(
                                    (tx + sx).toFloat(), (ty + sy).toFloat(),
                                    (tx + sx + sw).toFloat(), (ty + sy + sh).toFloat(),
                                    paint,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun tileWidth(tileNo: Int, total: Int, rectSize: Int, tileSize: Int): Int {
        val overlap = rectSize % tileSize
        return if (tileNo == total - 1 && overlap != 0) overlap else tileSize
    }

    // ---- ZLib encoding ----

    private fun renderZlib(input: InputStream, rect: Rectangle) {
        val d = DataInputStream(input)
        val compressedLen = d.readInt()
        if (compressedLen < 0 || compressedLen > MAX_COMPRESSED_BYTES) {
            throw VncException("Invalid ZLIB compressed length: $compressedLen")
        }
        val compressed = ByteArray(compressedLen)
        d.readFully(compressed)

        synchronized(zlibLock) {
            if (closed) return
            zlibReader.addCompressed(compressed)
            renderRaw(zlibReader, rect.x, rect.y, rect.width, rect.height)
        }
    }

    // ---- ZRLE encoding ----

    private fun renderZrle(input: InputStream, rect: Rectangle) {
        val d = DataInputStream(input)
        val compressedLen = d.readInt()
        if (compressedLen < 0 || compressedLen > MAX_COMPRESSED_BYTES) {
            throw VncException("Invalid ZRLE compressed length: $compressedLen")
        }
        val compressed = ByteArray(compressedLen)
        d.readFully(compressed)

        val pf = requirePixelFormat()
        val tileSize = 64
        val hTiles = (rect.width + tileSize - 1) / tileSize
        val vTiles = (rect.height + tileSize - 1) / tileSize

        synchronized(zrleLock) {
            if (closed) return
            zrleReader.addCompressed(compressed)
            for (tileY in 0 until vTiles) {
                for (tileX in 0 until hTiles) {
                    if (closed) return
                    val tx = rect.x + tileX * tileSize
                    val ty = rect.y + tileY * tileSize
                    val tw = tileWidth(tileX, hTiles, rect.width, tileSize)
                    val th = tileWidth(tileY, vTiles, rect.height, tileSize)
                    decodeZrleTile(pf, tx, ty, tw, th)
                }
            }
        }
    }

    private fun writeTilePixels(buf: IntArray, tx: Int, ty: Int, tw: Int, th: Int) {
        synchronized(frameLock) {
            if (rectWithinFrame(tx, ty, tw, th)) {
                frame.setPixels(buf, 0, tw, tx, ty, tw, th)
            }
        }
    }

    private fun decodeZrleTile(pf: PixelFormat, tx: Int, ty: Int, tw: Int, th: Int) {
        val subencoding = zrleReader.read()
        if (subencoding < 0) throw IOException("ZRLE underflow reading subencoding")
        val numPixels = checkedPixelCount(tw, th)
        if (numPixels <= 0) return

        when {
            subencoding == 0 -> {
                if (pixelBuf.size < numPixels) pixelBuf = IntArray(numPixels)
                for (i in 0 until numPixels) pixelBuf[i] = readCpixel(pf)
                writeTilePixels(pixelBuf, tx, ty, tw, th)
            }
            subencoding == 1 -> {
                val color = readCpixel(pf)
                if (pixelBuf.size < numPixels) pixelBuf = IntArray(numPixels)
                for (i in 0 until numPixels) pixelBuf[i] = color
                writeTilePixels(pixelBuf, tx, ty, tw, th)
            }
            subencoding in 2..16 -> {
                val paletteSize = subencoding
                val palette = IntArray(paletteSize) { readCpixel(pf) }
                val bitsPerIndex = when {
                    paletteSize == 2 -> 1
                    paletteSize <= 4 -> 2
                    else -> 4
                }
                if (pixelBuf.size < numPixels) pixelBuf = IntArray(numPixels)
                unpackPaletteIndices(palette, bitsPerIndex, tw, th, pixelBuf)
                writeTilePixels(pixelBuf, tx, ty, tw, th)
            }
            subencoding == 128 -> {
                if (pixelBuf.size < numPixels) pixelBuf = IntArray(numPixels)
                var filled = 0
                while (filled < numPixels) {
                    val color = readCpixel(pf)
                    val runLen = readRunLength()
                    val end = filled + minOf(runLen, numPixels - filled)
                    for (i in filled until end) pixelBuf[i] = color
                    filled = end
                }
                writeTilePixels(pixelBuf, tx, ty, tw, th)
            }
            subencoding in 130..255 -> {
                val paletteSize = subencoding - 128
                val palette = IntArray(paletteSize) { readCpixel(pf) }
                if (pixelBuf.size < numPixels) pixelBuf = IntArray(numPixels)
                var filled = 0
                while (filled < numPixels) {
                    val raw = zrleReader.read()
                    if (raw < 0) throw IOException("ZRLE underflow in palette RLE")
                    val runTop = (raw and 0x80) != 0
                    val idx = raw and 0x7F
                    val color = if (idx < palette.size) palette[idx] else 0xFF000000.toInt()
                    val runLen = if (runTop) readRunLength() else 1
                    val end = filled + minOf(runLen, numPixels - filled)
                    for (i in filled until end) pixelBuf[i] = color
                    filled = end
                }
                writeTilePixels(pixelBuf, tx, ty, tw, th)
            }
            else -> throw VncException("Unsupported ZRLE subencoding: $subencoding")
        }
    }

    private fun readRunLength(): Int {
        var length = 1L
        while (true) {
            val b = zrleReader.read()
            if (b < 0) throw IOException("ZRLE underflow reading run length")
            length += b
            if (length > Int.MAX_VALUE) throw VncException("ZRLE run length overflow")
            if (b < 255) return length.toInt()
        }
    }

    private fun unpackPaletteIndices(
        palette: IntArray, bitsPerIndex: Int, tw: Int, th: Int, dst: IntArray,
    ) {
        val bytesPerRow = (tw * bitsPerIndex + 7) / 8
        val rowBuf = ByteArray(bytesPerRow)
        val mask = (1 shl bitsPerIndex) - 1
        var dstOffset = 0
        for (row in 0 until th) {
            readFully(zrleReader, rowBuf, bytesPerRow)
            for (col in 0 until tw) {
                val bitPos = col * bitsPerIndex
                val byteIdx = bitPos ushr 3
                val shift = 8 - bitsPerIndex - (bitPos and 7)
                val idx = (rowBuf[byteIdx].toInt() ushr shift) and mask
                dst[dstOffset + col] = if (idx < palette.size) palette[idx] else 0xFF000000.toInt()
            }
            dstOffset += tw
        }
    }

    private fun readCpixel(pf: PixelFormat): Int {
        if (isCpixelCompact(pf)) {
            val b0 = zrleReader.read()
            val b1 = zrleReader.read()
            val b2 = zrleReader.read()
            if ((b0 or b1 or b2) < 0) throw IOException("ZRLE underflow reading CPIXEL")
            val value = if (pf.bigEndian) {
                ((b0.toLong() and 0xFF) shl 16) or
                    ((b1.toLong() and 0xFF) shl 8) or
                    (b2.toLong() and 0xFF)
            } else {
                (b0.toLong() and 0xFF) or
                    ((b1.toLong() and 0xFF) shl 8) or
                    ((b2.toLong() and 0xFF) shl 16)
            }
            val r = ((value shr pf.redShift) and pf.redMax.toLong()).toInt()
            val g = ((value shr pf.greenShift) and pf.greenMax.toLong()).toInt()
            val b = ((value shr pf.blueShift) and pf.blueMax.toLong()).toInt()
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return decodePixelColor(zrleReader, pf)
    }

    private fun isCpixelCompact(pf: PixelFormat): Boolean {
        return pf.bitsPerPixel == 32 &&
            pf.trueColor &&
            pf.depth <= 24 &&
            pf.redMax == 255 && pf.greenMax == 255 && pf.blueMax == 255
    }

    // ---- Cursor pseudo-encoding ----

    private fun renderCursor(input: InputStream, rect: Rectangle) {
        val w = rect.width
        val h = rect.height
        val hotspotX = rect.x
        val hotspotY = rect.y
        val listener = session.config.onCursorUpdate

        if (w == 0 || h == 0) {
            listener?.invoke(null, 0, 0)
            return
        }
        if (w < 0 || h < 0 || w > MAX_CURSOR_DIMENSION || h > MAX_CURSOR_DIMENSION) {
            throw VncException("Invalid cursor dimensions: ${w}x$h")
        }

        val pf = requirePixelFormat()
        val pixelCount = w.toLong() * h.toLong()
        val pixelBytesLong = pf.bytesPerPixel.toLong() * pixelCount
        val stride = (w + 7) / 8
        val maskBytesLong = stride.toLong() * h.toLong()
        if (pixelBytesLong > MAX_COMPRESSED_BYTES || maskBytesLong > MAX_COMPRESSED_BYTES) {
            throw VncException("Cursor payload too large: ${w}x$h")
        }
        val pixelData = ByteArray(pixelBytesLong.toInt())
        val maskData = ByteArray(maskBytesLong.toInt())
        val d = DataInputStream(input)
        d.readFully(pixelData)
        d.readFully(maskData)

        if (listener == null) return

        val pixelStream = ByteArrayInputStream(pixelData)
        val argb = IntArray(pixelCount.toInt())
        for (row in 0 until h) {
            for (col in 0 until w) {
                val color = decodePixelColor(pixelStream, pf)
                val maskByte = maskData[row * stride + (col ushr 3)].toInt() and 0xFF
                val bit = (maskByte ushr (7 - (col and 7))) and 1
                argb[row * w + col] = if (bit == 1) color else 0
            }
        }
        val bmp = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
        listener(bmp, hotspotX, hotspotY)
    }

    // ---- Pixel decoding ----

    private fun decodePixelColor(input: InputStream, pf: PixelFormat): Int {
        val bytesToRead = pf.bytesPerPixel
        var value = 0L
        if (pf.bigEndian) {
            for (i in 0 until bytesToRead) {
                val byte = input.read()
                if (byte < 0) throw IOException("Unexpected end of stream")
                value = (value shl 8) or (byte.toLong() and 0xFF)
            }
        } else {
            for (i in 0 until bytesToRead) {
                val byte = input.read()
                if (byte < 0) throw IOException("Unexpected end of stream")
                value = value or ((byte.toLong() and 0xFF) shl (i * 8))
            }
        }

        val r: Int
        val g: Int
        val b: Int

        if (pf.trueColor) {
            r = stretch(((value shr pf.redShift) and pf.redMax.toLong()).toInt(), pf.redMax)
            g = stretch(((value shr pf.greenShift) and pf.greenMax.toLong()).toInt(), pf.greenMax)
            b = stretch(((value shr pf.blueShift) and pf.blueMax.toLong()).toInt(), pf.blueMax)
        } else {
            val entry = colorMap[value]
            if (entry != null) {
                r = (entry.red.toDouble() / 257).toInt().coerceIn(0, 255)
                g = (entry.green.toDouble() / 257).toInt().coerceIn(0, 255)
                b = (entry.blue.toDouble() / 257).toInt().coerceIn(0, 255)
            } else {
                r = 0; g = 0; b = 0
            }
        }

        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun stretch(value: Int, max: Int): Int {
        if (max <= 0) return 0
        return if (max == 255) value else (value * (255.0 / max)).toInt().coerceIn(0, 255)
    }

    private fun readFully(input: InputStream, buf: ByteArray, len: Int) {
        var offset = 0
        while (offset < len) {
            val n = input.read(buf, offset, len - offset)
            if (n < 0) throw IOException("Unexpected end of stream")
            offset += n
        }
    }

    override fun close() {
        synchronized(frameLock) {
            closed = true
            if (!frame.isRecycled) {
                frame.recycle()
            }
        }
        synchronized(zlibLock) {
            try { zlibInflater.end() } catch (_: Exception) {}
        }
        synchronized(zrleLock) {
            try { zrleInflater.end() } catch (_: Exception) {}
        }
    }

    /**
     * InputStream adapter over a session-scoped Inflater.
     */
    private class InflaterReader(private val inflater: Inflater) : InputStream() {
        private val buf = ByteArray(8192)
        private var pos = 0
        private var limit = 0

        fun addCompressed(compressed: ByteArray) {
            inflater.setInput(compressed)
        }

        override fun read(): Int {
            if (pos >= limit) refill()
            return buf[pos++].toInt() and 0xFF
        }

        override fun read(dst: ByteArray, off: Int, n: Int): Int {
            if (n == 0) return 0
            if (pos >= limit) refill()
            val avail = minOf(n, limit - pos)
            System.arraycopy(buf, pos, dst, off, avail)
            pos += avail
            return avail
        }

        private fun refill() {
            pos = 0
            limit = 0
            while (limit == 0) {
                limit = inflater.inflate(buf)
                if (limit == 0) {
                    if (inflater.finished() || inflater.needsInput() || inflater.needsDictionary()) {
                        throw IOException("Inflater underflow: no more input available")
                    }
                }
            }
        }
    }
}
