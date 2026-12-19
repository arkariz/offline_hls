package com.arkarizdev.offline_hls.engine

import java.io.File
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class TsContinuityTest {
    private val file = File.createTempFile("mpegts", ".bin")

    @After
    fun tearDown() {
        file.delete()
    }

    private fun packet(pid: Int, cc: Int, fill: Int, payload: Boolean = true) = ByteArray(188) { fill.toByte() }.also {
        it[0] = 0x47
        it[1] = (pid shr 8).toByte()
        it[2] = pid.toByte()
        it[3] = ((if (payload) 0x10 else 0x20) or cc).toByte()
    }

    private fun repaired(vararg packets: ByteArray): List<Int> {
        file.writeBytes(packets.fold(ByteArray(0)) { a, b -> a + b })
        TsContinuity.repair(file)
        val out = file.readBytes()
        return (0 until out.size / 188).map { out[it * 188 + 3].toInt() and 0x0f }
    }

    @Test
    fun countersContinueAcrossSegmentsPerPid() {
        val got = repaired(
            packet(256, 14, 1), packet(257, 3, 2), packet(256, 15, 3),
            packet(256, 0, 4), packet(257, 0, 5), packet(256, 0, 6), packet(257, 1, 7),
        )
        assertEquals(listOf(14, 3, 15, 0, 4, 1, 5), got)
        val once = file.readBytes()
        TsContinuity.repair(file)
        assertArrayEquals(once, file.readBytes())
    }

    @Test
    fun duplicatesAndPacketsWithoutPayloadKeepTheirCounter() {
        assertEquals(listOf(5, 5, 5, 6), repaired(packet(256, 5, 1), packet(256, 5, 1), packet(256, 5, 9, payload = false), packet(256, 6, 2)))
    }

    @Test
    fun otherContainersAreUntouched() {
        val data = ByteArray(1000) { (it * 7).toByte() }
        file.writeBytes(data)
        TsContinuity.repair(file)
        assertArrayEquals(data, file.readBytes())
    }
}
