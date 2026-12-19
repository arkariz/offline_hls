package com.arkarizdev.offline_hls.engine

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdtsTest {
    /** ADTS header for [payload]; [rateIndex] 4 = 44100, 7 = 22050. */
    private fun frame(payload: ByteArray, rateIndex: Int, crc: Boolean = false): ByteArray {
        val len = payload.size + if (crc) 9 else 7
        val h = byteArrayOf(
            0xff.toByte(), (if (crc) 0xf0 else 0xf1).toByte(), (0x40 or (rateIndex shl 2)).toByte(),
            (0x80 or (len shr 11)).toByte(), (len shr 3).toByte(), (((len and 7) shl 5) or 0x1f).toByte(), 0xfc.toByte(),
        )
        return h + (if (crc) ByteArray(2) else ByteArray(0)) + payload
    }

    private fun payloads(all: ByteArray, frames: List<Adts.Frame>) = frames.map { all.copyOfRange(it.offset, it.offset + it.size) }

    @Test
    fun splitsMergedFramesAndSpacesTimestamps() {
        val a = ByteArray(300) { 1 }
        val b = ByteArray(50) { 2 }
        val c = ByteArray(2000) { 3 }
        val all = frame(a, 7) + frame(b, 7, crc = true) + frame(c, 7)
        val out = Adts.split(ByteBuffer.wrap(all), all.size)!!
        listOf(a, b, c).zip(payloads(all, out)).forEach { (want, got) -> assertArrayEquals(want, got) }
        assertEquals(listOf(0L, 46_439L, 92_879L), out.map { it.timeUs })
    }

    @Test
    fun rawOrTruncatedSamplesAreLeftAlone() {
        val raw = byteArrayOf(0x21, 0x1b, 0x54, 1, 2, 3, 4, 5, 6)
        assertNull(Adts.split(ByteBuffer.wrap(raw), raw.size))
        val cut = frame(ByteArray(100), 4).copyOf(60)
        assertNull(Adts.split(ByteBuffer.wrap(cut), cut.size))
    }
}
