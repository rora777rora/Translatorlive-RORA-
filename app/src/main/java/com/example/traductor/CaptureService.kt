package com.example.traductor

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class CaptureService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("babelx", MODE_PRIVATE) }
    private val whisper = Whisper()
    private val queue = LinkedBlockingQueue<FloatArray>()
    private var projection: MediaProjection? = null
    private var overlay: Overlay? = null
    private var speaker: Speaker? = null
    private var translate: Translate? = null
    private var dst = "en"
    @Volatile private var ctx = 0L
    @Volatile private var maxSamples = Recorder.MAX_CHUNK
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
        val wantVoice = intent?.getBooleanExtra("tts", false) ?: false
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = mpm.getMediaProjection(code, data)
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, main)
        projection = proj

        running = true
        overlay = Overlay(this).also { it.create("Preparando…") }
        translate = Translate(dst) { msg -> show(msg) }
        if (wantVoice) speaker = Speaker(this, dst) { msg -> show(msg) }
        Thread { runPipeline(src, modelIdx) }.start()
        return START_NOT_STICKY
    }

    private fun show(text: String) {
        overlay?.show(text)
    }

    private fun buildNotification(text: String = "Toca para abrir y detener"): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("traductor", "Babelx", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, "traductor")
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

    private fun initialTier(): Int {
        val saved = prefs.getInt("tier", -1)
        if (saved in Models.tiers.indices) return saved
        val score = CpuInfo.score()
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

    private fun runPipeline(src: String, modelIdx: Int) {
        try {
            val auto = modelIdx == 0
            val tier = if (auto) initialTier() else -1
            val model = if (auto) {
                Models.tiers[tier]
            } else {
                Models.all[modelIdx.coerceIn(1, Models.all.lastIndex)]
            }
            val file = ModelStore.ensure(this, model, { running }, { msg -> show(msg) }) ?: return
            show("Cargando modelo de voz…")
            ctx = whisper.initContext(file.path)
            if (ctx == 0L) {
                show("No se pudo cargar el modelo. Prueba con otra calidad.")
                return
            }
            Thread { worker(src, auto, tier) }.start()
            show("Escuchando… reproduce el video")
            Recorder(projection!!, { running }, { maxSamples }) { chunk ->
                while (queue.size >= 3) queue.poll()
                queue.put(chunk)
            }.run()
        } catch (e: Exception) {
            show("Error: ${e.message}")
        }
    }

    private fun isNoise(t: String): Boolean =
        t.isBlank() ||
            (t.startsWith("[") && t.endsWith("]")) ||
            (t.startsWith("(") && t.endsWith(")")) ||
            t.none { it.isLetterOrDigit() }

    private fun worker(src: String, auto: Boolean, startTier: Int) {
        var tier = startTier
        val nCpu = Runtime.getRuntime().availableProcessors()
        val big = CpuInfo.bigCores()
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
                    val sec = audio.size / Recorder.RATE.toDouble()
                    chunks++
                    updateNotification(
                        String.format(Locale.US, "Último fragmento: %.1f s · %d hilos", dt / 1000.0, threads)
                    )

                    val isSlow = dt > 10000 || (dt / 1000.0 / sec > 1.0 && dt > 4000)
                    if (chunks > 1) slow = if (isSlow) slow + 1 else 0
                    if (auto && chunks == 3 && slow == 0) {
                        prefs.edit().putInt("tier", tier).apply()
                    }

                    val tab = s.indexOf('\t')
                    val text = if (tab >= 0) s.substring(tab + 1).trim() else ""
                    if (tab >= 0 && !isNoise(text)) {
                        val detected = s.substring(0, tab)
                        if (src == "auto") {
                            if (detectNow) {
                                if (locked == null) {
                                    if (detected == lastDetected) {
                                        locked = detected
                                        sinceDetect = 0
                                    }
                                    lastDetected = detected
                                } else {
                                    locked = detected
                                    sinceDetect = 0
                                }
                            } else {
                                sinceDetect++
                            }
                        }
                        val out = translate?.convert(text, detected) ?: text
                        val prefix = if (src == "auto") "(" + Languages.name(detected) + ") " else ""
                        show(prefix + out)
                        speaker?.say(out)
                    }

                    if (auto && slow >= 2) {
                        slow = 0
                        if (tier > 0) {
                            val m = Models.tiers[tier - 1]
                            show("Optimizando para tu teléfono: cambiando a un modelo más rápido…")
                            val f = ModelStore.ensure(this, m, { running }, { msg -> show(msg) })
                            if (f != null) {
                                val nc = whisper.initContext(f.path)
                                if (nc != 0L) {
                                    whisper.freeContext(ctx)
                                    ctx = nc
                                    tier -= 1
                                    prefs.edit().putInt("tier", tier).apply()
                                    queue.clear()
                                    chunks = 0
                                    show("Modelo optimizado: " + m.label)
                                }
                            }
                        } else if (maxSamples > Recorder.MIN_CHUNK) {
                            maxSamples = (maxSamples - Recorder.RATE * 3).coerceAtLeast(Recorder.MIN_CHUNK)
                        }
                    }
                } catch (e: Exception) {
                    show("Error: ${e.message}")
                }
            }
        } finally {
            whisper.freeContext(ctx)
            ctx = 0L
            translate?.close()
        }
    }

    override fun onDestroy() {
        running = false
        speaker?.close()
        try { projection?.stop() } catch (_: Exception) {}
        overlay?.remove()
        super.onDestroy()
    }
}
