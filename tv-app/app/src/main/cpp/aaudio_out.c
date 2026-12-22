// 原生 AAudio 输出：48000 Hz / 立体声 / PCM_I16 / LOW_LATENCY，阻塞式写入。
// 每条流由 Java 侧持有的句柄（jlong）标识，没有全局流：旧的输出线程与新线程各管各的句柄，不会互相关掉对方的流。
// 约定：同一个句柄只被拥有它的那条线程使用（open / write / stats / close 都在那条线程里）。
#include <jni.h>
#include <aaudio/AAudio.h>
#include <dlfcn.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <time.h>
#include <android/log.h>

#define TAG "aaudio_out"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

// AAudioStream_isMMapUsed 是 API 27 的符号，minSdk=26，故用 dlsym 取；取不到则报"未知"。
typedef bool (*IsMMapFn)(AAudioStream *);
static IsMMapFn g_isMMap = NULL;
static volatile int g_isMMapResolved = 0;

static void resolveIsMMap(void) {
    if (g_isMMapResolved) return;
    void *h = dlopen("libaaudio.so", RTLD_NOW);
    if (h) g_isMMap = (IsMMapFn) dlsym(h, "AAudioStream_isMMapUsed");
    g_isMMapResolved = 1;
    LOGI("AAudioStream_isMMapUsed %s", g_isMMap ? "可用" : "取不到");
}

static int64_t nowNs(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

#define S(h) ((AAudioStream *) (intptr_t) (h))

// 打开并启动流。返回句柄（指针；64 位上带标记位，当有符号数可能为负），失败返回 AAudio 错误码（-900 附近）。Java 侧用 AAudioOut.isError 区分。
JNIEXPORT jlong JNICALL
Java_com_kalaktv_tv_mic_AAudioOut_nativeOpen(JNIEnv *env, jobject thiz, jint sampleRate, jint channels) {
    (void) env; (void) thiz;
    resolveIsMMap();
    AAudioStreamBuilder *b = NULL;
    aaudio_result_t r = AAudio_createStreamBuilder(&b);
    if (r != AAUDIO_OK) return r;
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setSampleRate(b, sampleRate);
    AAudioStreamBuilder_setChannelCount(b, channels);
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    // setUsage 是 API 28 的符号（minSdk=26），用 dlsym 取；取不到则用系统默认 usage（本来就是 MEDIA）。
    {
        typedef void (*SetUsageFn)(AAudioStreamBuilder *, aaudio_usage_t);
        void *h = dlopen("libaaudio.so", RTLD_NOW);
        SetUsageFn f = h ? (SetUsageFn) dlsym(h, "AAudioStreamBuilder_setUsage") : NULL;
        if (f) f(b, AAUDIO_USAGE_MEDIA);
    }
    AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_EXCLUSIVE); // 不支持时系统自动退回 SHARED
    AAudioStream *s = NULL;
    r = AAudioStreamBuilder_openStream(b, &s);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK) return r;
    int32_t burst = AAudioStream_getFramesPerBurst(s);
    AAudioStream_setBufferSizeInFrames(s, burst * 2);
    r = AAudioStream_requestStart(s);
    if (r != AAUDIO_OK) { AAudioStream_close(s); return r; }
    LOGI("opened: rate=%d ch=%d burst=%d cap=%d share=%d mmap=%d",
         AAudioStream_getSampleRate(s), AAudioStream_getChannelCount(s), burst,
         AAudioStream_getBufferCapacityInFrames(s), AAudioStream_getSharingMode(s),
         g_isMMap ? (int) g_isMMap(s) : -1);
    return (jlong) (intptr_t) s;
}

JNIEXPORT jint JNICALL
Java_com_kalaktv_tv_mic_AAudioOut_nativeFramesPerBurst(JNIEnv *env, jobject thiz, jlong h) {
    (void) env; (void) thiz;
    return h ? AAudioStream_getFramesPerBurst(S(h)) : 0;
}

// 阻塞写 interleaved int16。返回写入帧数（0 = 超时），负数 = 错误码。
JNIEXPORT jint JNICALL
Java_com_kalaktv_tv_mic_AAudioOut_nativeWrite(JNIEnv *env, jobject thiz, jlong h, jshortArray buf, jint frames, jint timeoutMs) {
    (void) thiz;
    if (!h) return AAUDIO_ERROR_INVALID_STATE;
    jshort *p = (*env)->GetShortArrayElements(env, buf, NULL);
    if (!p) return AAUDIO_ERROR_NO_MEMORY;
    aaudio_result_t r = AAudioStream_write(S(h), p, frames, (int64_t) timeoutMs * 1000000LL);
    (*env)->ReleaseShortArrayElements(env, buf, p, JNI_ABORT);
    return r;
}

// 统计，按下标：
// 0 isMMapUsed(1/0/-1未知) 1 sharingMode(0=EXCLUSIVE 1=SHARED) 2 实际采样率 3 声道数 4 framesPerBurst
// 5 bufferSize 6 capacity 7 xrunCount(-1 取不到) 8 已写未播 ms(-1 取不到)
#define STAT_N 9
JNIEXPORT jdoubleArray JNICALL
Java_com_kalaktv_tv_mic_AAudioOut_nativeStats(JNIEnv *env, jobject thiz, jlong h) {
    (void) thiz;
    jdouble v[STAT_N] = {-1, -1, -1, -1, -1, -1, -1, -1, -1};
    AAudioStream *s = h ? S(h) : NULL;
    if (s) {
        v[0] = g_isMMap ? (g_isMMap(s) ? 1 : 0) : -1;
        v[1] = AAudioStream_getSharingMode(s) == AAUDIO_SHARING_MODE_EXCLUSIVE ? 0 : 1;
        v[2] = AAudioStream_getSampleRate(s);
        v[3] = AAudioStream_getChannelCount(s);
        v[4] = AAudioStream_getFramesPerBurst(s);
        v[5] = AAudioStream_getBufferSizeInFrames(s);
        v[6] = AAudioStream_getBufferCapacityInFrames(s);
        int32_t x = AAudioStream_getXRunCount(s);
        v[7] = x >= 0 ? x : -1;
        int64_t pos = 0, tns = 0;
        if (AAudioStream_getTimestamp(s, CLOCK_MONOTONIC, &pos, &tns) == AAUDIO_OK) {
            int32_t rate = AAudioStream_getSampleRate(s);
            double played = (double) pos + (double) (nowNs() - tns) * rate / 1e9;
            double inflight = ((double) AAudioStream_getFramesWritten(s) - played) * 1000.0 / rate;
            v[8] = inflight < 0 ? 0 : inflight;
        }
    }
    jdoubleArray out = (*env)->NewDoubleArray(env, STAT_N);
    if (out) (*env)->SetDoubleArrayRegion(env, out, 0, STAT_N, v);
    return out;
}

// 流状态（AAUDIO_STREAM_STATE_*），没有流返回 -1。看门狗超时时写进日志，排查"流停住"的根因用。
JNIEXPORT jint JNICALL
Java_com_kalaktv_tv_mic_AAudioOut_nativeGetState(JNIEnv *env, jobject thiz, jlong h) {
    (void) env; (void) thiz;
    return h ? (jint) AAudioStream_getState(S(h)) : -1;
}

// xrun 计数，没有流或取不到返回 -1。
JNIEXPORT jint JNICALL
Java_com_kalaktv_tv_mic_AAudioOut_nativeXRunCount(JNIEnv *env, jobject thiz, jlong h) {
    (void) env; (void) thiz;
    if (!h) return -1;
    int32_t x = AAudioStream_getXRunCount(S(h));
    return x >= 0 ? x : -1;
}

JNIEXPORT jstring JNICALL
Java_com_kalaktv_tv_mic_AAudioOut_nativeStateText(JNIEnv *env, jobject thiz, jint state) {
    (void) thiz;
    return (*env)->NewStringUTF(env, AAudio_convertStreamStateToText((aaudio_stream_state_t) state));
}

// 关闭句柄指向的流。调用方保证每个句柄只关一次。
JNIEXPORT void JNICALL
Java_com_kalaktv_tv_mic_AAudioOut_nativeClose(JNIEnv *env, jobject thiz, jlong h) {
    (void) env; (void) thiz;
    if (!h) return;
    AAudioStream_requestStop(S(h));
    AAudioStream_close(S(h));
}

JNIEXPORT jstring JNICALL
Java_com_kalaktv_tv_mic_AAudioOut_nativeErrText(JNIEnv *env, jobject thiz, jint code) {
    (void) thiz;
    return (*env)->NewStringUTF(env, AAudio_convertResultToText((aaudio_result_t) code));
}
