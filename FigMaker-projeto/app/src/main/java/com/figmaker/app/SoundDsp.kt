package com.figmaker.app

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/** Efeitos sobre PCM mono 48 kHz: tom, volume e fade. */
object SoundDsp {
    private const val WIN = 1920    // 40 ms
    private const val HOP = WIN / 2
    private const val SEEK = 600    // ~12 ms de busca para emendar as ondas sem falhas

    /** Muda o tom em [semitones] sem mudar a duração. */
    fun pitch(input: ShortArray, semitones: Int): ShortArray {
        if (semitones == 0 || input.size < WIN) return input
        val r = 2.0.pow(semitones / 12.0)
        val long = stretch(input, r)
        return ShortArray(input.size) { i ->
            val p = i * r
            val a = p.toInt().coerceAtMost(long.size - 1)
            val b = minOf(a + 1, long.size - 1)
            (long[a] + (long[b] - long[a]) * (p - a)).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** Estica a duração por [factor] mantendo o tom (WSOLA). */
    private fun stretch(x: ShortArray, factor: Double): ShortArray {
        val len = (x.size * factor).toInt() + WIN
        val out = FloatArray(len)
        val weight = FloatArray(len)
        val window = FloatArray(WIN) { (0.5 - 0.5 * cos(2 * PI * it / WIN)).toFloat() }
        fun at(i: Int) = if (i >= 0 && i < x.size) x[i].toInt() else 0
        var prev = 0
        var frame = 0
        while (frame * HOP + WIN <= len) {
            val target = (frame * HOP / factor).toInt()
            var best = target.coerceAtMost(x.size - 1)
            if (frame > 0) {
                val expected = prev + HOP
                var bestScore = -Double.MAX_VALUE
                var c = maxOf(0, target - SEEK)
                while (c <= minOf(x.size - 1, target + SEEK)) {
                    var dot = 0.0
                    var energy = 1.0
                    var k = 0
                    while (k < HOP) {
                        val v = at(c + k)
                        dot += v.toDouble() * at(expected + k)
                        energy += v.toDouble() * v
                        k += 4
                    }
                    val score = dot / sqrt(energy)
                    if (score > bestScore) { bestScore = score; best = c }
                    c += 2
                }
            }
            for (k in 0 until WIN) {
                out[frame * HOP + k] += at(best + k) * window[k]
                weight[frame * HOP + k] += window[k]
            }
            prev = best
            frame++
        }
        return ShortArray(len) { i ->
            val w = weight[i]
            if (w < 0.05f) 0.toShort() else (out[i] / w).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /**
     * Nivela o áudio (cerca de -16 dBFS) e aplica o volume escolhido (1.0 = 100%).
     * Picos altos são arredondados para não distorcer feio.
     */
    fun volume(pcm: ShortArray, volume: Float) {
        var peak = 0
        var sq = 0.0
        for (s in pcm) {
            val v = s.toInt()
            peak = maxOf(peak, abs(v))
            sq += v.toDouble() * v
        }
        if (peak < 100) return
        val gain = minOf(5200.0 / sqrt(sq / pcm.size), 29000.0 / peak, 8.0) * volume
        val knee = 29000.0
        val room = 32767.0 - knee
        for (i in pcm.indices) {
            var v = pcm[i] * gain
            if (v > knee) v = knee + room * tanh((v - knee) / room)
            else if (v < -knee) v = -knee - room * tanh((-v - knee) / room)
            pcm[i] = v.toInt().toShort()
        }
    }

    /** Fade curto nas pontas, para o corte não estalar. */
    fun fade(pcm: ShortArray) {
        val n = minOf(960, pcm.size / 2)
        for (i in 0 until n) {
            pcm[i] = (pcm[i] * i / n).toShort()
            val j = pcm.size - 1 - i
            pcm[j] = (pcm[j] * i / n).toShort()
        }
    }
}
