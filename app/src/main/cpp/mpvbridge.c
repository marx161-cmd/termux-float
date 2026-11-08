/*
 * JNI bridge between Float (com.termux.window) and Termux's libmpv.
 * libmpv is dlopen()ed by absolute path at runtime, so the player always uses the phone's live
 * mpv + monster ffmpeg (Termux packages mpv 0.41.0-8, ffmpeg 9.1~git, termux-binder-pool).
 * One mpv instance per process. Events are pumped on a native thread into MpvBridge.onEventNative.
 */
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <android/log.h>
#include "mpv/client.h"

#define TAG "FloatPlayer"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static JavaVM *g_vm;
static jclass g_cls;            /* com.termux.window.mpv.MpvBridge */
static jmethodID g_on_event;    /* static void onEventNative(int id, String name, String value) */
static void *g_lib;
static mpv_handle *g_ctx;
static jobject g_surface;       /* global ref handed to mpv as wid */
static pthread_t g_thread;
static int g_thread_running;
static volatile int g_quitting;
static char g_err[512];
/* Handle lifetime: every API call holds the read lock (concurrent, never blocks other calls -> no deadlock with
 * hooks); destroy() takes the write lock AFTER the event thread is joined, so no call can hit a freed handle. */
static pthread_rwlock_t g_lock = PTHREAD_RWLOCK_INITIALIZER;
#define RD_OR(ret) pthread_rwlock_rdlock(&g_lock); if (!g_ctx) { pthread_rwlock_unlock(&g_lock); return ret; }
#define UNLOCK pthread_rwlock_unlock(&g_lock)

#define SYMS(X) X(mpv_create) X(mpv_initialize) X(mpv_terminate_destroy) X(mpv_set_option_string) \
    X(mpv_set_option) X(mpv_command) X(mpv_set_property_string) X(mpv_set_property) \
    X(mpv_get_property_string) X(mpv_free) X(mpv_observe_property) X(mpv_wait_event) \
    X(mpv_error_string) X(mpv_wakeup) X(mpv_hook_add) X(mpv_hook_continue) \
    X(mpv_command_async) X(mpv_set_property_async)
#define DECL(n) static __typeof__(n) *p_##n;
SYMS(DECL)

jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    JNIEnv *env;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass c = (*env)->FindClass(env, "com/termux/window/mpv/MpvBridge");
    if (!c) return JNI_ERR;
    g_cls = (*env)->NewGlobalRef(env, c);
    g_on_event = (*env)->GetStaticMethodID(env, g_cls, "onEventNative", "(ILjava/lang/String;Ljava/lang/String;)V");
    return JNI_VERSION_1_6;
}

static jstring jstr(JNIEnv *env, const char *s) { return s ? (*env)->NewStringUTF(env, s) : NULL; }

JNIEXPORT jstring JNICALL Java_com_termux_window_mpv_MpvBridge_lastError(JNIEnv *env, jclass c) {
    (void)c; return jstr(env, g_err);
}

JNIEXPORT jboolean JNICALL Java_com_termux_window_mpv_MpvBridge_load(JNIEnv *env, jclass c, jstring jpath) {
    (void)c;
    if (g_lib) return JNI_TRUE;
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    void *lib = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    if (!lib) {
        snprintf(g_err, sizeof g_err, "dlopen %s: %s", path, dlerror());
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        return JNI_FALSE;
    }
#define LOOK(n) p_##n = dlsym(lib, #n); if (!p_##n) { snprintf(g_err, sizeof g_err, "dlsym %s missing", #n); \
        dlclose(lib); (*env)->ReleaseStringUTFChars(env, jpath, path); return JNI_FALSE; }
    SYMS(LOOK)
    /* client API 2.x = the mpv this bridge was written against (hooks, wakeup); older/newer major = refuse */
    unsigned long (*api)(void) = dlsym(lib, "mpv_client_api_version");
    if (!api || (api() >> 16) != 2) {
        snprintf(g_err, sizeof g_err, "libmpv client API %lu.%lu, need 2.x", api ? api() >> 16 : 0, api ? api() & 0xffff : 0);
        dlclose(lib); (*env)->ReleaseStringUTFChars(env, jpath, path); return JNI_FALSE;
    }
    /* MediaCodec with a Surface (zero-copy) needs libavcodec to know the JavaVM. */
    char av[1024];
    snprintf(av, sizeof av, "%s", path);
    char *slash = strrchr(av, '/');
    if (slash) snprintf(slash + 1, sizeof av - (slash + 1 - av), "libavcodec.so.63");
    void *avc = dlopen(av, RTLD_NOW | RTLD_NOLOAD);
    int (*set_vm)(void *, void *) = avc ? dlsym(avc, "av_jni_set_java_vm") : NULL;
    if (set_vm) set_vm(g_vm, NULL); else LOGE("av_jni_set_java_vm not found (%s)", av);
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    g_lib = lib;
    LOGI("loaded libmpv");
    return JNI_TRUE;
}

static void *event_loop(void *arg) {
    (void)arg;
    JNIEnv *env;
    (*g_vm)->AttachCurrentThread(g_vm, &env, NULL);
    while (!g_quitting) {
        mpv_event *ev = p_mpv_wait_event(g_ctx, -1);
        if (ev->event_id == MPV_EVENT_NONE) continue;   /* mpv_wakeup() from destroy() lands here */
        const char *name = NULL, *val = NULL;
        char buf[64];
        if (ev->event_id == MPV_EVENT_HOOK) {           /* name = hook name, value = hook id */
            mpv_event_hook *h = ev->data;
            name = h->name;
            snprintf(buf, sizeof buf, "%llu", (unsigned long long)h->id);
            val = buf;
        } else if (ev->event_id == MPV_EVENT_PROPERTY_CHANGE) {
            mpv_event_property *p = ev->data;
            name = p->name;
            if (p->format == MPV_FORMAT_STRING && p->data) val = *(char **)p->data;
            else if (p->format == MPV_FORMAT_FLAG && p->data) val = *(int *)p->data ? "yes" : "no";
            else if (p->format == MPV_FORMAT_DOUBLE && p->data) { snprintf(buf, sizeof buf, "%f", *(double *)p->data); val = buf; }
        }
        jstring jn = jstr(env, name), jv = jstr(env, val);
        (*env)->CallStaticVoidMethod(env, g_cls, g_on_event, (jint)ev->event_id, jn, jv);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        if (jn) (*env)->DeleteLocalRef(env, jn);
        if (jv) (*env)->DeleteLocalRef(env, jv);
        if (ev->event_id == MPV_EVENT_SHUTDOWN) break;
    }
    (*g_vm)->DetachCurrentThread(g_vm);
    return NULL;
}

JNIEXPORT jboolean JNICALL Java_com_termux_window_mpv_MpvBridge_create(JNIEnv *env, jclass c) {
    (void)env; (void)c;
    pthread_rwlock_wrlock(&g_lock);
    if (g_lib && !g_ctx) g_ctx = p_mpv_create();
    jboolean ok = g_ctx != NULL;
    UNLOCK;
    return ok;
}

JNIEXPORT jint JNICALL Java_com_termux_window_mpv_MpvBridge_initialize(JNIEnv *env, jclass c) {
    (void)env; (void)c;
    RD_OR(MPV_ERROR_UNINITIALIZED)
    int r = p_mpv_initialize(g_ctx);
    UNLOCK;
    if (r >= 0 && !g_thread_running) {
        g_thread_running = 1;
        g_quitting = 0;
        pthread_create(&g_thread, NULL, event_loop, NULL);
    }
    return r;
}

JNIEXPORT void JNICALL Java_com_termux_window_mpv_MpvBridge_destroy(JNIEnv *env, jclass c) {
    (void)c;
    if (!g_ctx) return;
    /* Stop the event thread BEFORE destroying the handle it waits on (else it never wakes: hang). */
    if (g_thread_running) {
        g_quitting = 1;
        p_mpv_wakeup(g_ctx);
        pthread_join(g_thread, NULL);
        g_thread_running = 0;
    }
    pthread_rwlock_wrlock(&g_lock);            /* waits for in-flight calls; none can start after this */
    p_mpv_terminate_destroy(g_ctx);
    g_ctx = NULL;
    UNLOCK;
    if (g_surface) { (*env)->DeleteGlobalRef(env, g_surface); g_surface = NULL; }
}

JNIEXPORT jint JNICALL Java_com_termux_window_mpv_MpvBridge_setOptionString(JNIEnv *env, jclass c, jstring n, jstring v) {
    (void)c;
    RD_OR(MPV_ERROR_UNINITIALIZED)
    if (!n || !v) { UNLOCK; return MPV_ERROR_INVALID_PARAMETER; }
    const char *cn = (*env)->GetStringUTFChars(env, n, NULL), *cv = (*env)->GetStringUTFChars(env, v, NULL);
    int r = p_mpv_set_option_string(g_ctx, cn, cv);
    (*env)->ReleaseStringUTFChars(env, n, cn); (*env)->ReleaseStringUTFChars(env, v, cv);
    UNLOCK;
    return r;
}

JNIEXPORT jint JNICALL Java_com_termux_window_mpv_MpvBridge_setPropertyString(JNIEnv *env, jclass c, jstring n, jstring v) {
    (void)c;
    RD_OR(MPV_ERROR_UNINITIALIZED)
    const char *cn = (*env)->GetStringUTFChars(env, n, NULL), *cv = (*env)->GetStringUTFChars(env, v, NULL);
    int r = p_mpv_set_property_string(g_ctx, cn, cv);
    (*env)->ReleaseStringUTFChars(env, n, cn); (*env)->ReleaseStringUTFChars(env, v, cv);
    UNLOCK;
    return r;
}

JNIEXPORT jstring JNICALL Java_com_termux_window_mpv_MpvBridge_getPropertyString(JNIEnv *env, jclass c, jstring n) {
    (void)c;
    RD_OR(NULL)
    const char *cn = (*env)->GetStringUTFChars(env, n, NULL);
    char *v = p_mpv_get_property_string(g_ctx, cn);
    UNLOCK;
    (*env)->ReleaseStringUTFChars(env, n, cn);
    jstring r = jstr(env, v);
    if (v) p_mpv_free(v);
    return r;
}

/* Async variants for the UI thread: they queue the request and return at once (mpv copies the arguments), so a
 * busy mpv core (e.g. stuck in MediaCodec) can never freeze the UI. ANR 2026-11-08 (pinch + sync get_property). */
JNIEXPORT jint JNICALL Java_com_termux_window_mpv_MpvBridge_setPropertyAsync(JNIEnv *env, jclass c, jstring n, jstring v) {
    (void)c;
    RD_OR(MPV_ERROR_UNINITIALIZED)
    const char *cn = (*env)->GetStringUTFChars(env, n, NULL), *cv = (*env)->GetStringUTFChars(env, v, NULL);
    int r = p_mpv_set_property_async(g_ctx, 0, cn, MPV_FORMAT_STRING, &cv);
    (*env)->ReleaseStringUTFChars(env, n, cn); (*env)->ReleaseStringUTFChars(env, v, cv);
    UNLOCK;
    return r;
}

JNIEXPORT jint JNICALL Java_com_termux_window_mpv_MpvBridge_commandAsync(JNIEnv *env, jclass c, jobjectArray args) {
    (void)c;
    RD_OR(MPV_ERROR_UNINITIALIZED)
    jsize n = (*env)->GetArrayLength(env, args);
    if (n > 31) { UNLOCK; return MPV_ERROR_INVALID_PARAMETER; }
    const char *a[32]; jstring js[32];
    for (jsize i = 0; i < n; i++) {
        js[i] = (*env)->GetObjectArrayElement(env, args, i);
        a[i] = (*env)->GetStringUTFChars(env, js[i], NULL);
    }
    a[n] = NULL;
    int r = p_mpv_command_async(g_ctx, 0, a);
    for (jsize i = 0; i < n; i++) { (*env)->ReleaseStringUTFChars(env, js[i], a[i]); (*env)->DeleteLocalRef(env, js[i]); }
    UNLOCK;
    return r;
}

JNIEXPORT jint JNICALL Java_com_termux_window_mpv_MpvBridge_command(JNIEnv *env, jclass c, jobjectArray args) {
    (void)c;
    RD_OR(MPV_ERROR_UNINITIALIZED)
    jsize n = (*env)->GetArrayLength(env, args);
    if (n > 31) { UNLOCK; return MPV_ERROR_INVALID_PARAMETER; }
    const char *a[32]; jstring js[32];
    for (jsize i = 0; i < n; i++) {
        js[i] = (*env)->GetObjectArrayElement(env, args, i);
        a[i] = (*env)->GetStringUTFChars(env, js[i], NULL);
    }
    a[n] = NULL;
    int r = p_mpv_command(g_ctx, a);
    for (jsize i = 0; i < n; i++) { (*env)->ReleaseStringUTFChars(env, js[i], a[i]); (*env)->DeleteLocalRef(env, js[i]); }
    UNLOCK;
    return r;
}

JNIEXPORT jint JNICALL Java_com_termux_window_mpv_MpvBridge_observe(JNIEnv *env, jclass c, jstring n, jint fmt) {
    (void)c;
    RD_OR(MPV_ERROR_UNINITIALIZED)
    const char *cn = (*env)->GetStringUTFChars(env, n, NULL);
    int r = p_mpv_observe_property(g_ctx, 0, cn, (mpv_format)fmt);
    (*env)->ReleaseStringUTFChars(env, n, cn);
    UNLOCK;
    return r;
}

/* Hand mpv a Surface (wid = global ref). Caller restores vo afterwards if it was "null". */
JNIEXPORT jint JNICALL Java_com_termux_window_mpv_MpvBridge_setSurface(JNIEnv *env, jclass c, jobject surface) {
    (void)c;
    RD_OR(MPV_ERROR_UNINITIALIZED)
    jobject old = g_surface;
    g_surface = surface ? (*env)->NewGlobalRef(env, surface) : NULL;
    int64_t wid = (int64_t)(intptr_t)g_surface;
    int r = p_mpv_set_option(g_ctx, "wid", MPV_FORMAT_INT64, &wid);
    if (old) (*env)->DeleteGlobalRef(env, old);
    UNLOCK;
    return r;
}

JNIEXPORT jstring JNICALL Java_com_termux_window_mpv_MpvBridge_errorString(JNIEnv *env, jclass c, jint code) {
    (void)c;
    return jstr(env, p_mpv_error_string ? p_mpv_error_string(code) : "libmpv not loaded");
}

JNIEXPORT jint JNICALL Java_com_termux_window_mpv_MpvBridge_hookAdd(JNIEnv *env, jclass c, jstring n) {
    (void)c;
    RD_OR(MPV_ERROR_UNINITIALIZED)
    const char *cn = (*env)->GetStringUTFChars(env, n, NULL);
    int r = p_mpv_hook_add(g_ctx, 0, cn, 0);
    (*env)->ReleaseStringUTFChars(env, n, cn);
    UNLOCK;
    return r;
}

JNIEXPORT jint JNICALL Java_com_termux_window_mpv_MpvBridge_hookContinue(JNIEnv *env, jclass c, jlong id) {
    (void)env; (void)c;
    RD_OR(MPV_ERROR_UNINITIALIZED)
    int rr_ = p_mpv_hook_continue(g_ctx, (uint64_t)id);
    UNLOCK;
    return rr_;
}
