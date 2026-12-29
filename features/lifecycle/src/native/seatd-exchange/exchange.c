// One syscall while the installing JVM owns the install lock. No child can outlive that lock.
#include <jni.h>
#include <errno.h>
#ifdef __APPLE__
#include <stdio.h>
#define SWAP RENAME_SWAP
#define NO_REPLACE RENAME_EXCL
#else
#include <fcntl.h>
#include <linux/fs.h>
#include <sys/syscall.h>
#include <unistd.h>
#define SWAP RENAME_EXCHANGE
#define NO_REPLACE RENAME_NOREPLACE
#endif

// 0 when the kernel renamed, otherwise why it did not.
static jint rename_with(JNIEnv *env, jbyteArray from, jbyteArray to, unsigned int flag) {
    jbyte *a = (*env)->GetByteArrayElements(env, from, NULL);
    if (!a) return ENOMEM;
    jbyte *b = (*env)->GetByteArrayElements(env, to, NULL);
    jint error = ENOMEM;
    if (b) {
#ifdef __APPLE__
        int rc = renamex_np((char *)a, (char *)b, flag);
#else
        long rc = syscall(SYS_renameat2, AT_FDCWD, (char *)a, AT_FDCWD, (char *)b, flag);
#endif
        error = rc == 0 ? 0 : errno != 0 ? errno : EIO;
        (*env)->ReleaseByteArrayElements(env, to, b, JNI_ABORT);
    }
    (*env)->ReleaseByteArrayElements(env, from, a, JNI_ABORT);
    return error;
}

JNIEXPORT jint JNICALL
Java_splice_lifecycle_seatd_SeatdExchange_exchange(JNIEnv *env, jobject self,
                                                   jbyteArray from, jbyteArray to) {
    (void)self;
    return rename_with(env, from, to, SWAP);
}

// -1 for a name that is taken, which no errno is.
JNIEXPORT jint JNICALL
Java_splice_lifecycle_seatd_SeatdExchange_noReplace(JNIEnv *env, jobject self,
                                                    jbyteArray from, jbyteArray to) {
    (void)self;
    jint error = rename_with(env, from, to, NO_REPLACE);
    return error == EEXIST ? -1 : error;
}
