package com.jamal.translate

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {
    // name shown, name for Gemini, speech/TTS locale tag
    private val langs = listOf(
        Triple("فارسی", "Persian", "fa-IR"),
        Triple("کوردی (سۆرانی)", "Central Kurdish (Sorani, Arabic script)", "ckb-IQ"),
        Triple("کوردی (کرمانجی)", "Northern Kurdish (Kurmanji, Latin script)", "kmr-TR"),
        Triple("English", "English", "en-US"),
        Triple("العربية", "Arabic", "ar-IQ"),
        Triple("Türkçe", "Turkish", "tr-TR"),
        Triple("Deutsch", "German", "de-DE"),
        Triple("Français", "French", "fr-FR"),
        Triple("Русский", "Russian", "ru-RU"),
    )
    private lateinit var src: Spinner; private lateinit var dst: Spinner
    private lateinit var input: EditText; private lateinit var output: TextView
    private lateinit var progress: ProgressBar; private lateinit var preview: ImageView
    private var imageB64: String? = null
    private var camUri: Uri? = null
    private var tts: TextToSpeech? = null
    private lateinit var status: TextView; private lateinit var saveSrt: Button; private lateinit var dub: Button
    private var subVideo: Uri? = null; private var subLink: String? = null
    private val pickVideo = registerForActivityResult(ActivityResultContracts.GetContent()) { it?.let(::subtitleFile) }
    private val createSrt = registerForActivityResult(ActivityResultContracts.CreateDocument("application/x-subrip")) { u ->
        u ?: return@registerForActivityResult
        contentResolver.openOutputStream(u)?.use { it.write(output.text.toString().toByteArray()) }
        toast("فایل SRT ذخیره شد")
    }
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { it?.let(::useImage) }
    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok -> if (ok) camUri?.let(::useImage) }
    private val speech = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let {
            input.setText(it); translate()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        src = findViewById(R.id.src); dst = findViewById(R.id.dst)
        input = findViewById(R.id.input); output = findViewById(R.id.output)
        progress = findViewById(R.id.progress); preview = findViewById(R.id.preview)
        status = findViewById(R.id.status); saveSrt = findViewById(R.id.saveSrt); dub = findViewById(R.id.dub)
        dub.setOnClickListener {
            DubActivity.srt = output.text.toString()
            DubActivity.videoUri = subVideo; DubActivity.youtubeLink = subLink
            DubActivity.langTag = langs[dst.selectedItemPosition].third
            DubActivity.geminiVoice = prefs.getBoolean("gvoice", true)
            DubActivity.apiKey = apiKey()
            DubActivity.ttsModel = prefs.getString("ttsModel", DubActivity.ttsModel) ?: DubActivity.ttsModel
            DubActivity.voiceName = prefs.getString("voice", "Kore") ?: "Kore"
            startActivity(Intent(this, DubActivity::class.java).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }

        val names = langs.map { it.first }
        src.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("تشخیص خودکار") + names)
        dst.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        src.setSelection(prefs.getInt("src", 0)); dst.setSelection(prefs.getInt("dst", 0))

        findViewById<Button>(R.id.translate).setOnClickListener { translate() }
        findViewById<Button>(R.id.swap).setOnClickListener {
            val s = src.selectedItemPosition
            if (s > 0) { src.setSelection(dst.selectedItemPosition + 1); dst.setSelection(s - 1) }
            if (output.text.isNotEmpty()) { input.setText(output.text); output.text = "" }
        }
        findViewById<Button>(R.id.clear).setOnClickListener { input.setText(""); output.text = ""; clearImage() }
        findViewById<Button>(R.id.gallery).setOnClickListener { pickImage.launch("image/*") }
        findViewById<Button>(R.id.cam).setOnClickListener {
            val f = File(cacheDir, "photo.jpg")
            camUri = FileProvider.getUriForFile(this, "com.jamal.translate.files", f)
            takePhoto.launch(camUri)
        }
        findViewById<Button>(R.id.mic).setOnClickListener {
            val tag = if (src.selectedItemPosition > 0) langs[src.selectedItemPosition - 1].third else Locale.getDefault().toLanguageTag()
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
            runCatching { speech.launch(i) }.onFailure { toast("تشخیص گفتار روی این گوشی در دسترس نیست") }
        }
        findViewById<Button>(R.id.copy).setOnClickListener {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("t", output.text))
            toast("کپی شد")
        }
        findViewById<Button>(R.id.share).setOnClickListener {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, output.text.toString()), null))
        }
        findViewById<Button>(R.id.speak).setOnClickListener { speak() }
        saveSrt.setOnClickListener { createSrt.launch("subtitle.srt") }
        findViewById<Button>(R.id.subFile).setOnClickListener { pickVideo.launch("video/*") }
        findViewById<Button>(R.id.subLink).setOnClickListener {
            val t = input.text.toString().trim()
            if (t.startsWith("http")) subtitleLink(t) else {
                val e = EditText(this).apply { hint = "https://youtube.com/…" }
                AlertDialog.Builder(this).setTitle("لینک ویدیو (یوتیوب)").setView(e)
                    .setPositiveButton("ساخت زیرنویس") { _, _ -> subtitleLink(e.text.toString().trim()) }
                    .setNegativeButton("لغو", null).show()
            }
        }

        handleIncoming(intent)
        if (apiKey().isBlank()) showSettings()
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleIncoming(intent) }

    private fun handleIncoming(i: Intent?) {
        i ?: return
        when (i.action) {
            Intent.ACTION_PROCESS_TEXT -> i.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.let { input.setText(it); translate() }
            Intent.ACTION_SEND -> {
                if (i.type?.startsWith("image/") == true) {
                    @Suppress("DEPRECATION")
                    val u: Uri? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                                  else i.getParcelableExtra(Intent.EXTRA_STREAM)
                    u?.let(::useImage)
                } else if (i.type?.startsWith("video/") == true) {
                    @Suppress("DEPRECATION")
                    val u: Uri? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                                  else i.getParcelableExtra(Intent.EXTRA_STREAM)
                    u?.let(::subtitleFile)
                } else i.getStringExtra(Intent.EXTRA_TEXT)?.let { t ->
                    val link = Regex("https?://\\S*(youtube\\.com|youtu\\.be)\\S*").find(t)?.value
                    if (link != null) subtitleLink(link) else { input.setText(t); translate() }
                }
            }
        }
    }

    private fun useImage(uri: Uri) {
        val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return toast("تصویر خوانده نشد")
        val scale = minOf(1f, 1600f / maxOf(bmp.width, bmp.height))
        val small = Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
        val bos = ByteArrayOutputStream(); small.compress(Bitmap.CompressFormat.JPEG, 85, bos)
        imageB64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        preview.setImageBitmap(small); preview.visibility = View.VISIBLE
        translate()
    }

    private fun subtitlePrompt(): String {
        val target = langs[dst.selectedItemPosition].second
        return "Watch this video and create subtitles for all spoken dialogue, translated into $target. " +
            "Output ONLY a valid SRT file: numbered cues, timestamps in HH:MM:SS,mmm --> HH:MM:SS,mmm format " +
            "matching when each line is spoken, short readable lines (max 2 lines per cue, about 1-6 seconds each). " +
            "Always write timestamps with Western digits 0-9 (never Persian or Arabic digits), even when the text is in Persian or Arabic. " +
            "No markdown, no code fences, no comments."
    }

    private fun cleanSrt(s: String) = s.removePrefix("```srt").removePrefix("```").removeSuffix("```").trim()

    private fun runSubtitle(job: ((String) -> Unit) -> String) {
        val key = apiKey(); if (key.isBlank()) return showSettings()
        prefs.edit().putInt("dst", dst.selectedItemPosition).apply()
        progress.visibility = View.VISIBLE; status.visibility = View.VISIBLE
        status.text = "در حال آماده‌سازی…"; output.text = ""; saveSrt.visibility = View.GONE; dub.visibility = View.GONE
        Thread {
            val res = runCatching { job { msg -> runOnUiThread { status.text = msg } } }
            runOnUiThread {
                progress.visibility = View.GONE; status.visibility = View.GONE
                res.onSuccess { output.text = cleanSrt(it); saveSrt.visibility = View.VISIBLE; dub.visibility = View.VISIBLE }
                   .onFailure { output.text = "⚠️ ${it.message}" }
            }
        }.start()
    }

    private fun subtitleLink(link: String) {
        if (!link.startsWith("http")) return toast("لینک معتبر نیست")
        subLink = link; subVideo = null
        runSubtitle { p ->
            p("جمنای در حال دیدن ویدیو و ساخت زیرنویس است…")
            Gemini.generateWithFile(apiKey(), model(), subtitlePrompt(), link, null)
        }
    }

    private fun subtitleFile(uri: Uri) {
        val mime = contentResolver.getType(uri) ?: "video/mp4"
        val size = contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        if (size <= 0) return toast("حجم فایل مشخص نیست")
        if (size > 2_000_000_000L) return toast("حجم ویدیو باید کمتر از ۲ گیگابایت باشد")
        subVideo = uri; subLink = null
        runSubtitle { p ->
            val fileUri = Gemini.uploadFile(apiKey(), contentResolver, uri, mime, size, p)
            p("جمنای در حال ساخت زیرنویس است…")
            Gemini.generateWithFile(apiKey(), model(), subtitlePrompt(), fileUri, mime)
        }
    }

    private fun clearImage() { imageB64 = null; preview.visibility = View.GONE }

    private fun translate() {
        val key = apiKey()
        if (key.isBlank()) return showSettings()
        val text = input.text.toString().trim()
        val img = imageB64
        if (text.isEmpty() && img == null) return toast("متن یا تصویری وارد کنید")
        prefs.edit().putInt("src", src.selectedItemPosition).putInt("dst", dst.selectedItemPosition).apply()

        val target = langs[dst.selectedItemPosition].second
        val from = if (src.selectedItemPosition == 0) "the source language (detect it automatically)"
                   else langs[src.selectedItemPosition - 1].second
        val prompt = buildString {
            append("You are a professional translator. Translate from $from into $target. ")
            append("Keep the meaning, tone and formatting. Output ONLY the translation, with no notes or explanations.\n")
            if (img != null) append("Read all the text visible in the attached image and translate it. ")
            if (text.isNotEmpty()) append("\nText:\n$text")
        }
        progress.visibility = View.VISIBLE; output.text = ""
        Thread {
            val res = runCatching { Gemini.generate(key, model(), prompt, img) }
            runOnUiThread {
                progress.visibility = View.GONE
                res.onSuccess { output.text = it }.onFailure { output.text = "⚠️ ${it.message}" }
            }
        }.start()
    }

    private fun speak() {
        val t = output.text.toString(); if (t.isBlank()) return
        val loc = Locale.forLanguageTag(langs[dst.selectedItemPosition].third)
        if (tts == null) tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) sayWith(loc, t) else toast("موتور گفتار در دسترس نیست")
        } else sayWith(loc, t)
    }

    private fun sayWith(loc: Locale, t: String) {
        val r = tts?.setLanguage(loc) ?: return
        if (r < 0) toast("این زبان در موتور گفتار گوشی نصب نیست")
        else tts?.speak(t, TextToSpeech.QUEUE_FLUSH, null, "u")
    }

    private fun apiKey() = prefs.getString("key", "") ?: ""
    private fun model() = prefs.getString("model", "gemini-3.5-flash-lite") ?: "gemini-3.5-flash-lite"

    private fun showSettings() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 16, 48, 0) }
        val k = EditText(this).apply { hint = "Gemini API key"; setText(apiKey()) }
        val m = EditText(this).apply { hint = "مدل (مثلاً gemini-3.5-flash-lite)"; setText(model()) }
        val gv = CheckBox(this).apply { text = "صدای جمنای برای دوبله"; isChecked = prefs.getBoolean("gvoice", true) }
        val tm = EditText(this).apply { hint = "مدل صدا (TTS)"; setText(prefs.getString("ttsModel", DubActivity.ttsModel)) }
        val vn = EditText(this).apply { hint = "نام صدا (Kore, Puck, Charon, Aoede…)"; setText(prefs.getString("voice", "Kore")) }
        box.addView(k); box.addView(m); box.addView(gv); box.addView(tm); box.addView(vn)
        AlertDialog.Builder(this).setTitle("تنظیمات")
            .setMessage("کلید را از aistudio.google.com/apikey بگیرید")
            .setView(box)
            .setPositiveButton("ذخیره") { _, _ ->
                prefs.edit().putString("key", k.text.toString().trim())
                    .putString("model", m.text.toString().trim().ifEmpty { "gemini-3.5-flash-lite" })
                    .putBoolean("gvoice", gv.isChecked)
                    .putString("ttsModel", tm.text.toString().trim().ifEmpty { DubActivity.ttsModel })
                    .putString("voice", vn.text.toString().trim().ifEmpty { "Kore" }).apply()
            }
            .setNegativeButton("لغو", null).show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean { menu.add(0, 1, 0, "تنظیمات"); return true }
    override fun onOptionsItemSelected(item: MenuItem) =
        if (item.itemId == 1) { showSettings(); true } else super.onOptionsItemSelected(item)

    override fun onDestroy() { tts?.shutdown(); super.onDestroy() }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
