package com.figmaker.app

import android.graphics.Bitmap

object WebpEncoder {
    init { System.loadLibrary("figmaker") }

    /**
     * Todos os bitmaps devem ser ARGB_8888 e do mesmo tamanho. 1 frame = webp estático.
     * [method]: 0 (rápido) a 6 (lento, arquivo menor).
     */
    fun encode(frames: Array<Bitmap>, delaysMs: IntArray, quality: Int, lossless: Boolean, method: Int = 4): ByteArray? =
        encodeNative(frames, delaysMs, quality, lossless, method)

    private external fun encodeNative(
        frames: Array<Bitmap>, delaysMs: IntArray, quality: Int, lossless: Boolean, method: Int
    ): ByteArray?
}
