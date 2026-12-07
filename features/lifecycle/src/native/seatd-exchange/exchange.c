// One syscall while the installing JVM owns the install lock. No child can outlive that lock.
#include <jni.h>
#include <errno.h>
#ifdef __APPLE__
#include <stdio.h>
#else
#include <fcntl.h>
#include <linux/fs.h>
#include <sys/syscall.h>
#include <unistd.h>
#endif

JNIEXPORT jint JNICALL
Java_splice_lifecycle_seatd_SeatdExchange_exchange(JNIEnv *env, jobject self,
                                                   jbyteArray from, jbyteArray to) {
    (void)self;
    jbyte *a = (*env)->GetByteArrayElements(env, from, NULL);
    if (!a) return ENOMEM;
    jbyte *b = (*env)->GetByteArrayElements(env, to, NULL);
    int error = ENOMEM;
    if (b) {
#ifdef __APPLE__
        int rc = renamex_np((char *)a, (char *)b, RENAME_SWAP);
#else
        long rc = syscall(SYS_renameat2, AT_FDCWD, (char *)a, AT_FDCWD, (char *)b, RENAME_EXCHANGE);
#endif
        error = rc == 0 ? 0 : errno;
        (*env)->ReleaseByteArrayElements(env, to, b, JNI_ABORT);
    }
    (*env)->ReleaseByteArrayElements(env, from, a, JNI_ABORT);
    return error;
}

JNIEXPORT jint JNICALL
Java_splice_lifecycle_seatd_SeatdExchange_noReplace(JNIEnv *env, jobject self,
                                                    jbyteArray from, jbyteArray to) {
    (void)self;
    jbyte *a = (*env)->GetByteArrayElements(env, from, NULL);
    if (!a) return ENOMEM;
    jbyte *b = (*env)->GetByteArrayElements(env, to, NULL);
    int error = ENOMEM;
    if (b) {
#ifdef __APPLE__
        int rc = renamex_np((char *)a, (char *)b, RENAME_EXCL);
#else
        long rc = syscall(SYS_renameat2, AT_FDCWD, (char *)a, AT_FDCWD, (char *)b, RENAME_NOREPLACE);
#endif
        if (rc == 0) {
            error = 0;
        } else if (errno == EEXIST) {
            error = -1;
        } else {
            error = errno != 0 ? errno : EIO;
        }
        (*env)->ReleaseByteArrayElements(env, to, b, JNI_ABORT);
    }
    (*env)->ReleaseByteArrayElements(env, from, a, JNI_ABORT);
    return error;
}
