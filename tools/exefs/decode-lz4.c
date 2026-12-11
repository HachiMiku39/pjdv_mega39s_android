#include <jni.h>
#include <lz4.h>

JNIEXPORT jboolean JNICALL Java_org_pjdv_qa_ExeFsProbe_decodeLz4(
        JNIEnv *env, jclass unused, jbyteArray input, jbyteArray output) {
    (void)unused;
    int stored = (*env)->GetArrayLength(env, input);
    int capacity = (*env)->GetArrayLength(env, output);
    jbyte *src = (*env)->GetByteArrayElements(env, input, NULL);
    if (src == NULL) return JNI_FALSE;
    jbyte *dst = (*env)->GetByteArrayElements(env, output, NULL);
    if (dst == NULL) {
        (*env)->ReleaseByteArrayElements(env, input, src, JNI_ABORT);
        return JNI_FALSE;
    }
    int count = LZ4_decompress_safe((const char *)src, (char *)dst, stored, capacity);
    (*env)->ReleaseByteArrayElements(env, output, dst, count == capacity ? 0 : JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, input, src, JNI_ABORT);
    return count == capacity ? JNI_TRUE : JNI_FALSE;
}
