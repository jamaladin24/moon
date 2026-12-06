package com.jamal.translate

import android.annotation.SuppressLint
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

/** Plays a video with the original sound turned down and the translated subtitles read aloud by TTS. */
class DubActivity : AppCompatActivity() {
    data class Cue(val start: Long, val end: Long, val text: String)

    companion object {
        var srt: String = ""
        var videoUri: Uri? = null
        var youtubeLink: String? = null
        var langTag: String = "fa-IR"
        var geminiVoice = false
        var apiKey = ""
        var ttsModel = "gemini-2.5-flash-preview-tts"
        var voiceName = "Kore"

        /** Tolerant SRT parser: Persian/Arabic digits, missing hours, odd arrows, no blank lines. */
        fun parseSrt(raw: String): List<Cue> {
            val sb = StringBuilder()
            for (ch in raw) sb.append(when (ch) {
                in '\u06F0'..'\u06F9' -> '0' + (ch - '\u06F0')
                in '\u0660'..'\u0669' -> '0' + (ch - '\u0660')
                '\u066B', '\u060C' -> ','
                '\u200E', '\u200F', '\u202A', '\u202B', '\u202C', '\u202D', '\u202E', '\u2066', '\u2067', '\u2068', '\u2069', '\r' -> ' '
                else -> ch
            })
            val t = "(?:(\\d{1,2}):)?(\\d{1,2}):(\\d{1,2})(?:[,.:](\\d{1,3}))?"
            val re = Regex("$t\\s*(?:-->|->|→|–>|—>|-->|>)\\s*$t")
            fun ms(g: List<String>, o: Int): Long {
                val h = g[o].ifEmpty { "0" }.toLong(); val m = g[o + 1].toLong(); val sec = g[o + 2].toLong()
                val f = g[o + 3].ifEmpty { "0" }.padEnd(3, '0').take(3).toLong()
                return h * 3600000 + m * 60000 + sec * 1000 + f
            }
            val out = mutableListOf<Cue>()
            var start = -1L; var end = 0L; val text = StringBuilder()
            fun flush() { if (start >= 0 && text.isNotBlank()) out.add(Cue(start, end, text.toString().trim())); text.clear() }
            for (line in sb.lines()) {
                val l = line.trim()
                val m = re.find(l)
                if (m != null) { flush(); start = ms(m.groupValues, 1); end = ms(m.groupValues, 5); continue }
                if (l.isEmpty() || l.all { it.isDigit() } || l.startsWith("```")) continue
                if (start >= 0) text.append(l).append(' ')
            }
            flush()
            return out.sortedBy { it.start }
        }

        fun youtubeId(link: String) =
            Regex("(?:v=|youtu\\.be/|shorts/|embed/|live/)([A-Za-z0-9_-]{11})").find(link)?.groupValues?.get(1)
    }

    private val cues by lazy { parseSrt(srt) }
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var last = -1
    private var lastPos = 0L
    private var origVolume = 0.15f
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var subView: TextView
    private var videoView: VideoView? = null
    private var player: android.media.MediaPlayer? = null
    private var web: WebView? = null

    // Gemini voice: clips are fetched ahead of the playhead in a background thread
    private val clips = ConcurrentHashMap<Int, ShortArray>()
    private val failed = ConcurrentHashMap.newKeySet<Int>()
    @Volatile private var fetchFrom = 0
    @Volatile private var running = true
    private var track: AudioTrack? = null
    private var warned = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (cues.isEmpty()) { Toast.makeText(this, "زیرنویس معتبری پیدا نشد. ابتدای متن: " + srt.take(80), Toast.LENGTH_LONG).show(); finish(); return }

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }
        val frame = FrameLayout(this)
        root.addView(frame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val id = youtubeLink?.let { youtubeId(it) }
        if (id != null) {
            web = WebView(this).apply {
                settings.javaScriptEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                webChromeClient = WebChromeClient()
                loadDataWithBaseURL("https://www.youtube-nocookie.com", ytHtml(id), "text/html", "utf-8", null)
            }
            frame.addView(web, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        } else {
            val vv = VideoView(this)
            vv.setVideoURI(videoUri)
            vv.setMediaController(MediaController(this).also { it.setAnchorView(vv) })
            vv.setOnPreparedListener { mp -> player = mp; mp.setVolume(origVolume, origVolume); vv.start() }
            frame.addView(vv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
            videoView = vv
        }

        subView = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER
            setBackgroundColor(0x99000000.toInt()); setPadding(16, 8, 16, 8)
        }
        frame.addView(subView, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { bottomMargin = 120 })

        val bar = LinearLayout(this).apply { setPadding(24, 8, 24, 8); gravity = Gravity.CENTER_VERTICAL }
        bar.addView(TextView(this).apply { text = "صدای اصلی"; setTextColor(Color.WHITE) })
        val seek = SeekBar(this).apply { max = 100; progress = 15 }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) { origVolume = p / 100f; applyVolume() }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        bar.addView(seek, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(bar)
        setContentView(root)

        tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) {
                val r = tts?.setLanguage(Locale.forLanguageTag(langTag)) ?: -1
                ttsReady = true
                if (r < 0) Toast.makeText(this, "صدای این زبان روی گوشی نصب نیست؛ فقط زیرنویس نمایش داده می‌شود", Toast.LENGTH_LONG).show()
            }
        }
        if (geminiVoice) startFetcher()
        handler.post(tick)
    }

    private fun startFetcher() = Thread {
        while (running) {
            val i = (fetchFrom until minOf(cues.size, fetchFrom + 10)).firstOrNull { !clips.containsKey(it) && it !in failed }
            if (i == null) { Thread.sleep(300); continue }
            try {
                clips[i] = loadClip(cues[i].text)
            } catch (e: ApiException) {
                if (e.code == 429) Thread.sleep(15000)          // free quota limit: wait, then retry
                else { failed.add(i); warnOnce(e.message ?: "") }
            } catch (e: Exception) { failed.add(i) }
        }
    }.start()

    private fun warnOnce(msg: String) {
        if (warned) return; warned = true
        runOnUiThread { Toast.makeText(this, "صدای جمنای: $msg", Toast.LENGTH_LONG).show() }
    }

    private fun loadClip(text: String): ShortArray {
        val hash = MessageDigest.getInstance("MD5").digest("$ttsModel|$voiceName|$text".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val f = File(cacheDir, "tts_$hash.pcm")
        val bytes = if (f.exists()) f.readBytes() else Gemini.speak(apiKey, ttsModel, voiceName, text).also { f.writeBytes(it) }
        return ShortArray(bytes.size / 2) { ((bytes[it * 2].toInt() and 0xff) or (bytes[it * 2 + 1].toInt() shl 8)).toShort() }
    }

    private fun playPcm(pcm: ShortArray, slotMs: Long) {
        stopTrack()
        val clipMs = pcm.size * 1000L / 24000
        val speed = (clipMs.toFloat() / maxOf(slotMs, 500)).coerceIn(1.0f, 1.6f)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(pcm.size * 2).setTransferMode(AudioTrack.MODE_STATIC).build()
        t.write(pcm, 0, pcm.size)
        runCatching { t.playbackParams = PlaybackParams().setSpeed(speed) }
        t.play(); track = t
    }

    private fun stopTrack() { track?.run { runCatching { stop() }; release() }; track = null }
    private fun stopVoice() { tts?.stop(); stopTrack() }

    private fun ytHtml(id: String) = """
        <html><body style="margin:0;background:#000">
        <div id="p"></div>
        <script src="https://www.youtube.com/iframe_api"></script>
        <script>
          var player, t = 0;
          function onYouTubeIframeAPIReady() {
            player = new YT.Player('p', { width: '100%', height: '100%', videoId: '$id',
              playerVars: { playsinline: 1, autoplay: 1, rel: 0 },
              events: { onReady: function(e){ e.target.setVolume(${(origVolume * 100).toInt()}); e.target.playVideo(); } } });
            setInterval(function(){ if (player && player.getCurrentTime) t = player.getCurrentTime(); }, 100);
          }
        </script></body></html>""".trimIndent()

    private fun applyVolume() {
        player?.setVolume(origVolume, origVolume)
        web?.evaluateJavascript("if(player&&player.setVolume)player.setVolume(${(origVolume * 100).toInt()})", null)
    }

    private val tick = object : Runnable {
        override fun run() {
            val vv = videoView
            if (vv != null) { onPosition(vv.currentPosition.toLong(), vv.isPlaying) }
            else web?.evaluateJavascript("t") { v -> v.toDoubleOrNull()?.let { onPosition((it * 1000).toLong(), true) } }
            handler.postDelayed(this, 150)
        }
    }

    private fun onPosition(pos: Long, playing: Boolean) {
        if (pos < lastPos - 1500 || pos > lastPos + 3000) {          // user seeked: resync
            stopVoice(); last = cues.indexOfLast { it.start <= pos } - 1
        }
        lastPos = pos
        val cur = cues.indexOfLast { it.start <= pos }
        fetchFrom = maxOf(cur, 0)
        subView.text = if (cur >= 0 && pos <= cues[cur].end + 300) cues[cur].text else ""
        if (!playing) { stopVoice(); return }
        if (cur > last && cur >= 0) {
            last = cur
            val c = cues[cur]
            val clip = clips[cur]
            val slot = (if (cur + 1 < cues.size) cues[cur + 1].start else c.end) - pos
            if (geminiVoice && clip != null && pos < c.end) { tts?.stop(); playPcm(clip, slot) }
            else if (ttsReady && pos < c.end) {
                stopTrack()
                // speed up speech when the line is long for its time slot
                val secs = maxOf(0.8f, (c.end - c.start) / 1000f)
                tts?.setSpeechRate((c.text.length / (secs * 14f)).coerceIn(1.0f, 1.9f))
                tts?.speak(c.text, TextToSpeech.QUEUE_FLUSH, null, "c$cur")
            }
        }
    }

    override fun onPause() { super.onPause(); videoView?.pause(); web?.onPause(); stopVoice() }
    override fun onResume() { super.onResume(); web?.onResume() }
    override fun onDestroy() {
        running = false; handler.removeCallbacks(tick); stopTrack(); tts?.shutdown(); web?.destroy(); super.onDestroy()
    }
}
