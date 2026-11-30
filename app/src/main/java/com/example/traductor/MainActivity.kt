package com.example.traductor

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        root.addView(label("Idioma que se escucha:"))
        srcSpinner = spinner(listOf("Detección automática") + Languages.all.map { it.name })
        root.addView(srcSpinner)

        root.addView(label("Traducir a:"))
        dstSpinner = spinner(Languages.all.map { it.name })
        root.addView(dstSpinner)

        root.addView(label("Calidad del reconocimiento de voz:"))
        modelSpinner = spinner(Models.all.map { it.label })
        modelSpinner.setSelection(1)
        root.addView(modelSpinner)

        ttsBox = CheckBox(this).apply { text = "Leer la traducción en voz alta" }
        root.addView(ttsBox)

        root.addView(Button(this).apply {
            text = "Iniciar"
            setOnClickListener { begin() }
        })
        root.addView(Button(this).apply {
            text = "Detener"
            setOnClickListener {
                startService(Intent(this@MainActivity, CaptureService::class.java).setAction("STOP"))
            }
        })
        root.addView(TextView(this).apply {
            text = "La primera vez se descargan el modelo de voz y el traductor " +
                "(varios cientos de MB). Usa wifi. Puedes arrastrar el texto " +
                "con el dedo para moverlo por la pantalla."
        })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun label(t: String) = TextView(this).apply {
        text = t
        textSize = 16f
        setPadding(0, 24, 0, 4)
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
