package com.example.traductor

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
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

object CpuInfo {
    fun freqs(): List<Long> {
        val n = Runtime.getRuntime().availableProcessors()
        return (0 until n).map { i ->
            try {
                File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
            } catch (e: Exception) {
                0L
            }
        }
    }

    fun bigCores(): List<Int> {
        val f = freqs()
        val max = f.maxOrNull() ?: 0L
        if (max <= 0L) return emptyList()
        return f.indices.filter { f[it] >= max * 0.85 }
    }

    fun score(): Double {
        val max = freqs().maxOrNull() ?: 0L
        val big = bigCores().size
        return if (max > 0L && big > 0) {
            big * (max / 1_000_000.0)
        } else {
            Runtime.getRuntime().availableProcessors().coerceAtMost(8).toDouble()
        }
    }
}

object ModelStore {
    fun ensure(
        context: Context,
        m: ModelOption,
        isRunning: () -> Boolean,
        progress: (String) -> Unit
    ): File? {
        val dir = File(context.filesDir, "whisper").apply { mkdirs() }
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
                while (isRunning()) {
                    val r = input.read(b)
                    if (r < 0) break
                    out.write(b, 0, r)
                    done += r
                    if (total > 0) {
                        val pct = (done * 100 / total).toInt()
                        if (pct != lastPct) {
                            lastPct = pct
                            progress("Descargando modelo de voz… $pct %")
                        }
                    }
                }
            }
        }
        if (!isRunning()) {
            part.delete()
            return null
        }
        part.renameTo(f)
        return f
    }
}

class Speaker(context: Context, private val lang: String, private val onProblem: (String) -> Unit) {
    private var tts: TextToSpeech? = null
    private var ready = false

    init {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                val r = tts?.setLanguage(Locale.forLanguageTag(lang))
                ready = r != null &&
                    r != TextToSpeech.LANG_MISSING_DATA &&
                    r != TextToSpeech.LANG_NOT_SUPPORTED
                if (!ready) {
                    onProblem("No hay voz instalada para ese idioma (ajustes de Android > texto a voz)")
                }
            }
        }
    }

    fun say(text: String) {
        if (ready) tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "t" + System.nanoTime())
    }

    fun close() {
        tts?.stop()
        tts?.shutdown()
    }
}

class Translate(private val dst: String, private val onStatus: (String) -> Unit) {
    private val translators = HashMap<String, Translator>()

    fun convert(text: String, detected: String): String {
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
        if (first) onStatus("Descargando traductor $from → $dst…")
        Tasks.await(tr.downloadModelIfNeeded(DownloadConditions.Builder().build()))
        return Tasks.await(tr.translate(text))
    }

    fun close() {
        translators.values.forEach { try { it.close() } catch (_: Exception) {} }
        translators.clear()
    }
}
