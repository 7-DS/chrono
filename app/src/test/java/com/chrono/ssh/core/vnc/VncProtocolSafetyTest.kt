package com.chrono.ssh.core.vnc

import com.chrono.ssh.core.vnc.protocol.FramebufferUpdateRequest
import com.chrono.ssh.core.vnc.protocol.PointerEvent
import com.chrono.ssh.core.vnc.protocol.ServerCutText
import com.chrono.ssh.core.vnc.protocol.ServerInit
import com.chrono.ssh.core.vnc.protocol.VncException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VncProtocolSafetyTest {

    @Test
    fun bpp8TrueUsesStandardRgb233Shifts() {
        val depth = ColorDepth.BPP_8_TRUE
        assertEquals(8, depth.bitsPerPixel)
        assertEquals(7, depth.redMax)
        assertEquals(7, depth.greenMax)
        assertEquals(3, depth.blueMax)
        assertEquals(0, depth.redShift)
        assertEquals(3, depth.greenShift)
        assertEquals(6, depth.blueShift)
    }

    @Test(expected = VncException::class)
    fun serverInitRejectsNegativeNameLength() {
        val baos = ByteArrayOutputStream()
        val d = DataOutputStream(baos)
        d.writeShort(1024) // width
        d.writeShort(768)  // height
        d.write(ByteArray(16)) // PixelFormat
        d.writeInt(-5) // negative nameLen
        ServerInit.decode(ByteArrayInputStream(baos.toByteArray()))
    }

    @Test(expected = VncException::class)
    fun serverInitRejectsOversizedNameLength() {
        val baos = ByteArrayOutputStream()
        val d = DataOutputStream(baos)
        d.writeShort(1024)
        d.writeShort(768)
        d.write(ByteArray(16))
        d.writeInt(1_000_000)
        ServerInit.decode(ByteArrayInputStream(baos.toByteArray()))
    }

    @Test(expected = VncException::class)
    fun serverCutTextRejectsNegativeLength() {
        val baos = ByteArrayOutputStream()
        val d = DataOutputStream(baos)
        d.writeByte(3)
        d.write(ByteArray(3))
        d.writeInt(-1)
        ServerCutText.decode(ByteArrayInputStream(baos.toByteArray()))
    }

    @Test(expected = VncException::class)
    fun serverCutTextRejectsOversizedLength() {
        val baos = ByteArrayOutputStream()
        val d = DataOutputStream(baos)
        d.writeByte(3)
        d.write(ByteArray(3))
        d.writeInt(100 * 1024 * 1024)
        ServerCutText.decode(ByteArrayInputStream(baos.toByteArray()))
    }

    @Test
    fun sessionIgnoresOutOfBoundsMouseButtonsAndZeroSizeUpdates() {
        val out = ByteArrayOutputStream()
        val session = VncSession(VncConfig(), ByteArrayInputStream(ByteArray(0)), out)

        session.updateMouseButton(0, true)
        session.updateMouseButton(9, true)
        session.requestFramebufferUpdate(incremental = false)

        assertEquals(0, out.size())
    }

    @Test
    fun sessionClampsPointerCoordinatesToFramebufferBounds() {
        val out = ByteArrayOutputStream()
        val session = VncSession(VncConfig(), ByteArrayInputStream(ByteArray(0)), out)
        session.framebufferWidth = 800
        session.framebufferHeight = 600

        session.sendPointerEvent(-50, 9999)

        assertEquals(0 to 599, session.pointerPosition())
    }

    @Test
    fun pointerEventAndFramebufferUpdateRequestClampValues() {
        val pointerOut = ByteArrayOutputStream()
        PointerEvent(-10, 99_999, 0x101).encode(pointerOut)
        val pBytes = pointerOut.toByteArray()
        assertEquals(6, pBytes.size)
        assertEquals(1, pBytes[1].toInt() and 0xFF)
        assertEquals(0, ((pBytes[2].toInt() and 0xFF) shl 8) or (pBytes[3].toInt() and 0xFF))
        assertEquals(0xFFFF, ((pBytes[4].toInt() and 0xFF) shl 8) or (pBytes[5].toInt() and 0xFF))

        val reqOut = ByteArrayOutputStream()
        FramebufferUpdateRequest(true, -1, -2, 80_000, 90_000).encode(reqOut)
        val rBytes = reqOut.toByteArray()
        assertEquals(10, rBytes.size)
        assertTrue((rBytes[1].toInt() and 0xFF) == 1)
    }
}
