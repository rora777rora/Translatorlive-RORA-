package com.example.traductor

data class Lang(val code: String, val name: String)

data class ModelOption(val label: String, val file: String, val url: String)

object Languages {
    val all = listOf(
        Lang("en", "Inglés"),
        Lang("zh", "Chino"),
        Lang("hi", "Hindi"),
        Lang("es", "Español"),
        Lang("fr", "Francés"),
        Lang("ar", "Árabe"),
        Lang("bn", "Bengalí"),
        Lang("pt", "Portugués"),
        Lang("ru", "Ruso"),
        Lang("ur", "Urdu"),
        Lang("uk", "Ucraniano"),
        Lang("ja", "Japonés")
    )

    fun name(code: String): String = all.firstOrNull { it.code == code }?.name ?: code
}

object Models {
    private const val BASE_URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/"

    val all = listOf(
        ModelOption("Rápido (Base, ~140 MB)", "ggml-base.bin", BASE_URL + "ggml-base.bin"),
        ModelOption("Equilibrado (Small, ~470 MB)", "ggml-small.bin", BASE_URL + "ggml-small.bin"),
        ModelOption(
            "Máxima precisión (Large turbo, ~570 MB, lento)",
            "ggml-large-v3-turbo-q5_0.bin",
            BASE_URL + "ggml-large-v3-turbo-q5_0.bin"
        )
    )
}
