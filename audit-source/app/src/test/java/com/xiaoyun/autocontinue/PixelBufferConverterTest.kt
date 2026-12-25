package com.xiaoyun.autocontinue

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class PixelBufferConverterTest {
    @Test fun convertsRgbaAndHonorsRowPadding() {
        val bytes = byteArrayOf(
            0x11,0x22,0x33,0xff.toByte(), 0x44,0x55,0x66,0x80.toByte(), 9,9,9,9,
            0x77,0x88.toByte(),0x99.toByte(),0xff.toByte(), 0xaa.toByte(),0xbb.toByte(),0xcc.toByte(),0x40
        )
        assertArrayEquals(intArrayOf(0xff112233.toInt(),0x80445566.toInt(),0xff778899.toInt(),0x40aabbcc), PixelBufferConverter.rgbaToArgb(bytes, 2, 2, 12, 4))
    }
}
