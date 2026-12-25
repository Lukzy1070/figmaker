package com.figmaker.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import com.bumptech.glide.gifdecoder.GifDecoder
import com.bumptech.glide.gifdecoder.GifHeaderParser
import com.bumptech.glide.gifdecoder.StandardGifDecoder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class Media(val frames: List<Bitmap>, val delays: List<Int>) {
    val animated: Boolean get() = frames.size > 1
}

class Built(val webp: ByteArray, val animated: Boolean, val tray: ByteArray, val sound: Sound? = null)

/** Frames pequenos usados só para a prévia animada na tela (não vão para o WebP final). */
class Preview(val frames: List<Bitmap>, val delays: IntArray) {
    private val total = delays.sum().coerceAtLeast(1)
    fun frameAt(timeMs: Long): Bitmap {
        var t = (timeMs % total).toInt()
        for (i in frames.indices) {
            if (t < delays[i]) return frames[i]
            t -= delays[i]
        }
        return frames.last()
    }
}

class CancelledException : RuntimeException("cancelado")

/** Permite cancelar e acompanhar o progresso de uma conversão em segundo plano. */
class Control(
    private val isCancelled: () -> Boolean = { false },
    private val onProgress: (Float) -> Unit = {}
) {
    fun check() { if (isCancelled()) throw CancelledException() }
    fun report(f: Float) = onProgress(f.coerceIn(0f, 1f))
    /** Mapeia o progresso 0..1 desta etapa para a faixa [lo, hi] do total. */
    fun sub(lo: Float, hi: Float) = Control(isCancelled) { f -> onProgress(lo + (hi - lo) * f) }
}

/** Um arquivo escolhido + o enquadramento (zoom/posição) definido pelo usuário. */
class Item(val uri: Uri, val kind: Int, val editorBmp: Bitmap, val srcW: Int, val srcH: Int) {
    companion object {
        const val STATIC = 0
        const val GIF = 1
        const val VIDEO = 2
    }

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    // saída (512x512) = origem * scale + (tx, ty)   [origem em pixels do arquivo original]
    var scale = 1f
    // esticar: multiplicadores independentes de largura/altura (1 = proporção original)
    var sx = 1f
    var sy = 1f
    var tx = 0f
    var ty = 0f

    val fitScale: Float get() = minOf(Converter.SIZE / srcW.toFloat(), Converter.SIZE / srcH.toFloat())
    val fillScale: Float get() = maxOf(Converter.SIZE / srcW.toFloat(), Converter.SIZE / srcH.toFloat())

    /** Prévia animada (só GIF/vídeo). Carregada em segundo plano e só para o item exibido. */
    @Volatile var preview: Preview? = null
    @Volatile var previewLoading = false

    /** Som opcional da figurinha, já convertido para .opus. */
    var sound: Sound? = null

    init { reset(true) }

    /** Cópia independente do enquadramento atual, para converter sem travar a edição. */
    fun snapshot(): Item {
        val c = Item(uri, kind, editorBmp, srcW, srcH)
        c.scale = scale; c.sx = sx; c.sy = sy; c.tx = tx; c.ty = ty
        c.sound = sound
        return c
    }

    fun reset(fill: Boolean) {
        scale = if (fill) fillScale else fitScale
        sx = 1f
        sy = 1f
        tx = (Converter.SIZE - srcW * scale) / 2f
        ty = (Converter.SIZE - srcH * scale) / 2f
    }

    /** Estica a mídia para cobrir os 512x512 inteiros, ignorando a proporção original. */
    fun stretchToFill() {
        scale = fillScale
        sx = (Converter.SIZE / srcW.toFloat()) / scale
        sy = (Converter.SIZE / srcH.toFloat()) / scale
        tx = 0f
        ty = 0f
    }

    /** Muda o esticamento mantendo o centro da mídia no mesmo lugar. */
    fun setStretch(newSx: Float, newSy: Float) {
        val cx = tx + srcW * scale * sx / 2f
        val cy = ty + srcH * scale * sy / 2f
        sx = newSx
        sy = newSy
        tx = cx - srcW * scale * sx / 2f
        ty = cy - srcH * scale * sy / 2f
    }

    /** Desenha o resultado num quadrado de [size] pixels (usado no editor e na prévia). */
    fun draw(canvas: Canvas, size: Float) {
        val bmp = preview?.frameAt(SystemClock.uptimeMillis()) ?: editorBmp
        val k = size / Converter.SIZE
        val m = Matrix()
        m.setScale(scale * sx * srcW / bmp.width, scale * sy * srcH / bmp.height)
        m.postTranslate(tx, ty)
        m.postScale(k, k)
        canvas.save()
        canvas.clipRect(0f, 0f, size, size)
        canvas.drawBitmap(bmp, m, paint)
        canvas.restore()
    }
}

object Converter {
    const val SIZE = 512
    private const val MAX_FRAMES = 80
    private const val MAX_TOTAL_MS = 10_000
    private const val PREVIEW_SIDE = 320
    private const val PREVIEW_FRAMES = 48
    private val renderPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    // ---------- abrir arquivos (para o editor) ----------

    fun openItem(ctx: Context, uri: Uri): Item {
        val type = ctx.contentResolver.getType(uri) ?: ""
        if (type.startsWith("video/")) return openVideo(ctx, uri)
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalArgumentException("Não consegui abrir o arquivo")
        return if (isGif(bytes)) openGif(uri, bytes)
        else try { openStatic(uri, bytes) } catch (e: Exception) { openVideo(ctx, uri) }
    }

    private fun isGif(b: ByteArray) = b.size > 6 &&
        b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte()

    private fun forEditor(src: Bitmap): Bitmap {
        val m = maxOf(src.width, src.height)
        return if (m > 1024) {
            val s = 1024f / m
            Bitmap.createScaledBitmap(
                src, (src.width * s).toInt().coerceAtLeast(1), (src.height * s).toInt().coerceAtLeast(1), true
            )
        } else src.copy(Bitmap.Config.ARGB_8888, false)
    }

    private fun openStatic(uri: Uri, bytes: ByteArray): Item {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 1600 || bounds.outHeight / sample > 1600) sample *= 2
        var bmp = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: throw IllegalArgumentException("Imagem inválida")

        val orientation = try {
            ExifInterface(ByteArrayInputStream(bytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (e: Exception) { ExifInterface.ORIENTATION_NORMAL }
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
        }
        if (!m.isIdentity) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        return Item(uri, Item.STATIC, bmp, bmp.width, bmp.height)
    }

    private fun gifDecoder(bytes: ByteArray, sample: Int = 1): StandardGifDecoder {
        val header = GifHeaderParser().setData(bytes).parseHeader()
        if (header.numFrames <= 0) throw IllegalArgumentException("GIF inválido")
        val provider = object : GifDecoder.BitmapProvider {
            override fun obtain(width: Int, height: Int, config: Bitmap.Config): Bitmap =
                Bitmap.createBitmap(width, height, config)
            override fun release(bitmap: Bitmap) {}
            override fun obtainByteArray(size: Int): ByteArray = ByteArray(size)
            override fun release(bytes: ByteArray) {}
            override fun obtainIntArray(size: Int): IntArray = IntArray(size)
            override fun release(array: IntArray) {}
        }
        return StandardGifDecoder(provider, header, ByteBuffer.wrap(bytes), sample)
    }

    private fun openGif(uri: Uri, bytes: ByteArray): Item {
        val dec = gifDecoder(bytes)
        dec.advance()
        val f = dec.nextFrame ?: throw IllegalArgumentException("GIF inválido")
        return Item(uri, Item.GIF, forEditor(f), f.width, f.height)
    }

    private fun openVideo(ctx: Context, uri: Uri): Item {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, uri)
            val f = r.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: throw IllegalArgumentException("Não consegui ler o vídeo")
            return Item(uri, Item.VIDEO, forEditor(f), f.width, f.height)
        } finally {
            r.release()
        }
    }

    // ---------- gerar os frames finais 512x512 (com o recorte do usuário) ----------

    fun render(item: Item, frame: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val k = item.srcW.toFloat() / frame.width
        val m = Matrix()
        m.setScale(k * item.scale * item.sx, k * item.scale * item.sy)
        m.postTranslate(item.tx, item.ty)
        Canvas(out).drawBitmap(frame, m, renderPaint)
        return out
    }

    fun buildMedia(ctx: Context, item: Item, ctl: Control = Control()): Media = when (item.kind) {
        Item.STATIC -> Media(listOf(render(item, item.editorBmp)), listOf(1000))
        Item.GIF -> gifMedia(ctx, item, ctl)
        else -> videoMedia(ctx, item, ctl)
    }

    private fun gifMedia(ctx: Context, item: Item, ctl: Control): Media {
        val bytes = ctx.contentResolver.openInputStream(item.uri)?.use { it.readBytes() }
            ?: throw IllegalArgumentException("Não consegui abrir o GIF")
        val decoder = gifDecoder(bytes)
        val n = decoder.frameCount
        val step = (n + MAX_FRAMES - 1) / MAX_FRAMES

        val frames = ArrayList<Bitmap>()
        val delays = ArrayList<Int>()
        var accum = 0
        var total = 0
        for (i in 0 until n) {
            ctl.check()
            ctl.report(i / n.toFloat())
            decoder.advance()
            val frame = decoder.nextFrame   // precisa decodificar todos (frames dependem dos anteriores)
            var d = decoder.getDelay(i)
            if (d <= 10) d = 100
            accum += d
            if (i % step == step - 1 || i == n - 1) {
                if (frame != null) {
                    if (total + accum > MAX_TOTAL_MS && frames.isNotEmpty()) break
                    frames.add(render(item, frame))
                    delays.add(accum)
                    total += accum
                }
                accum = 0
            }
        }
        if (frames.isEmpty()) throw IllegalArgumentException("Não consegui ler o GIF")
        return Media(frames, delays)
    }

    private fun videoMedia(ctx: Context, item: Item, ctl: Control): Media {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, item.uri)
            val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 3000L
            val total = minOf(durMs, 8000L)
            val stepMs = 100L // 10 quadros por segundo
            val frames = ArrayList<Bitmap>()
            val delays = ArrayList<Int>()
            var t = 0L
            // decodifica já no tamanho de que a figurinha precisa (muito mais rápido que o vídeo inteiro)
            val tw = (item.srcW * item.scale * item.sx).toInt().coerceIn(minOf(64, item.srcW), item.srcW)
            val th = (item.srcH * item.scale * item.sy).toInt().coerceIn(minOf(64, item.srcH), item.srcH)
            while (t < total && frames.size < MAX_FRAMES) {
                ctl.check()
                ctl.report(t / total.toFloat())
                val f = videoFrame(r, t * 1000, tw, th)
                if (f != null) {
                    frames.add(render(item, f))
                    delays.add(stepMs.toInt())
                }
                t += stepMs
            }
            if (frames.isEmpty()) throw IllegalArgumentException("Não consegui ler o vídeo")
            return Media(frames, delays)
        } finally {
            r.release()
        }
    }

    // ---------- prévia animada (editor / conversa) ----------

    private fun videoFrame(r: MediaMetadataRetriever, tUs: Long, w: Int, h: Int): Bitmap? =
        if (Build.VERSION.SDK_INT >= 27) {
            r.getScaledFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST, w, h)
        } else {
            r.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST)?.let {
                if (it.width > w) Bitmap.createScaledBitmap(it, w, h, true) else it
            }
        }

    /** Frames pequenos (até ~320 px) para animar a prévia. Retorna null se não houver animação. */
    fun loadPreview(ctx: Context, item: Item): Preview? = when (item.kind) {
        Item.GIF -> gifPreview(ctx, item)
        Item.VIDEO -> videoPreview(ctx, item)
        else -> null
    }

    private fun gifPreview(ctx: Context, item: Item): Preview? {
        val bytes = ctx.contentResolver.openInputStream(item.uri)?.use { it.readBytes() } ?: return null
        val sample = Integer.highestOneBit((maxOf(item.srcW, item.srcH) / PREVIEW_SIDE).coerceAtLeast(1))
        val decoder = gifDecoder(bytes, sample)
        val n = decoder.frameCount
        val step = (n + PREVIEW_FRAMES - 1) / PREVIEW_FRAMES
        val frames = ArrayList<Bitmap>()
        val delays = ArrayList<Int>()
        var accum = 0
        var total = 0
        for (i in 0 until n) {
            decoder.advance()
            val frame = decoder.nextFrame
            var d = decoder.getDelay(i)
            if (d <= 10) d = 100
            accum += d
            if (i % step == step - 1 || i == n - 1) {
                val copy = frame?.copy(Bitmap.Config.ARGB_8888, false)
                if (copy != null) {
                    if (total + accum > MAX_TOTAL_MS && frames.isNotEmpty()) break
                    frames.add(copy)
                    delays.add(accum)
                    total += accum
                }
                accum = 0
            }
        }
        return if (frames.size > 1) Preview(frames, delays.toIntArray()) else null
    }

    private fun videoPreview(ctx: Context, item: Item): Preview? {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, item.uri)
            val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 3000L
            val total = minOf(durMs, 8000L)
            val stepMs = maxOf(100L, total / PREVIEW_FRAMES)
            val s = PREVIEW_SIDE.toFloat() / maxOf(item.srcW, item.srcH)
            val w = (item.srcW * s).toInt().coerceIn(minOf(16, item.srcW), item.srcW)
            val h = (item.srcH * s).toInt().coerceIn(minOf(16, item.srcH), item.srcH)
            val frames = ArrayList<Bitmap>()
            val delays = ArrayList<Int>()
            var t = 0L
            while (t < total && frames.size < PREVIEW_FRAMES) {
                videoFrame(r, t * 1000, w, h)?.let {
                    frames.add(it)
                    delays.add(stepMs.toInt())
                }
                t += stepMs
            }
            return if (frames.size > 1) Preview(frames, delays.toIntArray()) else null
        } finally {
            r.release()
        }
    }

    // ---------- encoder / limites do WhatsApp ----------

    private fun subsample(media: Media, step: Int): Pair<List<Bitmap>, List<Int>> {
        if (step <= 1) return media.frames to media.delays
        val f = ArrayList<Bitmap>()
        val d = ArrayList<Int>()
        var i = 0
        while (i < media.frames.size) {
            var sum = 0
            for (k in i until minOf(i + step, media.frames.size)) sum += media.delays[k]
            f.add(media.frames[i]); d.add(sum)
            i += step
        }
        return f to d
    }

    /**
     * WebP final respeitando os limites do WhatsApp (100 KB estático, 500 KB animado).
     * Em vez de testar dezenas de combinações, usa o tamanho de cada tentativa para
     * decidir se baixa a qualidade ou tira quadros, então costuma acertar em 2-4 tentativas.
     */
    fun encode(media: Media, ctl: Control = Control()): ByteArray {
        val animated = media.animated
        val limit = if (animated) 490_000 else 98_000
        val method = if (animated) 3 else 4
        var step = 1
        var q = if (animated) 65 else 80

        for (attempt in 1..8) {
            ctl.check()
            ctl.report((attempt - 1) / 4f)
            val (bmps, dels) = subsample(media, step)
            val out = WebpEncoder.encode(bmps.toTypedArray(), dels.toIntArray(), q, false, method)
                ?: throw IllegalStateException("Falha ao gerar o WebP")
            if (out.size <= limit) return out

            val ratio = out.size.toFloat() / limit
            val canDropFrames = animated && bmps.size > 3 && step < 12
            val canLowerQuality = q > 5
            when {
                canDropFrames && (ratio > 1.8f || !canLowerQuality) ->
                    step = maxOf(step + 1, Math.ceil(step * ratio / 1.3).toInt()).coerceAtMost(12)
                canLowerQuality ->
                    q = maxOf(5, minOf(q - 8, q - (15 + 25 * (ratio - 1f)).toInt()))
                else -> break
            }
        }
        throw IllegalStateException("Arquivo grande demais para o limite do WhatsApp")
    }

    /** Figurinha em branco (transparente). No pacote animado precisa ter 2 frames. */
    fun blank(animated: Boolean): ByteArray {
        val a = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        if (!animated) return WebpEncoder.encode(arrayOf(a), intArrayOf(1000), 100, true)!!
        val b = a.copy(Bitmap.Config.ARGB_8888, true)
        b.setPixel(0, 0, Color.argb(8, 255, 255, 255)) // diferença mínima para não fundir os frames
        return WebpEncoder.encode(arrayOf(a, b), intArrayOf(500, 500), 100, true)!!
    }

    fun tray(frame: Bitmap): ByteArray {
        val s = Bitmap.createScaledBitmap(frame, 96, 96, true)
        val bos = ByteArrayOutputStream()
        s.compress(Bitmap.CompressFormat.PNG, 100, bos)
        return bos.toByteArray()
    }
}
