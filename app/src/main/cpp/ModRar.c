// Synchronous JNI bridge. The archive, JNI local references and input stream
// stay on the calling IO thread for the duration of walk(). No paths are opened here.
#include <archive.h>
#include <archive_entry.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

enum { CHUNK = 65536 };
struct Reader {
    JNIEnv *env;
    jobject source;
    jmethodID read;
    jbyteArray input;
    struct archive *archive;
    unsigned char compressed[CHUNK];
    unsigned char output[CHUNK];
};

static void invalid(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) return;
    jclass error = (*env)->FindClass(env, "org/pjdv/android/GameModArchive$InvalidRar");
    if (error) (*env)->ThrowNew(env, error, "Invalid, damaged or unsupported RAR archive");
}

static la_ssize_t supply(struct archive *archive, void *opaque, const void **block) {
    (void)archive;
    struct Reader *r = opaque;
    JNIEnv *env = r->env;
    *block = r->compressed;
    if ((*env)->ExceptionCheck(env)) return -1;
    // A document provider may return a few bytes per call. Feed libarchive
    // full blocks (except at EOF), including when a RAR5 header spans reads.
    jint count = 0;
    while (count < CHUNK) {
        jint n = (*env)->CallIntMethod(env, r->source, r->read, r->input, count, CHUNK - count);
        if ((*env)->ExceptionCheck(env)) return -1;
        if (n == -1) break;
        if (n <= 0 || n > CHUNK - count) return -1;
        count += n;
    }
    if (!count) return 0;
    (*env)->GetByteArrayRegion(env, r->input, 0, count, (jbyte *)r->compressed);
    return (*env)->ExceptionCheck(env) ? -1 : count;
}

JNIEXPORT void JNICALL Java_org_pjdv_android_GameModArchive_walk(
    JNIEnv *env, jclass unused, jobject source, jobject sink) {
    (void)unused;
    struct Reader *r = calloc(1, sizeof(*r));
    if (!r) { invalid(env); return; }
    r->env = env;
    // libarchive can refill inside the nested Java entry -> readData call.
    // These two references must also be valid in that JNI local frame.
    r->source = (*env)->NewGlobalRef(env, source);
    if (!r->source) goto fail;
    jclass input_class = (*env)->GetObjectClass(env, source);
    if (!input_class) goto fail;
    r->read = (*env)->GetMethodID(env, input_class, "read", "([BII)I");
    if (!r->read) goto fail;
    jclass sink_class = (*env)->GetObjectClass(env, sink);
    if (!sink_class) goto fail;
    jmethodID accept = (*env)->GetMethodID(env, sink_class, "entry", "(J[BZJ)V");
    if (!accept) goto fail;
    jbyteArray input = (*env)->NewByteArray(env, CHUNK);
    if (!input) goto fail;
    r->input = (*env)->NewGlobalRef(env, input);
    if (!r->input) goto fail;
    struct archive *a = r->archive = archive_read_new();
    if (!a || archive_read_support_filter_none(a) != ARCHIVE_OK ||
        archive_read_support_format_rar(a) != ARCHIVE_OK ||
        archive_read_support_format_rar5(a) != ARCHIVE_OK ||
        archive_read_open(a, r, NULL, supply, NULL) != ARCHIVE_OK) goto fail;
    for (;;) {
        struct archive_entry *entry = NULL;
        int status = archive_read_next_header(a, &entry);
        if ((*env)->ExceptionCheck(env)) goto cleanup;
        if (status == ARCHIVE_EOF) break;
        if (status != ARCHIVE_OK || !entry || archive_entry_is_encrypted(entry) ||
            archive_entry_symlink(entry) || archive_entry_hardlink(entry) ||
            archive_entry_sparse_count(entry)) goto fail;
        int type = archive_entry_filetype(entry);
        int dir = type == AE_IFDIR;
        int64_t size = archive_entry_size(entry);
        if (dir ? size != 0 : (type != AE_IFREG || !archive_entry_size_is_set(entry) || size < 0)) goto fail;
        const char *name = archive_entry_pathname_utf8(entry);
        if (!name) name = archive_entry_pathname(entry);
        if (!name || !*name || strlen(name) > 4096) goto fail;
        jsize length = (jsize)strlen(name);
        jbyteArray path = (*env)->NewByteArray(env, length);
        if (!path) goto fail;
        (*env)->SetByteArrayRegion(env, path, 0, length, (const jbyte *)name);
        if ((*env)->ExceptionCheck(env)) goto cleanup;
        (*env)->CallVoidMethod(env, sink, accept, (jlong)(intptr_t)r, path, (jboolean)dir, (jlong)size);
        (*env)->DeleteLocalRef(env, path);
        if ((*env)->ExceptionCheck(env)) goto cleanup;
    }
    if (archive_read_has_encrypted_entries(a) > 0 || archive_read_close(a) != ARCHIVE_OK) goto fail;
    goto cleanup;
fail:
    invalid(env);
cleanup:
    if (r->archive) archive_read_free(r->archive);
    if (r->input) (*env)->DeleteGlobalRef(env, r->input);
    if (r->source) (*env)->DeleteGlobalRef(env, r->source);
    free(r);
}

JNIEXPORT jint JNICALL Java_org_pjdv_android_GameModArchive_readData(
    JNIEnv *env, jclass unused, jlong handle, jbyteArray bytes, jint offset, jint count) {
    (void)unused;
    struct Reader *r = (struct Reader *)(intptr_t)handle;
    if (!r || count <= 0 || offset < 0 || count > (*env)->GetArrayLength(env, bytes) - offset) {
        invalid(env);
        return -1;
    }
    la_ssize_t n = archive_read_data(r->archive, r->output, count > CHUNK ? CHUNK : count);
    if ((*env)->ExceptionCheck(env)) return -1;
    if (n <= 0) {
        if (n < 0) invalid(env);
        return -1;
    }
    (*env)->SetByteArrayRegion(env, bytes, offset, (jsize)n, (const jbyte *)r->output);
    return (jint)n;
}
