package com.figmaker.app

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder

object OpusOggEncoder {
    init { System.loadLibrary("figmaker") }
    external fun encode(pcm48kMono: ShortArray, bitrate: Int): ByteArray?
}

/** O que o usuário ajustou no som. */
data class SoundSettings(val startMs: Int, val endMs: Int, val volume: Int = 100, val semitones: Int = 0)

/** Som pronto para o pacote. Guarda o áudio original para poder editar de novo. */
class Sound(val opus: ByteArray, val durationMs: Int, val source: ShortArray, val settings: SoundSettings)

/**
 * Converte qualquer áudio (ou a trilha de um vídeo) para o formato de som de figurinha do WhatsApp:
 * Ogg Opus mono, até 10 s e até 256 KB.
 */
object SoundConverter {
    private const val RATE = 48000
    const val MAX_CLIP_MS = 9_900             // folga para o limite de 10 s
    private const val MAX_SOURCE_S = 120      // dá para escolher um trecho dos 2 primeiros minutos
    private const val MAX_BYTES = 256 * 1024

    fun load(ctx: Context, uri: Uri): ShortArray {
        val pcm = decode(ctx, uri)
        if (pcm.size < RATE / 10) throw IllegalArgumentException("O áudio é curto demais")
        return pcm
    }

    fun defaults(source: ShortArray) = SoundSettings(0, minOf(source.size / (RATE / 1000), MAX_CLIP_MS))

    /** Corta, aplica tom e volume e gera o .opus. */
    fun render(source: ShortArray, set: SoundSettings): Sound {
        val from = (set.startMs * (RATE / 1000)).coerceIn(0, source.size - 1)
        val to = (set.endMs * (RATE / 1000)).coerceIn(from + 1, minOf(source.size, from + MAX_CLIP_MS * (RATE / 1000)))
        val pcm = SoundDsp.pitch(source.copyOfRange(from, to), set.semitones)
        SoundDsp.volume(pcm, set.volume / 100f)
        SoundDsp.fade(pcm)
        val opus = OpusOggEncoder.encode(pcm, 32_000)
            ?: throw IllegalStateException("Falha ao gerar o som")
        if (opus.size > MAX_BYTES) throw IllegalStateException("Som maior que 256 KB")
        return Sound(opus, pcm.size / (RATE / 1000), source, set)
    }

    /** Decodifica os primeiros segundos e devolve PCM mono em 48 kHz. */
    private fun decode(ctx: Context, uri: Uri): ShortArray {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(ctx, uri, null)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException("Esse arquivo não tem áudio")
            val format = ex.getTrackFormat(track)
            ex.selectTrack(track)

            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var isFloat = false

            val dec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = dec
            dec.configure(format, null, null, 0)
            dec.start()

            val mono = ByteArrayOutputStream()   // PCM 16 bits, little-endian
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var idle = 0
            while (idle < 500 && mono.size() / 2 < rate.toLong() * MAX_SOURCE_S) {
                if (!inputDone) {
                    val i = dec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(dec.getInputBuffer(i)!!, 0)
                        if (n < 0) {
                            dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = dec.outputFormat
                    rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    isFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                } else if (o >= 0) {
                    idle = 0
                    val buf = dec.getOutputBuffer(o)!!
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    buf.order(ByteOrder.nativeOrder())
                    val frameBytes = channels * (if (isFloat) 4 else 2)
                    while (buf.remaining() >= frameBytes) {
                        var sum = 0f
                        for (c in 0 until channels) {
                            sum += if (isFloat) buf.float * 32767f else buf.short.toFloat()
                        }
                        val v = (sum / channels).toInt().coerceIn(-32768, 32767)
                        mono.write(v and 0xFF)
                        mono.write((v shr 8) and 0xFF)
                    }
                    dec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                } else {
                    idle++
                }
            }
            return resample(mono.toByteArray(), rate)
        } finally {
            codec?.release()
            ex.release()
        }
    }

    private fun resample(bytes: ByteArray, rate: Int): ShortArray {
        val n = bytes.size / 2
        if (n == 0) return ShortArray(0)
        fun at(i: Int) = ((bytes[2 * i].toInt() and 0xFF) or (bytes[2 * i + 1].toInt() shl 8)).toShort().toInt()
        val len = minOf(n.toLong() * RATE / rate, (MAX_SOURCE_S * RATE).toLong()).toInt()
        return ShortArray(len) { i ->
            val p = i.toDouble() * rate / RATE
            val a = p.toInt().coerceAtMost(n - 1)
            val b = minOf(a + 1, n - 1)
            (at(a) + (at(b) - at(a)) * (p - a)).toInt().toShort()
        }
    }
}
