package com.displayswarm.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HevcSupportTest {
    @Test fun theSystemsAnswerWinsOverTheName() {
        assertTrue(HevcSupport.isHardware("c2.google.av1.decoder", accelerated = true))
        assertFalse(HevcSupport.isHardware("c2.qti.hevc.decoder", accelerated = false))
    }

    @Test fun olderAndroidTellsSoftwareDecodersByName() {
        for (software in listOf("OMX.google.hevc.decoder", "c2.android.hevc.decoder", "OMX.SEC.hevc.sw.dec", "OMX.ffmpeg.hevc.decoder")) {
            assertFalse(software, HevcSupport.isHardware(software, accelerated = null))
        }
        for (hardware in listOf("OMX.qcom.video.decoder.hevc", "OMX.Exynos.hevc.dec", "c2.mtk.hevc.decoder")) {
            assertTrue(hardware, HevcSupport.isHardware(hardware, accelerated = null))
        }
    }

    @Test fun sizesAreRoundedUpToTheDecodersBlocks() {
        assertEquals(1088, HevcSupport.alignUp(1080, 16))
        assertEquals(1920, HevcSupport.alignUp(1920, 16))
        assertEquals(1081, HevcSupport.alignUp(1081, 1))
    }

    @Test fun refreshRateIsWholeFrames() {
        assertEquals(60, HevcSupport.frameRate(59_940))
        assertEquals(60, HevcSupport.frameRate(60_000))
        assertEquals(120, HevcSupport.frameRate(120_000))
    }
}
