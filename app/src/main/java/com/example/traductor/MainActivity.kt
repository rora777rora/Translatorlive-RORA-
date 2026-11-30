package com.example.traductor

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var srcSpinner: Spinner
    private lateinit var dstSpinner: Spinner
    private lateinit var modelSpinner: Spinner
    private lateinit var ttsBox: CheckBox
    private val reqPerms = 1
    private val reqProjection = 2

    private val navy = Color.parseColor("#FF0D2B5C")
    private val ink = Color.parseColor("#FF1B2A3A")

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val screenH = resources.displayMetrics.heightPixels
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

        val frame = FrameLayout(this)
        frame.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.bg_babel)
                scaleType = ImageView.ScaleType.CENTER_CROP
            },
            FrameLayout.LayoutParams(match, match)
        )

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(20))
        }

        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        hero.addView(TextView(this).apply {
            text = "Babelx"
            textSize = 34f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(navy)
            gravity = Gravity.CENTER
            setShadowLayer(8f, 0f, 2f, Color.WHITE)
        })
        hero.addView(TextView(this).apply {
            text = "be one again"
            textSize = 16f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC)
            setTextColor(navy)
            gravity = Gravity.CENTER
            setShadowLayer(8f, 0f, 2f, Color.WHITE)
        })
        content.addView(hero, LinearLayout.LayoutParams(match, (screenH * 0.46f).toInt()))

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.argb(225, 255, 255, 255))
                cornerRadius = dp(20).toFloat()
            }
        }

        card.addView(label("Idioma que se escucha:"))
        srcSpinner = spinner(listOf("Detección automática") + Languages.all.map { it.name })
        card.addView(srcSpinner)

        card.addView(label("Traducir a:"))
        dstSpinner = spinner(Languages.all.map { it.name })
        card.addView(dstSpinner)

        card.addView(label("Calidad del reconocimiento de voz:"))
        modelSpinner = spinner(Models.all.map { it.label })
        modelSpinner.setSelection(1)
        card.addView(modelSpinner)

        ttsBox = CheckBox(this).apply {
            text = "Leer la traducción en voz alta"
            setTextColor(ink)
        }
        card.addView(ttsBox)

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(Button(this).apply {
            text = "Iniciar"
            setOnClickListener { begin() }
        }, LinearLayout.LayoutParams(0, wrap, 1f))
        buttons.addView(Button(this).apply {
            text = "Detener"
            setOnClickListener {
                startService(Intent(this@MainActivity, CaptureService::class.java).setAction("STOP"))
            }
        }, LinearLayout.LayoutParams(0, wrap, 1f))
        card.addView(buttons)

        card.addView(TextView(this).apply {
            text = "La primera vez se descargan el modelo de voz y los paquetes de " +
                "traducción (varios cientos de MB). Usa wifi. Puedes arrastrar el " +
                "texto con el dedo para moverlo por la pantalla."
            textSize = 12f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(8), 0, 0)
        })
        content.addView(card)

        content.addView(TextView(this).apply {
            text = "RORA ENTERTAINMENT ©\npowered by Claude"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setShadowLayer(6f, 0f, 2f, Color.BLACK)
            setPadding(0, dp(16), 0, 0)
        })

        frame.addView(
            ScrollView(this).apply {
                addView(content)
                isFillViewport = true
            },
            FrameLayout.LayoutParams(match, match)
        )
        setContentView(frame)
    }

    private fun label(t: String) = TextView(this).apply {
        text = t
        textSize = 15f
        setTextColor(ink)
        setPadding(0, dp(10), 0, dp(2))
    }

    private fun spinner(items: List<String>) = Spinner(this).apply {
        adapter = ArrayAdapter(
            this@MainActivity,
            android.R.layout.simple_spinner_dropdown_item,
            items
        )
    }

    private fun begin() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Activa 'Mostrar sobre otras apps' y vuelve a pulsar Iniciar", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), reqPerms)
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), reqProjection)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == reqPerms && results.all { it == PackageManager.PERMISSION_GRANTED }) begin()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqProjection && resultCode == RESULT_OK && data != null) {
            val srcPos = srcSpinner.selectedItemPosition
            val src = if (srcPos == 0) "auto" else Languages.all[srcPos - 1].code
            val dst = Languages.all[dstSpinner.selectedItemPosition].code
            val i = Intent(this, CaptureService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
                .putExtra("src", src)
                .putExtra("dst", dst)
                .putExtra("model", modelSpinner.selectedItemPosition)
                .putExtra("tts", ttsBox.isChecked)
            startForegroundService(i)
        }
    }
}
