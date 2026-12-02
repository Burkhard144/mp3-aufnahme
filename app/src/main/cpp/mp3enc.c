/* JNI-Brücke zwischen der App (Kotlin, Objekt Mp3) und LAME */
#include <jni.h>
#include <stdint.h>
#include "lame.h"

#define FN(name) Java_de_burkhard_mp3aufnahme_Mp3_##name

JNIEXPORT jlong JNICALL FN(open)(JNIEnv *env, jobject thiz, jint rate, jint channels, jint kbps, jboolean mono) {
    lame_global_flags *g = lame_init();
    if (!g) return 0;
    lame_set_in_samplerate(g, rate);
    lame_set_out_samplerate(g, rate);
    lame_set_num_channels(g, channels);
    lame_set_mode(g, mono ? MONO : JOINT_STEREO);
    lame_set_VBR(g, vbr_off);
    lame_set_brate(g, kbps);
    lame_set_quality(g, 3);
    lame_set_bWriteVbrTag(g, 0);
    if (lame_init_params(g) < 0) { lame_close(g); return 0; }
    return (jlong)(intptr_t)g;
}

JNIEXPORT jint JNICALL FN(encode)(JNIEnv *env, jobject thiz, jlong h, jshortArray pcm, jint frames, jbyteArray out) {
    lame_global_flags *g = (lame_global_flags *)(intptr_t)h;
    if (!g) return -1;
    jshort *p = (*env)->GetShortArrayElements(env, pcm, NULL);
    jbyte *o = (*env)->GetByteArrayElements(env, out, NULL);
    int n = lame_encode_buffer_interleaved(g, (short *)p, frames, (unsigned char *)o, (*env)->GetArrayLength(env, out));
    (*env)->ReleaseShortArrayElements(env, pcm, p, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, out, o, 0);
    return n;
}

JNIEXPORT jint JNICALL FN(flush)(JNIEnv *env, jobject thiz, jlong h, jbyteArray out) {
    lame_global_flags *g = (lame_global_flags *)(intptr_t)h;
    if (!g) return -1;
    jbyte *o = (*env)->GetByteArrayElements(env, out, NULL);
    int n = lame_encode_flush(g, (unsigned char *)o, (*env)->GetArrayLength(env, out));
    (*env)->ReleaseByteArrayElements(env, out, o, 0);
    return n;
}

JNIEXPORT void JNICALL FN(close)(JNIEnv *env, jobject thiz, jlong h) {
    lame_global_flags *g = (lame_global_flags *)(intptr_t)h;
    if (g) lame_close(g);
}
