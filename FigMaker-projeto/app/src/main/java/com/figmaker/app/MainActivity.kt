package com.figmaker.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val items = ArrayList<Item>()
    private var cur = 0
    private var bgMode = 0
    private var loading = false       // abrindo arquivos escolhidos
    private var converting = false    // gerando o pacote (a edição continua liberada)
    @Volatile private var cancelFlag = false
    private val workExec = Executors.newSingleThreadExecutor()
    private val previewExec = Executors.newSingleThreadExecutor()
    private val loadExec = Executors.newSingleThreadExecutor()

    private lateinit var crop: CropView
    private lateinit var chat: ChatPreview
    private lateinit var counter: TextView
    private lateinit var status: TextView
    private lateinit var packsBox: LinearLayout
    private lateinit var createBtn: Button
    private lateinit var progress: ProgressBar
    private lateinit var nameEdit: EditText
    private lateinit var ownerEdit: EditText
    private lateinit var barW: SeekBar
    private lateinit var barH: SeekBar
    private lateinit var lblW: TextView
    private lateinit var lblH: TextView
    private lateinit var soundLbl: TextView
    private lateinit var videoSoundBtn: Button
    private lateinit var editSoundBtn: Button
    private lateinit var clearSoundBtn: Button
    private var soundTarget: Item? = null   // figurinha que está escolhendo o som
    private var player: MediaPlayer? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun btn(label: String, weight: Float = 0f, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        layoutParams = if (weight > 0f)
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
        else
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setOnClickListener { onClick() }
    }

    private fun field(hint: String, saved: String): EditText = EditText(this).apply {
        this.hint = hint
        setText(saved)
        setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        filters = arrayOf(InputFilter.LengthFilter(100))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun progressToMul(p: Int) = 0.25f + p / 100f
    private fun mulToProgress(m: Float) = ((m - 0.25f) * 100f).toInt().coerceIn(0, 275)

    private fun stretchRow(name: String, isWidth: Boolean): Triple<LinearLayout, SeekBar, TextView> {
        val r = row()
        val lbl = TextView(this).apply {
            text = "$name 100%"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(dp(110), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val bar = SeekBar(this).apply {
            max = 275
            progress = 75 // 100%
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val itm = current() ?: return
                    val m = progressToMul(p)
                    if (isWidth) itm.setStretch(m, itm.sy) else itm.setStretch(itm.sx, m)
                    syncStretch(false)
                    refresh()
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        r.addView(lbl)
        r.addView(bar)
        return Triple(r, bar, lbl)
    }

    /** Atualiza os sliders/rótulos de esticar conforme a figurinha atual. */
    private fun syncStretch(updateBars: Boolean) {
        val itm = items.getOrNull(cur)
        val mw = itm?.sx ?: 1f
        val mh = itm?.sy ?: 1f
        lblW.text = "Largura ${(mw * 100).toInt()}%"
        lblH.text = "Altura ${(mh * 100).toInt()}%"
        if (updateBars) {
            barW.progress = mulToProgress(mw)
            barH.progress = mulToProgress(mh)
        }
        barW.isEnabled = itm != null
        barH.isEnabled = itm != null
    }

    private fun row(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = dp(16)
        val side = minOf(resources.displayMetrics.widthPixels - 2 * pad, dp(420))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
        }

        root.addView(btn("Escolher imagens, GIFs ou vídeos") { pickFiles() })

        val nav = row()
        nav.addView(btn("◀", 0.6f) { move(-1) })
        counter = TextView(this).apply {
            gravity = Gravity.CENTER
            text = "Nenhum arquivo"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.6f)
        }
        nav.addView(counter)
        nav.addView(btn("▶", 0.6f) { move(1) })
        nav.addView(btn("Remover", 1.2f) { removeCurrent() })
        root.addView(nav)

        crop = CropView(this).apply {
            layoutParams = LinearLayout.LayoutParams(side, side).apply { topMargin = dp(8) }
            onChange = { chat.invalidate() }
        }
        root.addView(crop)

        root.addView(TextView(this).apply {
            text = "Arraste para mover · pince para dar zoom"
            gravity = Gravity.CENTER
            textSize = 12f
        })

        val tools = row()
        tools.addView(btn("Encaixar", 1f) { current()?.let { it.reset(false); syncStretch(true); refresh() } })
        tools.addView(btn("Preencher", 1f) { current()?.let { it.reset(true); syncStretch(true); refresh() } })
        tools.addView(btn("Esticar", 1f) { current()?.let { it.stretchToFill(); syncStretch(true); refresh() } })
        tools.addView(btn("Fundo", 1f) {
            bgMode = (bgMode + 1) % 3
            crop.bg = bgMode; chat.bg = bgMode
            refresh()
        })
        root.addView(tools)

        // sliders de esticar (largura / altura), 25% a 300%
        val (rowW, bw, lw) = stretchRow("Largura", true)
        val (rowH, bh, lh) = stretchRow("Altura", false)
        barW = bw; lblW = lw; barH = bh; lblH = lh
        root.addView(rowW)
        root.addView(rowH)

        // som opcional da figurinha atual
        soundLbl = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 12f
            setPadding(0, dp(8), 0, 0)
        }
        root.addView(soundLbl)
        val soundRow = row()
        soundRow.addView(btn("Escolher som", 1f) { pickSound() })
        videoSoundBtn = btn("Do vídeo", 1f) { current()?.let { loadSound(it, it.uri) } }
        editSoundBtn = btn("Ajustar", 0.9f) {
            current()?.let { itm -> itm.sound?.let { editSound(itm, it.source, it.settings) } }
        }
        clearSoundBtn = btn("Tirar", 0.8f) { current()?.let { setSound(it, null) } }
        soundRow.addView(videoSoundBtn)
        soundRow.addView(editSoundBtn)
        soundRow.addView(clearSoundBtn)
        root.addView(soundRow)
        syncSound()

        root.addView(TextView(this).apply {
            text = "Prévia na conversa (tamanho aproximado)"
            gravity = Gravity.CENTER
            textSize = 12f
            setPadding(0, dp(8), 0, dp(4))
        })
        chat = ChatPreview(this).apply { layoutParams = LinearLayout.LayoutParams(side, ViewGroup.LayoutParams.WRAP_CONTENT) }
        root.addView(chat)

        val prefs = getSharedPreferences("figmaker", MODE_PRIVATE)
        nameEdit = field("Nome do pacote (opcional)", prefs.getString("pack_name", "") ?: "")
        ownerEdit = field("Dono / autor (padrão: FigMaker)", prefs.getString("owner", "") ?: "")
        root.addView(nameEdit)
        root.addView(ownerEdit)

        createBtn = btn(CREATE_LABEL) { createPacks() }
        root.addView(createBtn)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(progress)

        status = TextView(this).apply {
            gravity = Gravity.CENTER
            text = "Escolha um ou mais arquivos"
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(status)

        packsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(packsBox)

        setContentView(ScrollView(this).apply { addView(root) })

        if (savedInstanceState == null) {
            val uris = ArrayList<Uri>()
            when (intent?.action) {
                Intent.ACTION_SEND ->
                    intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
                Intent.ACTION_SEND_MULTIPLE ->
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
            }
            if (uris.isNotEmpty()) loadUris(uris)
        }
    }

    private fun current(): Item? = items.getOrNull(cur)

    override fun onDestroy() {
        cancelFlag = true
        stopSound()
        workExec.shutdownNow()
        previewExec.shutdownNow()
        loadExec.shutdownNow()
        super.onDestroy()
    }

    /** Carrega a prévia animada só do item exibido; as dos outros são liberadas para poupar memória. */
    private fun ensurePreview(item: Item?) {
        items.forEach { if (it !== item) it.preview = null }
        if (item == null || item.kind == Item.STATIC || item.preview != null || item.previewLoading) return
        item.previewLoading = true
        try {
            previewExec.execute {
                try {
                    item.preview = Converter.loadPreview(this, item)
                } catch (e: Throwable) {
                    // sem prévia animada: continua mostrando o primeiro quadro
                } finally {
                    item.previewLoading = false
                }
                runOnUiThread {
                    if (items.getOrNull(cur) === item) refresh() else item.preview = null
                }
            }
        } catch (e: Exception) {
            item.previewLoading = false
        }
    }

    private fun refresh() {
        crop.invalidate()
        chat.invalidate()
    }

    private fun showCurrent() {
        val it = items.getOrNull(cur)
        crop.item = it
        chat.item = it
        counter.text = if (it == null) "Nenhum arquivo" else {
            val tipo = when (it.kind) { Item.GIF -> "GIF"; Item.VIDEO -> "vídeo"; else -> "imagem" }
            "${cur + 1}/${items.size} · $tipo"
        }
        syncStretch(true)
        syncSound()
        refresh()
        ensurePreview(it)
    }

    private fun move(delta: Int) {
        if (items.isEmpty()) return
        cur = (cur + delta + items.size) % items.size
        showCurrent()
    }

    private fun removeCurrent() {
        if (items.isEmpty()) return
        items.removeAt(cur)
        cur = cur.coerceIn(0, maxOf(items.size - 1, 0))
        showCurrent()
    }

    // ---------- som ----------

    private fun syncSound() {
        val itm = current()
        val s = itm?.sound
        soundLbl.text = if (s == null) "Sem som" else
            "Com som: ${"%.1f".format(s.durationMs / 1000f)} s · ${(s.opus.size + 1023) / 1024} KB"
        videoSoundBtn.isEnabled = itm?.kind == Item.VIDEO
        editSoundBtn.isEnabled = s != null
        clearSoundBtn.isEnabled = s != null
    }

    @Suppress("DEPRECATION")
    private fun pickSound() {
        soundTarget = current() ?: run {
            Toast.makeText(this, "Escolha um arquivo primeiro", Toast.LENGTH_SHORT).show()
            return
        }
        val i = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "video/*"))
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        startActivityForResult(Intent.createChooser(i, "Escolher som"), 101)
    }

    private fun loadSound(item: Item, uri: Uri) {
        status.text = "Preparando som..."
        loadExec.execute {
            try {
                val source = SoundConverter.load(this, uri)
                runOnUiThread {
                    if (!isFinishing) {
                        status.text = "Ajuste o som e toque em Salvar."
                        editSound(item, source, SoundConverter.defaults(source))
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread { status.text = "Não consegui usar esse som: ${e.message ?: e.javaClass.simpleName}" }
            }
        }
    }

    private fun setSound(item: Item, sound: Sound?) {
        stopSound()
        item.sound = sound
        syncSound()
        if (!converting) packsBox.removeAllViews()   // pacotes já criados não mudam
        status.text = (if (sound == null) "Som removido." else "Som adicionado.") +
            (if (converting) " Vale para o próximo pacote." else " Toque em Criar pacote.")
    }

    private fun editSound(item: Item, source: ShortArray, initial: SoundSettings) {
        val step = 100 // ms
        val total = source.size / 48 / step
        val maxClip = SoundConverter.MAX_CLIP_MS / step
        var start = initial.startMs / step
        var end = initial.endMs / step

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
        }
        fun slider(max: Int, value: Int, onChange: (Int, Boolean) -> Unit): Pair<TextView, SeekBar> {
            val label = TextView(this)
            val bar = SeekBar(this)
            bar.max = max
            bar.progress = value
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) = onChange(p, fromUser)
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
            box.addView(label)
            box.addView(bar)
            return label to bar
        }

        var startUi: Pair<TextView, SeekBar>? = null
        var endUi: Pair<TextView, SeekBar>? = null
        fun time(v: Int) = "%.1f s".format(v * step / 1000f)
        fun showTimes() {
            startUi?.first?.text = "Começa em ${time(start)}"
            endUi?.first?.text = "Termina em ${time(end)} (trecho de ${time(end - start)})"
        }
        startUi = slider(total - 1, start) { p, user ->
            if (user) {
                start = p
                end = end.coerceIn(start + 1, minOf(total, start + maxClip))
                endUi?.second?.progress = end
                showTimes()
            }
        }
        endUi = slider(total, end) { p, user ->
            if (user) {
                end = p.coerceAtLeast(1)
                start = start.coerceIn(maxOf(0, end - maxClip), end - 1)
                startUi?.second?.progress = start
                showTimes()
            }
        }
        showTimes()

        var volume = initial.volume
        var semitones = initial.semitones
        var volUi: Pair<TextView, SeekBar>? = null
        volUi = slider(200, volume) { p, _ -> volume = p; volUi?.first?.text = "Volume $p%" }
        volUi.first.text = "Volume $volume%"
        var pitchUi: Pair<TextView, SeekBar>? = null
        fun pitchText() = "Tom ${if (semitones > 0) "+" else ""}$semitones (- grave · + agudo)"
        pitchUi = slider(24, semitones + 12) { p, _ -> semitones = p - 12; pitchUi?.first?.text = pitchText() }
        pitchUi.first.text = pitchText()

        fun settings() = SoundSettings(start * step, end * step, volume, semitones)
        var open = true
        val listen = btn("Ouvir") {}
        listen.setOnClickListener {
            val set = settings()
            stopSound()
            listen.isEnabled = false
            loadExec.execute {
                val result = runCatching { SoundConverter.render(source, set) }
                runOnUiThread {
                    listen.isEnabled = true
                    if (open) result.fold({ playSound(it) }, { toast("Erro no som: ${it.message}") })
                }
            }
        }
        box.addView(listen)

        AlertDialog.Builder(this)
            .setTitle("Ajustar som")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Salvar") { _, _ ->
                val set = settings()
                status.text = "Preparando som..."
                loadExec.execute {
                    val result = runCatching { SoundConverter.render(source, set) }
                    runOnUiThread {
                        result.fold({ setSound(item, it) }, { status.text = "Erro no som: ${it.message}" })
                    }
                }
            }
            .setOnDismissListener { open = false; stopSound() }
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun playSound(s: Sound) {
        stopSound()
        try {
            val f = File(cacheDir, "preview.opus")
            f.writeBytes(s.opus)
            player = MediaPlayer().apply {
                setDataSource(f.absolutePath)
                prepare()
                start()
            }
        } catch (e: Exception) {
            toast("Não consegui tocar o som")
        }
    }

    private fun stopSound() {
        player?.release()
        player = null
    }

    private fun pickFiles() {
        if (loading) return
        val i = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        startActivityForResult(Intent.createChooser(i, "Escolher"), 100)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 100 && resultCode == RESULT_OK && data != null) {
            val uris = ArrayList<Uri>()
            val cd = data.clipData
            if (cd != null) {
                for (i in 0 until cd.itemCount) uris.add(cd.getItemAt(i).uri)
            } else {
                data.data?.let { uris.add(it) }
            }
            loadUris(uris)
        } else if (requestCode == 101 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            soundTarget?.let { loadSound(it, uri) }
        } else if (requestCode == 200 && resultCode == RESULT_CANCELED) {
            val err = data?.getStringExtra("validation_error")
            if (err != null) status.text = "WhatsApp recusou: $err"
        }
    }

    private fun loadUris(uris: List<Uri>) {
        if (loading) return
        loading = true
        status.text = "Carregando..."
        loadExec.execute {
            var fail = 0
            val added = ArrayList<Item>()
            uris.forEachIndexed { i, u ->
                if (items.size + added.size < 60) {
                    try { added.add(Converter.openItem(this, u)) } catch (e: Throwable) { fail++ }
                }
                runOnUiThread { status.text = "Carregando ${i + 1}/${uris.size}..." }
            }
            runOnUiThread {
                loading = false
                val first = items.size
                items.addAll(added)
                if (added.isNotEmpty()) cur = first
                if (!converting) packsBox.removeAllViews()
                showCurrent()
                if (!converting) {
                    status.text = if (fail > 0) "$fail arquivo(s) não puderam ser abertos"
                    else "${items.size} arquivo(s). Ajuste cada um e toque em Criar pacote."
                }
            }
        }
    }

    private fun finishConversion(message: String) {
        converting = false
        createBtn.text = CREATE_LABEL
        progress.visibility = View.GONE
        status.text = message
    }

    private fun createPacks() {
        if (converting) {            // o botão vira "Cancelar" durante a conversão
            cancelFlag = true
            status.text = "Cancelando..."
            return
        }
        if (items.isEmpty()) {
            Toast.makeText(this, "Escolha um arquivo primeiro", Toast.LENGTH_SHORT).show()
            return
        }
        val packName = nameEdit.text.toString().trim()
        val owner = ownerEdit.text.toString().trim()
        getSharedPreferences("figmaker", MODE_PRIVATE).edit()
            .putString("pack_name", packName).putString("owner", owner).apply()

        converting = true
        cancelFlag = false
        createBtn.text = "Cancelar conversão"
        progress.progress = 0
        progress.visibility = View.VISIBLE
        packsBox.removeAllViews()
        // cópia do enquadramento atual: dá para continuar editando/removendo enquanto converte
        val snapshot = items.map { it.snapshot() }
        val total = snapshot.size

        workExec.execute {
            try {
                val built = ArrayList<Built>()
                snapshot.forEachIndexed { idx, item ->
                    runOnUiThread {
                        status.text = "Convertendo ${idx + 1}/$total..." +
                            (if (item.kind == Item.VIDEO) " (vídeo demora mais)" else "")
                    }
                    val ctl = Control({ cancelFlag }) { f ->
                        val p = ((idx + f) / total * 1000).toInt()
                        runOnUiThread { progress.progress = p }
                    }
                    val media = Converter.buildMedia(this, item, ctl.sub(0f, 0.6f))
                    val webp = Converter.encode(media, ctl.sub(0.6f, 1f))
                    built.add(Built(webp, media.animated, Converter.tray(media.frames[0]), item.sound))
                    media.frames.forEach { it.recycle() }
                }
                val packs = StickerStore.createPacks(this, built, packName, owner)
                runOnUiThread {
                    finishConversion("Pronto! Toque para adicionar ao WhatsApp:")
                    for (p in packs) {
                        packsBox.addView(btn("Adicionar: ${p.name} (${p.count})") { addToWhatsApp(p.id, p.name) })
                    }
                }
            } catch (e: CancelledException) {
                runOnUiThread { finishConversion("Conversão cancelada.") }
            } catch (e: Throwable) {
                runOnUiThread { finishConversion("Erro: ${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    private fun addToWhatsApp(id: String, name: String) {
        val i = Intent("com.whatsapp.intent.action.ENABLE_STICKER_PACK").apply {
            putExtra("sticker_pack_id", id)
            putExtra("sticker_pack_authority", packageName + ".stickers")
            putExtra("sticker_pack_name", name)
        }
        try {
            startActivityForResult(i, 200)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "WhatsApp não encontrado", Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val CREATE_LABEL = "Criar pacote de figurinhas"
    }
}
