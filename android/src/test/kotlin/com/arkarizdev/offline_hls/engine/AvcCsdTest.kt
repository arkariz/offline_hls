package com.arkarizdev.offline_hls.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AvcCsdTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    // csd-0 as logged by MediaMuxer.addTrack on a Xiaomi 22021211RG (Android 14)
    // for Apple's bipbop gear1 stream: SPS and PPS together, no csd-1.
    private val sps = bytes(0x27, 0x4d, 0x40, 0x15, 0xa9, 0x18, 0x32, 0x13, 0xfd, 0xe0, 0x0d, 0x41,
        0x80, 0x41, 0xad, 0xb0, 0xad, 0x7b, 0xdf, 0x01)
    private val pps = bytes(0x28, 0xde, 0x09, 0x88)
    private val start4 = bytes(0, 0, 0, 1)
    private val start3 = bytes(0, 0, 1)

    @Test fun splitsCombinedSpsAndPps() {
        val (s, p) = AvcCsd.split(start4 + sps + start4 + pps)!!
        assertArrayEquals(start4 + sps, s)
        assertArrayEquals(start4 + pps, p)
    }

    @Test fun acceptsThreeByteStartCodes() {
        val (s, p) = AvcCsd.split(start3 + sps + start3 + pps)!!
        assertArrayEquals(start4 + sps, s)
        assertArrayEquals(start4 + pps, p)
    }

    @Test fun keepsEveryParameterSetOfEachKind() {
        val pps2 = bytes(0x28, 0x01, 0x02)
        val (_, p) = AvcCsd.split(start4 + sps + start4 + pps + start3 + pps2)!!
        assertArrayEquals(start4 + pps + start4 + pps2, p)
    }

    @Test fun ignoresOtherNalTypes() {
        val sei = bytes(0x06, 0x05, 0x01)
        val (s, p) = AvcCsd.split(start4 + sei + start4 + sps + start4 + pps)!!
        assertArrayEquals(start4 + sps, s)
        assertArrayEquals(start4 + pps, p)
    }

    @Test fun nullWithoutPps() {
        assertNull(AvcCsd.split(start4 + sps))
    }

    @Test fun nullForEmptyOrNonAnnexB() {
        assertNull(AvcCsd.split(ByteArray(0)))
        assertNull(AvcCsd.split(bytes(1, 0x64, 0, 0x15))) // avcC-style, not Annex-B
    }
}
