package com.example.traductor

import android.annotation.SuppressLint
import android.app.ActivityManager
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
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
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
        private const val MAX_CHUNK = RATE * 12
        private const val MIN_CHUNK = RATE * 6
        private const val MIN_SAMPLES = RATE / 2
        private const val SILENCE_FRAMES = 4
        private const val SPEECH_RMS = 0.012
    }

    private val main = Handler(Looper.getMainLooper())
    private val wm by lazy { getSystemService(WindowManager::class.java) }
    private val prefs by lazy { getSharedPreferences("babelx", MODE_PRIVATE) }
    private var projection: MediaProjection? = null
    private var overlay: TextView? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speak = false
    private var dst = "en"
    private val whisper = Whisper()
    @Volatile private var ctx = 0L
    @Volatile private var maxSamples = MAX_CHUNK
    private val translators = HashMap<String, Translator>()
    private val queue = LinkedBlockingQueue<FloatArray>()
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        if (running) return START_NOT_STICKY

        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        val code = intent?.getIntExtra("code", 0) ?: 0
        val src = intent?.getStringExtra("src") ?: "auto"
        dst = intent?.getStringExtra("dst") ?: "en"
        val modelIdx = intent?.getIntExtra("model", 0) ?: 0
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
        Thread { runPipeline(src, modelIdx) }.start()
        return START_NOT_STICKY
    }

    private fun buildNotification(text: String = "Toca para abrir y detener"): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Babelx", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Babelx activo")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            getSystemService(NotificationManager::class.java).notify(1, buildNotification(text))
        } catch (_: Exception) {}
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
                if (!ttsReady) show("No hay voz instalada para ese idioma (ajustes de Android > texto a voz)")
            }
        }
    }

    private fun speak(text: String) {
        if (ttsReady) tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "t" + System.nanoTime())
    }

    // ---------- Deteccion del procesador ----------

    private fun cpuFreqs(): List<Long> {
        val n = Runtime.getRuntime().availableProcessors()
        return (0 until n).map { i ->
            try {
                File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
            } catch (e: Exception) {
                0L
            }
        }
    }

    private fun bigCores(): List<Int> {
        val f = cpuFreqs()
        val max = f.maxOrNull() ?: 0L
        if (max <= 0L) return emptyList()
        return f.indices.filter { f[it] >= max * 0.85 }
    }

    private fun cpuScore(): Double {
        val max = cpuFreqs().maxOrNull() ?: 0L
        val big = bigCores().size
        return if (max > 0L && big > 0) {
            big * (max / 1_000_000.0)
        } else {
            Runtime.getRuntime().availableProcessors().coerceAtMost(8).toDouble()
        }
    }

    private fun initialTier(): Int {
        val saved = prefs.getInt("tier", -1)
        if (saved in Models.tiers.indices) return saved
        val score = cpuScore()
        var t = when {
            score >= 12.0 -> 2
            score >= 6.0 -> 1
            else -> 0
        }
        val mi = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(mi)
        if (mi.totalMem < 4L * 1024 * 1024 * 1024 && t > 1) t = 1
        return t
    }

    // ---------- Captura de audio ----------

    @SuppressLint("MissingPermission")
    private fun runPipeline(src: String, modelIdx: Int) {
        var rec: AudioRecord? = null
        try {
            val auto = modelIdx == 0
            val tier = if (auto) initialTier() else -1
            val model = if (auto) {
                Models.tiers[tier]
            } else {
                Models.all[modelIdx.coerceIn(1, Models.all.lastIndex)]
            }
            val file = ensureModel(model) ?: return
            show("Cargando modelo de voz…")
            ctx = whisper.initContext(file.path)
            if (ctx == 0L) {
                show("No se pudo cargar el modelo. Prueba con otra calidad.")
                return
            }
            Thread { worker(src, auto, tier) }.start()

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
            show("Escuchando… reproduce el video")

            val shorts = ShortArray(2048)
            val frame = FloatArray(2048)
            var prev = FloatArray(0)
            val acc = FloatArray(MAX_CHUNK + 8192)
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
                if (speech && (silent >= SILENCE_FRAMES || count >= maxSamples)) {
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
            show("Error: ${e.message}")
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
        }
    }

    // ---------- Reconocimiento y traduccion ----------

    private fun worker(src: String, auto: Boolean, startTier: Int) {
        var tier = startTier
        val nCpu = Runtime.getRuntime().availableProcessors()
        val big = bigCores()
        val threads = if (big.size >= 2) big.size.coerceAtMost(6) else (nCpu / 2).coerceIn(2, 4)

        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (_: Exception) {}
        if (big.size in 2 until nCpu) {
            var mask = 0L
            for (c in big) if (c < 63) mask = mask or (1L shl c)
            try { whisper.setAffinity(mask) } catch (_: Throwable) {}
        }

        var locked: String? = null
        var lastDetected = ""
        var sinceDetect = 0
        var slow = 0
        var chunks = 0

        try {
            while (running) {
                val audio = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                try {
                    val detectNow = src == "auto" && (locked == null || sinceDetect >= 8)
                    val useLang = if (src != "auto") src else if (detectNow) "auto" else locked!!

                    val t0 = SystemClock.elapsedRealtime()
                    val s = String(whisper.transcribe(ctx, audio, useLang, threads), Charsets.UTF_8)
                    val dt = SystemClock.elapsedRealtime() - t0
                    val sec = audio.size / RATE.toDouble()
                    chunks++
                    updateNotification(
                        String.format(Locale.US, "Último fragmento: %.1f s · %d hilos", dt / 1000.0, threads)
                    )
