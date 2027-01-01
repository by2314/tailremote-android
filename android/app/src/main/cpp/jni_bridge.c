#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <pthread.h>
#include <android/log.h>
#include "tailrtc.h"

#define TAG "TailRemoteJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

typedef struct {
    JavaVM *jvm;
    jobject cb;
    jmethodID on_keyframe;
    jmethodID on_input;
    jmethodID on_target_bitrate;
} jni_ctx_t;

static jni_ctx_t *g_ctx = NULL;
static pthread_mutex_t g_mutex = PTHREAD_MUTEX_INITIALIZER;

static JNIEnv *get_env(jni_ctx_t *ctx, int *attached) {
    JNIEnv *env = NULL;
    *attached = 0;
    if ((*ctx->jvm)->GetEnv(ctx->jvm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*ctx->jvm)->AttachCurrentThread(ctx->jvm, &env, NULL) != JNI_OK) return NULL;
        *attached = 1;
    }
    return env;
}

static void on_request_keyframe(void *user_data) {
    jni_ctx_t *ctx = (jni_ctx_t *)user_data;
    pthread_mutex_lock(&g_mutex);
    if (!ctx || ctx != g_ctx || !ctx->cb || !ctx->on_keyframe) {
        pthread_mutex_unlock(&g_mutex);
        return;
    }
    int attached = 0;
    JNIEnv *env = get_env(ctx, &attached);
    if (!env) { pthread_mutex_unlock(&g_mutex); return; }
    (*env)->CallVoidMethod(env, ctx->cb, ctx->on_keyframe);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (attached) (*ctx->jvm)->DetachCurrentThread(ctx->jvm);
    pthread_mutex_unlock(&g_mutex);
}

static void on_datachannel_message(void *user_data, const uint8_t *data, size_t len) {
    jni_ctx_t *ctx = (jni_ctx_t *)user_data;
    pthread_mutex_lock(&g_mutex);
    if (!ctx || ctx != g_ctx || !ctx->cb || !ctx->on_input || !data || len == 0) {
        pthread_mutex_unlock(&g_mutex);
        return;
    }
    int attached = 0;
    JNIEnv *env = get_env(ctx, &attached);
    if (!env) { pthread_mutex_unlock(&g_mutex); return; }
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (arr) {
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)data);
        (*env)->CallVoidMethod(env, ctx->cb, ctx->on_input, arr);
        (*env)->DeleteLocalRef(env, arr);
    }
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (attached) (*ctx->jvm)->DetachCurrentThread(ctx->jvm);
    pthread_mutex_unlock(&g_mutex);
}

static void on_target_bitrate(void *user_data, uint32_t bitrate_bps) {
    jni_ctx_t *ctx = (jni_ctx_t *)user_data;
    pthread_mutex_lock(&g_mutex);
    if (!ctx || ctx != g_ctx || !ctx->cb || !ctx->on_target_bitrate) {
        pthread_mutex_unlock(&g_mutex);
        return;
    }
    int attached = 0;
    JNIEnv *env = get_env(ctx, &attached);
    if (!env) { pthread_mutex_unlock(&g_mutex); return; }
    (*env)->CallVoidMethod(env, ctx->cb, ctx->on_target_bitrate, (jint)bitrate_bps);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (attached) (*ctx->jvm)->DetachCurrentThread(ctx->jvm);
    pthread_mutex_unlock(&g_mutex);
}

JNIEXPORT jlong JNICALL
Java_com_by2314_tailremote_NativeBridge_nativeCreate(JNIEnv *env, jclass clazz, jobject callback) {
    (void)clazz;
    pthread_mutex_lock(&g_mutex);
    jni_ctx_t *prev = g_ctx;
    g_ctx = NULL;
    pthread_mutex_unlock(&g_mutex);
    if (prev) {
        if (prev->cb) (*env)->DeleteGlobalRef(env, prev->cb);
        free(prev);
    }

    jni_ctx_t *ctx = (jni_ctx_t *)calloc(1, sizeof(jni_ctx_t));
    if (!ctx) return 0;
    (*env)->GetJavaVM(env, &ctx->jvm);
    ctx->cb = (*env)->NewGlobalRef(env, callback);
    jclass cls = (*env)->GetObjectClass(env, callback);
    ctx->on_keyframe = (*env)->GetMethodID(env, cls, "onRequestKeyframe", "()V");
    ctx->on_input = (*env)->GetMethodID(env, cls, "onInputData", "([B)V");
    ctx->on_target_bitrate = (*env)->GetMethodID(env, cls, "onTargetBitrate", "(I)V");
    (*env)->DeleteLocalRef(env, cls);
    if (!ctx->on_keyframe || !ctx->on_input || !ctx->on_target_bitrate || (*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        if (ctx->cb) (*env)->DeleteGlobalRef(env, ctx->cb);
        free(ctx);
        return 0;
    }

    tailrtc_config_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.user_data = ctx;
    cfg.on_request_keyframe = on_request_keyframe;
    cfg.on_datachannel_message = on_datachannel_message;
    cfg.on_target_bitrate = on_target_bitrate;
    cfg.max_bitrate_bps = 30000000;
    cfg.min_bitrate_bps = 300000;
    cfg.tailscale_only = 0;
    tailrtc_t *rtc = tailrtc_create(&cfg);
    if (!rtc) {
        (*env)->DeleteGlobalRef(env, ctx->cb);
        free(ctx);
        return 0;
    }
    pthread_mutex_lock(&g_mutex);
    g_ctx = ctx;
    pthread_mutex_unlock(&g_mutex);
    LOGI("tailrtc session created");
    return (jlong)(intptr_t)rtc;
}

JNIEXPORT void JNICALL
Java_com_by2314_tailremote_NativeBridge_nativeDestroy(JNIEnv *env, jclass clazz, jlong ptr) {
    (void)clazz;
    if (!ptr) return;
    /* Stop and join the I/O thread BEFORE touching g_ctx so in-flight callbacks finish. */
    tailrtc_destroy((tailrtc_t *)(intptr_t)ptr);
    pthread_mutex_lock(&g_mutex);
    jni_ctx_t *ctx = g_ctx;
    g_ctx = NULL;
    pthread_mutex_unlock(&g_mutex);
    if (ctx) {
        if (ctx->cb) (*env)->DeleteGlobalRef(env, ctx->cb);
        free(ctx);
    }
}

JNIEXPORT jstring JNICALL
Java_com_by2314_tailremote_NativeBridge_nativeHandleOffer(JNIEnv *env, jclass clazz, jlong ptr, jstring offerSdp, jobjectArray hostIps) {
    (void)clazz;
    if (!ptr || !offerSdp) return NULL;
    const char *sdp = (*env)->GetStringUTFChars(env, offerSdp, NULL);
    jsize n = hostIps ? (*env)->GetArrayLength(env, hostIps) : 0;
    if (n <= 0) {
        if (sdp) (*env)->ReleaseStringUTFChars(env, offerSdp, sdp);
        return NULL;
    }
    const char **ips = (const char **)calloc((size_t)n, sizeof(char *));
    jstring *jstrs = (jstring *)calloc((size_t)n, sizeof(jstring));
    for (jsize i = 0; i < n; i++) {
        jstrs[i] = (jstring)(*env)->GetObjectArrayElement(env, hostIps, i);
        if (jstrs[i]) ips[i] = (*env)->GetStringUTFChars(env, jstrs[i], NULL);
    }
    char answer[16384];
    memset(answer, 0, sizeof(answer));
    int rc = tailrtc_handle_offer((tailrtc_t *)(intptr_t)ptr, sdp, ips, (size_t)n, answer, sizeof(answer));
    for (jsize i = 0; i < n; i++) {
        if (jstrs[i] && ips[i]) (*env)->ReleaseStringUTFChars(env, jstrs[i], ips[i]);
        if (jstrs[i]) (*env)->DeleteLocalRef(env, jstrs[i]);
    }
    free(ips);
    free(jstrs);
    (*env)->ReleaseStringUTFChars(env, offerSdp, sdp);
    if (rc != 0) {
        LOGE("tailrtc_handle_offer failed: %d", rc);
        return NULL;
    }
    return (*env)->NewStringUTF(env, answer);
}

JNIEXPORT void JNICALL
Java_com_by2314_tailremote_NativeBridge_nativeSetPreferredCodec(JNIEnv *env, jclass clazz, jlong ptr, jstring codec) {
    (void)clazz;
    if (!ptr) return;
    const char *c = codec ? (*env)->GetStringUTFChars(env, codec, NULL) : NULL;
    tailrtc_set_preferred_codec((tailrtc_t *)(intptr_t)ptr, c);
    if (c) (*env)->ReleaseStringUTFChars(env, codec, c);
}

JNIEXPORT void JNICALL
Java_com_by2314_tailremote_NativeBridge_nativeSetBitrateLimits(JNIEnv *env, jclass clazz, jlong ptr, jint minBps, jint maxBps) {
    (void)clazz;
    if (!ptr) return;
    tailrtc_set_bitrate_limits((tailrtc_t *)(intptr_t)ptr, (uint32_t)minBps, (uint32_t)maxBps);
}

JNIEXPORT jint JNICALL
Java_com_by2314_tailremote_NativeBridge_nativeSendVideoFrame(JNIEnv *env, jclass clazz, jlong ptr,
        jbyteArray data, jint len, jboolean isKeyframe, jlong ptsNs, jint codec,
        jbyteArray vps, jbyteArray sps, jbyteArray pps) {
    (void)clazz;
    if (!ptr || !data || len <= 0) return -1;
    jbyte *buf = (*env)->GetByteArrayElements(env, data, NULL);
    if (!buf) return -1;

    jbyte *vb = NULL, *sb = NULL, *pb = NULL;
    jsize vlen = 0, slen = 0, plen = 0;
    if (isKeyframe) {
        if (vps) { vb = (*env)->GetByteArrayElements(env, vps, NULL); vlen = (*env)->GetArrayLength(env, vps); }
        if (sps) { sb = (*env)->GetByteArrayElements(env, sps, NULL); slen = (*env)->GetArrayLength(env, sps); }
        if (pps) { pb = (*env)->GetByteArrayElements(env, pps, NULL); plen = (*env)->GetArrayLength(env, pps); }
    }

    tailrtc_video_frame_t f;
    memset(&f, 0, sizeof(f));
    f.codec = codec == 1 ? TAILRTC_CODEC_H265 : TAILRTC_CODEC_H264;
    f.data = (const uint8_t *)buf;
    f.len = (size_t)len;
    f.is_avcc = 1;
    f.rtp_timestamp_90khz = (uint32_t)(((uint64_t)ptsNs * 9ULL) / 100000ULL);
    f.is_keyframe = isKeyframe ? 1 : 0;
    f.vps = (const uint8_t *)vb; f.vps_len = vb ? (size_t)vlen : 0;
    f.sps = (const uint8_t *)sb; f.sps_len = sb ? (size_t)slen : 0;
    f.pps = (const uint8_t *)pb; f.pps_len = pb ? (size_t)plen : 0;

    int rc = tailrtc_send_video_frame_ex((tailrtc_t *)(intptr_t)ptr, &f);

    (*env)->ReleaseByteArrayElements(env, data, buf, JNI_ABORT);
    if (vb && vps) (*env)->ReleaseByteArrayElements(env, vps, vb, JNI_ABORT);
    if (sb && sps) (*env)->ReleaseByteArrayElements(env, sps, sb, JNI_ABORT);
    if (pb && pps) (*env)->ReleaseByteArrayElements(env, pps, pb, JNI_ABORT);
    return rc;
}

JNIEXPORT jint JNICALL
Java_com_by2314_tailremote_NativeBridge_nativeGetNegotiatedCodec(JNIEnv *env, jclass clazz, jlong ptr) {
    (void)env; (void)clazz;
    if (!ptr) return 0;
    tailrtc_stats_t s;
    memset(&s, 0, sizeof(s));
    tailrtc_get_stats((tailrtc_t *)(intptr_t)ptr, &s);
    return (jint)s.negotiated_codec;
}

JNIEXPORT jobjectArray JNICALL
Java_com_by2314_tailremote_NativeBridge_nativeGetStats(JNIEnv *env, jclass clazz, jlong ptr) {
    (void)clazz;
    tailrtc_stats_t s;
    memset(&s, 0, sizeof(s));
    if (ptr) tailrtc_get_stats((tailrtc_t *)(intptr_t)ptr, &s);
    jclass strCls = (*env)->FindClass(env, "java/lang/String");
    jobjectArray arr = (*env)->NewObjectArray(env, 5, strCls, NULL);
    char b[64];
    snprintf(b, sizeof(b), "%d", s.connected); (*env)->SetObjectArrayElement(env, arr, 0, (*env)->NewStringUTF(env, b));
    snprintf(b, sizeof(b), "%.1f", s.rtt_ms); (*env)->SetObjectArrayElement(env, arr, 1, (*env)->NewStringUTF(env, b));
    snprintf(b, sizeof(b), "%u", s.target_bitrate_bps); (*env)->SetObjectArrayElement(env, arr, 2, (*env)->NewStringUTF(env, b));
    snprintf(b, sizeof(b), "%llu", (unsigned long long)s.frames_sent); (*env)->SetObjectArrayElement(env, arr, 3, (*env)->NewStringUTF(env, b));
    snprintf(b, sizeof(b), "%d", s.datachannel_open); (*env)->SetObjectArrayElement(env, arr, 4, (*env)->NewStringUTF(env, b));
    return arr;
}