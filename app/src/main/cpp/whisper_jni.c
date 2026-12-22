#include <jni.h>
#include <string.h>
#include <stdlib.h>
#include <android/log.h>
#include "whisper.h"

#define TAG "tarjem"

JNIEXPORT jlong JNICALL
Java_com_khalid_tarjem_Whisper_init(JNIEnv *env, jclass cls, jstring path) {
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    struct whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = false;
    struct whisper_context *ctx = whisper_init_from_file_with_params(p, cp);
    (*env)->ReleaseStringUTFChars(env, path, p);
    return (jlong) ctx;
}

JNIEXPORT void JNICALL
Java_com_khalid_tarjem_Whisper_free(JNIEnv *env, jclass cls, jlong ctx) {
    if (ctx) whisper_free((struct whisper_context *) ctx);
}

/* Returns "lang\ttext" for one clip of 16 kHz mono float samples. */
JNIEXPORT jstring JNICALL
Java_com_khalid_tarjem_Whisper_transcribe(JNIEnv *env, jclass cls, jlong handle,
                                          jfloatArray audio, jint threads, jstring lang,
                                          jstring prompt) {
    struct whisper_context *ctx = (struct whisper_context *) handle;
    if (!ctx) return (*env)->NewStringUTF(env, "");
    const char *l = (*env)->GetStringUTFChars(env, lang, NULL);
    const char *pr = prompt ? (*env)->GetStringUTFChars(env, prompt, NULL) : NULL;

    struct whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.n_threads = threads;
    p.translate = false;
    p.language = l;                 /* "auto" or an ISO code */
    p.detect_language = false;
    p.no_context = true;
    p.single_segment = true;
    p.no_timestamps = true;
    p.print_progress = false;
    p.print_realtime = false;
    p.print_timestamps = false;
    p.print_special = false;
    p.suppress_blank = true;
    p.temperature_inc = 0.0f;       /* no slow fallback re-decoding: speed first */
    /* The previous sentence, so names and spelling stay the same across sentences. */
    p.initial_prompt = (pr && pr[0]) ? pr : NULL;

    jsize n = (*env)->GetArrayLength(env, audio);
    jfloat *samples = (*env)->GetFloatArrayElements(env, audio, NULL);
    int rc = whisper_full(ctx, p, samples, n);
    (*env)->ReleaseFloatArrayElements(env, audio, samples, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, lang, l);
    if (pr) (*env)->ReleaseStringUTFChars(env, prompt, pr);
    if (rc != 0) return (*env)->NewStringUTF(env, "");

    char buf[4096];
    int lid = whisper_full_lang_id(ctx);
    const char *ls = lid >= 0 ? whisper_lang_str(lid) : "";
    snprintf(buf, sizeof(buf), "%s\t", ls ? ls : "");
    int segs = whisper_full_n_segments(ctx);
    for (int i = 0; i < segs; i++) {
        const char *t = whisper_full_get_segment_text(ctx, i);
        if (t) strncat(buf, t, sizeof(buf) - strlen(buf) - 1);
    }
    return (*env)->NewStringUTF(env, buf);
}
