#include <jni.h>
#include <string>
#include "whisper.h"

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_example_traductor_Whisper_initContext(JNIEnv *env, jobject, jstring path) {
    const char *p = env->GetStringUTFChars(path, nullptr);
    whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = false;
    whisper_context *ctx = whisper_init_from_file_with_params(p, cp);
    env->ReleaseStringUTFChars(path, p);
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL
Java_com_example_traductor_Whisper_freeContext(JNIEnv *, jobject, jlong ptr) {
    if (ptr != 0) whisper_free(reinterpret_cast<whisper_context *>(ptr));
}

JNIEXPORT jbyteArray JNICALL
Java_com_example_traductor_Whisper_transcribe(JNIEnv *env, jobject, jlong ptr,
                                               jfloatArray audio, jstring lang, jint threads) {
    auto *ctx = reinterpret_cast<whisper_context *>(ptr);
    jfloat *data = env->GetFloatArrayElements(audio, nullptr);
    jsize n = env->GetArrayLength(audio);
    const char *l = env->GetStringUTFChars(lang, nullptr);

    whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.greedy.best_of = 1;
    p.temperature_inc = 0.0f;
    p.n_threads = threads > 4 ? 4 : threads;
    p.language = l;
    p.translate = false;
    p.no_context = true;
    p.print_progress = false;
    p.print_realtime = false;
    p.print_timestamps = false;
    p.print_special = false;

    std::string out;
    if (whisper_full(ctx, p, data, n) == 0) {
        int id = whisper_full_lang_id(ctx);
        out = std::string(whisper_lang_str(id)) + "\t";
        int segs = whisper_full_n_segments(ctx);
        for (int i = 0; i < segs; i++) {
            out += whisper_full_get_segment_text(ctx, i);
        }
    }

    env->ReleaseStringUTFChars(lang, l);
    env->ReleaseFloatArrayElements(audio, data, JNI_ABORT);

    jbyteArray res = env->NewByteArray(static_cast<jsize>(out.size()));
    env->SetByteArrayRegion(res, 0, static_cast<jsize>(out.size()),
                            reinterpret_cast<const jbyte *>(out.data()));
    return res;
}

}
