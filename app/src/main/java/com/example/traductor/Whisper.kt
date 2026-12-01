package com.example.traductor

class Whisper {

    companion object {
        init {
            System.loadLibrary("whisper_jni")
        }
    }

    external fun initContext(path: String): Long
    external fun freeContext(ptr: Long)
    external fun setAffinity(mask: Long): Int
    external fun transcribe(ptr: Long, audio: FloatArray, lang: String, threads: Int): ByteArray
}
