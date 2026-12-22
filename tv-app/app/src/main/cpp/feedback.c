#include <jni.h>
#include "feedback.h"

// Each handle belongs to one output thread and one mono mic slot.
JNIEXPORT jlong JNICALL
Java_com_kalaktv_tv_mic_FeedbackSuppression_open(JNIEnv *env, jobject self, jint rate) {
    (void)env; (void)self;
    return (jlong)(intptr_t)feedback_open(rate);
}

JNIEXPORT void JNICALL
Java_com_kalaktv_tv_mic_FeedbackSuppression_filter(JNIEnv *env, jobject self, jlong handle,
                                                   jshortArray pcm, jint count, jboolean reset) {
    (void)self;
    avp_afe_howling_t *h = (avp_afe_howling_t *)(intptr_t)handle;
    if (!h || count <= 0 || count > (*env)->GetArrayLength(env, pcm)) return;
    if (reset) avp_afe_howling_control(h, AVP_AFE_HOWLING_CMD_RESET, NULL);
    jshort *samples = (*env)->GetShortArrayElements(env, pcm, NULL);
    if (!samples) return;
    avp_afe_howling_process(h, samples, samples, count);
    (*env)->ReleaseShortArrayElements(env, pcm, samples, 0);
}

JNIEXPORT void JNICALL
Java_com_kalaktv_tv_mic_FeedbackSuppression_release(JNIEnv *env, jobject self, jlong handle) {
    (void)env; (void)self;
    avp_afe_howling_close((avp_afe_howling_t *)(intptr_t)handle);
}
