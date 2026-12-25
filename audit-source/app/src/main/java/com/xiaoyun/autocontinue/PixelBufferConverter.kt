package com.xiaoyun.autocontinue

/** Converts RGBA_8888 plane bytes to Android ARGB color ints without stride assumptions. */
internal object PixelBufferConverter {
    fun rgbaToArgb(bytes: ByteArray, width: Int, height: Int, rowStride: Int, pixelStride: Int): IntArray {
        require(width > 0 && height > 0 && pixelStride >= 4 && rowStride >= width * pixelStride)
        require(bytes.size >= (height - 1) * rowStride + (width - 1) * pixelStride + 4)
        return IntArray(width * height).also { out ->
            for (y in 0 until height) for (x in 0 until width) {
                val i = y * rowStride + x * pixelStride
                val r = bytes[i].toInt() and 0xff
                val g = bytes[i + 1].toInt() and 0xff
                val b = bytes[i + 2].toInt() and 0xff
                val a = bytes[i + 3].toInt() and 0xff
                out[y * width + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }
}
