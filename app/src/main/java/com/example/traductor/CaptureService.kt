package com.example.traductor

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class CaptureService : Service() {

    companion object {
        private const val CHANNEL = "traductor"
        private const val RATE = 16000
        private const val MAX_SAMPLES = RATE * 15
        private const val MIN_SAMPLES = RATE / 2
        private const val SILENCE_FRAMES = 5
        private const val SPEECH_RMS = 0.012
    }

    private val main = Handler(Looper.getMainLooper())
    private val wm by lazy { getSystemService(WindowManager::class.java) }
    private var projection: MediaProjection? = null
    private var overlay: TextView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speak = false
    private var dst = "en"
    private val whisper = Whisper()
    @Volatile private var ctx = 0L
    private val translators = HashMap<String, Translator>()
    private val queue = LinkedBlockingQueue<FloatArray>()
    @Volatile private var running = false

    private val hideRunnable = Runnable {
        overlay?.visibility = View.INVISIBLE
        setTouchable(false)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        if (running) return START_NOT_STICKY

        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        val code = intent?.getIntExtra("code", 0) ?: 0
        val src = intent?.getStringExtra("src") ?: "auto"
        dst = intent?.getStringExtra("dst") ?: "en"
        val modelIdx = intent?.getIntExtra("model", 1) ?: 1
        speak = intent?.getBooleanExtra("tts", false) ?: false
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = mpm.getMediaProjection(code, data)
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, main)
        projection = proj

        running = true
        showOverlay("Preparando…")
        if (speak) initTts()
        val model = Models.all[modelIdx.coerceIn(0, Models.all.lastIndex)]
        Thread { runPipeline(src, model) }.start()
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Babelx", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Babelx activo")
            .setContentText("Toca para abrir y detener")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open)
            .build()
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                val r = tts?.setLanguage(Locale.forLanguageTag(dst))
                ttsReady = r != null &&
                    r != TextToSpeech.LANG_MISSING_DATA &&
                    r != TextToSpeech.LANG_NOT_SUPPORTED
                if (!ttsReady) show("No hay voz instalada para ese idioma (ajustes de Android > texto a voz)", 8000)
            }
        }
    }

    private fun speak(text: String) {
        if (ttsReady) tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "t" + System.nanoTime())
    }

    @SuppressLint("MissingPermission")
    private fun runPipeline(src: String, model: ModelOption) {
        var rec: AudioRecord? = null
        try {
            val file = ensureModel(model) ?: return
            show("Cargando modelo de voz…")
            ctx = whisper.initContext(file.path)
            if (ctx == 0L) {
                show("No se pudo cargar el modelo. Prueba con otra calidad.", 8000)
                return
            }
            Thread { worker(src) }.start()

            val config = AudioPlaybackCaptureConfiguration.Builder(projection!!)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            rec = AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(config)
                .setBufferSizeInBytes(minBuf * 4)
                .build()
            rec.startRecording()
            show("Escuchando… reproduce el video", 5000)

            val shorts = ShortArray(2048)
            val frame = FloatArray(2048)
            var prev = FloatArray(0)
            val acc = FloatArray(MAX_SAMPLES + 4096)
            var count = 0
            var silent = 0
            var speech = false
            while (running) {
                val n = rec.read(shorts, 0, shorts.size)
                if (n <= 0) continue
                var sum = 0.0
                for (i in 0 until n) {
                    val f = shorts[i] / 32768f
                    frame[i] = f
                    sum += (f * f).toDouble()
                }
                val loud = Math.sqrt(sum / n) > SPEECH_RMS
                if (loud) {
                    if (!speech) {
                        speech = true
                        System.arraycopy(prev, 0, acc, count, prev.size)
                        count += prev.size
                    }
                    silent = 0
                } else if (speech) {
                    silent++
                }
                if (speech) {
                    System.arraycopy(frame, 0, acc, count, n)
                    count += n
                }
                prev = frame.copyOf(n)
                if (speech && (silent >= SILENCE_FRAMES || count >= MAX_SAMPLES)) {
                    if (count >= MIN_SAMPLES) {
                        while (queue.size >= 3) queue.poll()
                        queue.put(acc.copyOf(count))
                    }
                    count = 0
                    speech = false
                    silent = 0
                }
            }
        } catch (e: Exception) {
            show("Error: ${e.message}", 8000)
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
        }
    }

    private fun worker(src: String) {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        try {
            while (running) {
                val audio = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                try {
                    val s = String(whisper.transcribe(ctx, audio, src, threads), Charsets.UTF_8)
                    val tab = s.indexOf('\t')
                    val text = if (tab >= 0) s.substring(tab + 1).trim() else ""
                    if (tab < 0 || isNoise(text)) continue
                    val detected = s.substring(0, tab)
                    val out = translate(text, detected)
                    val prefix = if (src == "auto") "(" + Languages.name(detected) + ") " else ""
                    showTranslation(prefix + out)
                    if (speak) speak(out)
                } catch (e: Exception) {
                    show("Error: ${e.message}", 8000)
                }
            }
        } finally {
            whisper.freeContext(ctx)
            ctx = 0L
            translators.values.forEach { try { it.close() } catch (_: Exception) {} }
        }
    }

    private fun isNoise(t: String): Boolean =
        t.isBlank() ||
            (t.startsWith("[") && t.endsWith("]")) ||
            (t.startsWith("(") && t.endsWith(")")) ||
            t.none { it.isLetterOrDigit() }

    private fun translate(text: String, detected: String): String {
        if (detected == dst) return text
        val from = TranslateLanguage.fromLanguageTag(detected) ?: return "[$detected] $text"
        val key = "$from>$dst"
        val first = !translators.containsKey(key)
        val tr = translators.getOrPut(key) {
            Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(from)
                    .setTargetLanguage(dst)
                    .build()
            )
        }
        if (first) show("Descargando traductor $from → $dst…")
        Tasks.await(tr.downloadModelIfNeeded(DownloadConditions.Builder().build()))
        return Tasks.await(tr.translate(text))
    }

    private fun ensureModel(m: ModelOption): File? {
        val dir = File(filesDir, "whisper").apply { mkdirs() }
        val f = File(dir, m.file)
        if (f.exists()) return f
        val part = File(dir, m.file + ".part")
        val conn = URL(m.url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20000
        conn.readTimeout = 30000
        conn.instanceFollowRedirects = true
        val total = conn.contentLengthLong
        var done = 0L
        var lastPct = -1
        conn.inputStream.use { input ->
            part.outputStream().use { out ->
                val b = ByteArray(65536)
                while (running) {
                    val r = input.read(b)
                    if (r < 0) break
                    out.write(b, 0, r)
                    done += r
                    if (total > 0) {
                        val pct = (done * 100 / total).toInt()
                        if (pct != lastPct) {
                            lastPct = pct
                            show("Descargando modelo de voz… $pct %")
                        }
                    }
                }
            }
        }
        if (!running) { part.delete(); return null }
        part.renameTo(f)
        return f
    }

    private fun showTranslation(text: String) {
        val ms = (3500L + text.length * 70L).coerceIn(4000L, 12000L)
        show(text, ms)
    }

    private fun show(text: String, hideAfterMs: Long = 0L) {
        main.post {
            val tv = overlay ?: return@post
            main.removeCallbacks(hideRunnable)
            tv.text = text
            tv.visibility = View.VISIBLE
            setTouchable(true)
            if (hideAfterMs > 0) main.postDelayed(hideRunnable, hideAfterMs)
        }
    }

    private fun setTouchable(on: Boolean) {
        val p = lp ?: return
        val v = overlay ?: return
        p.flags = if (on) {
            p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        try { wm.updateViewLayout(v, p) } catch (_: Exception) {}
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlay(initial: String) {
        val tv = TextView(this).apply {
            text = initial
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(190, 0, 0, 0))
            setPadding(28, 20, 28, 20)
            ellipsize = TextUtils.TruncateAt.END
        }
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        tv.maxLines = ((screenH / 4 - 40) / tv.lineHeight).coerceAtLeast(1)
        val width = (screenW * 0.92f).toInt()
        val params = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - width) / 2
            y = (screenH * 0.6f).toInt()
        }
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        tv.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = e.rawX
                    touchY = e.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (e.rawX - touchX).toInt()
                    params.y = startY + (e.rawY - touchY).toInt()
                    wm.updateViewLayout(tv, params)
                }
            }
            true
        }
        wm.addView(tv, params)
        overlay = tv
        lp = params
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacks(hideRunnable)
        tts?.stop()
        tts?.shutdown()
        try { projection?.stop() } catch (_: Exception) {}
        overlay?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        super.onDestroy()
    }
}
