// Linux-only Gym child transport. No JVM state, allocator or directory streams between fork and execve.
#ifdef __linux__
#define _GNU_SOURCE
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define JNI(name) Java_splice_lifecycle_gym_GymPosixNative_##name
enum { PACKET_LIMIT = 16384, KEY_LIMIT = 4096, RECV_ERRNO_BASE = 1000 };
enum { WOKEN = -2, TRUNCATED = -3, ANCILLARY_REJECTED = -4 };

// JNI's modified UTF-8 is not a Unix path encoding: it misencodes supplementary characters.
// Copy actual UTF-8 (including argv/envp) in the parent, rejecting embedded terminators.
static int copy_string(JNIEnv *env, jstring value, char **out) {
    if (!value) return EINVAL;
    jclass cls = (*env)->GetObjectClass(env, value);
    if (!cls) return ENOMEM;
    jmethodID encode = (*env)->GetMethodID(env, cls, "getBytes", "(Ljava/lang/String;)[B");
    (*env)->DeleteLocalRef(env, cls);
    if (!encode) return ENOMEM;
    jstring utf8 = (*env)->NewStringUTF(env, "UTF-8");
    if (!utf8) return ENOMEM;
    jbyteArray bytes = (*env)->CallObjectMethod(env, value, encode, utf8);
    (*env)->DeleteLocalRef(env, utf8);
    if ((*env)->ExceptionCheck(env) || !bytes) return ENOMEM;
    jsize len = (*env)->GetArrayLength(env, bytes);
    char *buf = malloc((size_t)len + 1);
    if (buf) (*env)->GetByteArrayRegion(env, bytes, 0, len, (jbyte *)buf);
    (*env)->DeleteLocalRef(env, bytes);
    if (!buf) return ENOMEM;
    if (memchr(buf, 0, len)) {
        free(buf);
        return EINVAL;
    }
    buf[len] = 0;
    *out = buf;
    return 0;
}

static int copy_vector(JNIEnv *env, jobjectArray array, char ***out) {
    jsize count = (*env)->GetArrayLength(env, array);
    char **items = calloc((size_t)count + 1, sizeof(*items));
    if (!items) return ENOMEM;
    *out = items;
    for (jsize i = 0; i < count; i++) {
        jstring value = (*env)->GetObjectArrayElement(env, array, i);
        int err = copy_string(env, value, &items[i]);
        (*env)->DeleteLocalRef(env, value);
        if (err) return err;
    }
    return 0;
}

static void free_vector(char **items) {
    if (!items) return;
    for (char **p = items; *p; p++) free(*p);
    free(items);
}

struct launch {
    char *path, *dir;
    char **argv, **envp;
    int max_fd;
};

static int write_all(int fd, const void *bytes, size_t len) {
    const char *p = bytes;
    while (len) {
        ssize_t n = write(fd, p, len);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return n < 0 ? errno : EIO;
        p += n;
        len -= n;
    }
    return 0;
}

static _Noreturn void child_error(int pipe_fd) {
    int32_t error = errno;
    write_all(pipe_fd, &error, sizeof(error));
    _exit(127);
}

static int stage(int fd, int minimum, int error_fd) {
    if (fd >= minimum) return fd;
    int copy = fcntl(fd, F_DUPFD_CLOEXEC, minimum);
    if (copy < 0) child_error(error_fd);
    return copy;
}

// getdents64's kernel ABI, not libc readdir (which takes locks).
struct fd_entry {
    uint64_t ino;
    int64_t offset;
    unsigned short length;
    unsigned char type;
    char name[];
};

static int close_proc_fds(void) {
    int dir = open("/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir < 0) return -1;
    _Alignas(struct fd_entry) char buf[4096];
    long size;
    for (;;) {
        size = syscall(SYS_getdents64, dir, buf, sizeof(buf));
        if (size < 0 && errno == EINTR) continue;
        if (size <= 0) break;
        for (long i = 0; i < size;) {
            struct fd_entry *entry = (struct fd_entry *)(buf + i);
            int fd = 0;
            const char *p = entry->name;
            while (*p >= '0' && *p <= '9') fd = fd * 10 + (*p++ - '0');
            if (!*p && fd >= 7 && fd != dir) close(fd);
            i += entry->length;
        }
    }
    close(dir);
    return size == 0 ? 0 : -1;
}

static void close_inherited(int max_fd) {
    close(3);
    close(4);
    // close_range on both supported Linux architectures (including builds with older libc headers).
    if (syscall(436, 7U, ~0U, 0U) == 0) return;
    if (errno != ENOSYS && errno != EINVAL) child_error(6);
    if (close_proc_fds() == 0) return;
    for (int fd = 7; fd < max_fd; fd++) close(fd);
}

static _Noreturn void exec_child(const struct launch *spec, int child, int err, int null_fd) {
    // Preserve every source before replacing even one destination. The JVM may have left holes at 0..6.
    child = stage(child, 6, err);
    err = stage(err, 6, err);
    null_fd = stage(null_fd, 6, err);
    if (err != 6) {
        child = stage(child, 7, err);
        null_fd = stage(null_fd, 7, err);
        if (dup3(err, 6, O_CLOEXEC) < 0) child_error(err);
        close(err);
    }
    if (dup2(null_fd, 0) < 0) child_error(6);
    for (int fd = 1; fd <= 2; fd++) {
        int flags = fcntl(fd, F_GETFD);
        if ((flags < 0 || (flags & FD_CLOEXEC)) && dup2(null_fd, fd) < 0) child_error(6);
    }
    if (dup2(child, 5) < 0) child_error(6);
    close_inherited(spec->max_fd);
    if (spec->dir && chdir(spec->dir) != 0) child_error(6);
    execve(spec->path, spec->argv, spec->envp);
    child_error(6);
}

static int exec_status(int fd) {
    int32_t error;
    size_t used = 0;
    while (used < sizeof(error)) {
        ssize_t n = read(fd, (char *)&error + used, sizeof(error) - used);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) return -errno;
        if (n == 0) return used == 0 ? 0 : -EIO;
        used += n;
    }
    return error;
}

static int launch_child(struct launch *spec, jlong *result) {
    int pair[2], errors[2];
    struct rlimit limit;
    if (getrlimit(RLIMIT_NOFILE, &limit) < 0) return errno;
    // Use the hard limit: an inherited open fd can be above a subsequently lowered soft limit.
    spec->max_fd = limit.rlim_max < INT_MAX ? (int)limit.rlim_max : INT_MAX;
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, pair) < 0) return errno;
    if (pipe2(errors, O_CLOEXEC) < 0) {
        int error = errno;
        close(pair[0]);
        close(pair[1]);
        return error;
    }
    int null_fd = open("/dev/null", O_RDWR | O_CLOEXEC);
    pid_t pid = null_fd < 0 ? -1 : fork();
    if (pid == 0) exec_child(spec, pair[1], errors[1], null_fd);
    int error = pid < 0 ? errno : 0;
    close(pair[1]);
    close(errors[1]);
    if (null_fd >= 0) close(null_fd);
    if (pid > 0) error = exec_status(errors[0]);
    close(errors[0]);
    if (!error) {
        int wake = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
        if (wake >= 0) {
            result[1] = pid;
            result[2] = pair[0];
            result[3] = wake;
            return 0;
        }
        error = -errno;
    }
    close(pair[0]);
    if (pid > 0) {
        // Negative errors are parent failures: exec may have succeeded but there's no owner.
        if (error < 0) kill(pid, SIGKILL);
        while (waitpid(pid, NULL, 0) < 0 && errno == EINTR) {}
    }
    return error < 0 ? -error : error;
}

JNIEXPORT jlongArray JNICALL JNI(spawnWithFd5)(JNIEnv *env, jobject self, jstring path, jobjectArray argv,
                                               jobjectArray envp, jstring dir) {
    (void)self;
    jlongArray answer = (*env)->NewLongArray(env, 4);
    if (!answer) return NULL;
    jlong result[] = {0, 0, -1, -1};
    struct launch spec = {0};
    int error = copy_string(env, path, &spec.path);
    if (!error) error = copy_vector(env, argv, &spec.argv);
    if (!error && !spec.argv[0]) error = EINVAL;
    if (!error) error = copy_vector(env, envp, &spec.envp);
    if (!error && dir) error = copy_string(env, dir, &spec.dir);
    if (!error) error = launch_child(&spec, result);
    free_vector(spec.argv);
    free_vector(spec.envp);
    free(spec.path);
    free(spec.dir);
    if ((*env)->ExceptionCheck(env)) return NULL;
    result[0] = -error;
    (*env)->SetLongArrayRegion(env, answer, 0, 4, result);
    return answer;
}

JNIEXPORT jint JNICALL JNI(sendPacket)(JNIEnv *env, jobject self, jint fd, jbyteArray data, jint len) {
    (void)self;
    if (len <= 0 || len > PACKET_LIMIT || len > (*env)->GetArrayLength(env, data)) return -EINVAL;
    char buf[PACKET_LIMIT];
    (*env)->GetByteArrayRegion(env, data, 0, len, (jbyte *)buf);
    ssize_t n;
    do n = send(fd, buf, len, MSG_NOSIGNAL); while (n < 0 && errno == EINTR);
    if (n >= 0) return n == len ? 0 : -EIO;
    return errno == EPIPE || errno == ECONNRESET ? 1 : -errno;
}

static int await_packet(int fd, int wake) {
    struct pollfd fds[] = {{fd, POLLIN, 0}, {wake, POLLIN, 0}};
    int rc;
    do rc = poll(fds, 2, -1); while (rc < 0 && errno == EINTR);
    if (rc < 0) return -(RECV_ERRNO_BASE + errno);
    if (fds[1].revents & POLLIN) {
        uint64_t count;
        ssize_t n;
        do n = read(wake, &count, sizeof(count)); while (n < 0 && errno == EINTR);
        if (n < 0 && errno != EAGAIN) return -(RECV_ERRNO_BASE + errno);
        return WOKEN;
    }
    if (fds[1].revents || (fds[0].revents & POLLNVAL)) return -(RECV_ERRNO_BASE + EBADF);
    return 0;
}

JNIEXPORT jint JNICALL JNI(recvPacket)(JNIEnv *env, jobject self, jint fd, jint wake, jbyteArray buf, jint max_len) {
    (void)self;
    if (max_len <= 0 || max_len > PACKET_LIMIT || max_len > (*env)->GetArrayLength(env, buf))
        return -(RECV_ERRNO_BASE + EINVAL);
    int ready = await_packet(fd, wake);
    if (ready) return ready;
    char packet[PACKET_LIMIT];
    struct iovec iov = {packet, (size_t)max_len};
    _Alignas(struct cmsghdr) char cbuf[CMSG_SPACE(sizeof(int) * 32)];
    struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = cbuf, .msg_controllen = sizeof(cbuf)};
    ssize_t n;
    do n = recvmsg(fd, &msg, MSG_CMSG_CLOEXEC); while (n < 0 && errno == EINTR);
    if (n < 0) return errno == ECONNRESET ? 0 : -(RECV_ERRNO_BASE + errno);
    // Even a truncated or zero-length packet can install descriptors. Linux closes excess rights
    // beyond the control buffer; we own every one that fit.
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
        if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
        int *fds = (int *)CMSG_DATA(c);
        size_t count = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
        for (size_t i = 0; i < count; i++) close(fds[i]);
    }
    if (msg.msg_controllen || (msg.msg_flags & MSG_CTRUNC)) return ANCILLARY_REJECTED;
    if (msg.msg_flags & MSG_TRUNC) return TRUNCATED;
    if (n > 0) (*env)->SetByteArrayRegion(env, buf, 0, (jsize)n, (jbyte *)packet);
    return (jint)n;
}

JNIEXPORT jint JNICALL JNI(wakeEventFd)(JNIEnv *env, jobject self, jint fd) {
    (void)env;
    (void)self;
    uint64_t one = 1;
    int error = write_all(fd, &one, sizeof(one));
    return error == EAGAIN ? 0 : -error;
}

JNIEXPORT void JNICALL JNI(shutdownSocket)(JNIEnv *env, jobject self, jint fd) {
    (void)env;
    (void)self;
    shutdown(fd, SHUT_RDWR);
}

JNIEXPORT void JNICALL JNI(closeFd)(JNIEnv *env, jobject self, jint fd) {
    (void)env;
    (void)self;
    if (fd >= 0) close(fd);
}

JNIEXPORT jint JNICALL JNI(signalChild)(JNIEnv *env, jobject self, jlong pid, jint sig) {
    (void)env;
    (void)self;
    if (pid <= 0 || pid > INT_MAX || (sig != SIGTERM && sig != SIGKILL)) return -EINVAL;
    return kill((pid_t)pid, sig) == 0 ? 0 : -errno;
}

static int64_t monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return -1;
    return ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

// 0 = running, low byte = 1 (exit) or 2 (signal), second byte = code or signal; negative = -errno.
JNIEXPORT jint JNICALL JNI(waitChild)(JNIEnv *env, jobject self, jlong pid, jlong timeout_ms) {
    (void)env;
    (void)self;
    if (pid <= 0 || pid > INT_MAX) return -EINVAL;
    int64_t start = monotonic_ms();
    if (start < 0) return -errno;
    for (;;) {
        int status;
        pid_t rc = waitpid((pid_t)pid, &status, timeout_ms < 0 ? 0 : WNOHANG);
        if (rc < 0 && errno == EINTR) continue;
        if (rc < 0) return -errno;
        if (rc > 0) {
            if (WIFEXITED(status)) return 1 | (WEXITSTATUS(status) << 8);
            if (WIFSIGNALED(status)) return 2 | (WTERMSIG(status) << 8);
        }
        if (timeout_ms == 0) return 0;
        if (timeout_ms < 0) continue;
        int64_t now = monotonic_ms();
        if (now < 0) return -errno;
        int64_t left = timeout_ms - (now - start);
        if (left <= 0) return 0;
        struct timespec pause = {.tv_nsec = (left < 5 ? left : 5) * 1000000};
        nanosleep(&pause, NULL);
    }
}

static int private_directory(const char *path) {
    int created = mkdir(path, 0700) == 0;
    if (!created && errno != EEXIST) return -errno;
    int fd = open(path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return -errno;
    struct stat st;
    int error = 0;
    if (fstat(fd, &st) != 0) error = errno;
    else if (!S_ISDIR(st.st_mode) || st.st_uid != geteuid() || (st.st_mode & 0077)) error = EACCES;
    else if (created && fchmod(fd, 0700) != 0) error = errno;
    else if (!created && (st.st_mode & 0777) != 0700) error = EACCES;
    if (error) close(fd);
    return error ? -error : fd;
}

static int open_evidence(const char *dir, const char *name) {
    if (!*name || strchr(name, '/') || !strcmp(name, ".") || !strcmp(name, "..")) return -EINVAL;
    int parent = private_directory(dir);
    if (parent < 0) return parent;
    int fd = openat(parent, name, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    int error = fd < 0 ? errno : 0;
    struct stat st;
    // Linux gives EEXIST precedence over ELOOP with O_EXCL. Classify only after refusal; never follow.
    if (error == EEXIST && fstatat(parent, name, &st, AT_SYMLINK_NOFOLLOW) == 0 && S_ISLNK(st.st_mode))
        error = ELOOP;
    close(parent);
    if (error) return -error;
    if (fstat(fd, &st) != 0) error = errno;
    else if (!S_ISREG(st.st_mode) || st.st_uid != geteuid()) error = EACCES;
    else if ((st.st_mode & 0777) != 0600) {
        if (fchmod(fd, 0600) != 0 || fstat(fd, &st) != 0) error = errno;
        else if ((st.st_mode & 0777) != 0600) error = EACCES;
    }
    if (error) close(fd);
    return error ? -error : fd;
}

JNIEXPORT jint JNICALL JNI(openPrivateEvidenceFile)(JNIEnv *env, jobject self, jstring dir, jstring name) {
    (void)self;
    char *path = NULL, *file = NULL;
    int error = copy_string(env, dir, &path);
    if (!error) error = copy_string(env, name, &file);
    int result = error ? -error : open_evidence(path, file);
    free(file);
    free(path);
    return result;
}

JNIEXPORT jint JNICALL JNI(writeAllFd)(JNIEnv *env, jobject self, jint fd, jbyteArray data, jint len) {
    (void)self;
    if (len < 0 || len > (*env)->GetArrayLength(env, data)) return -EINVAL;
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) return -ENOMEM;
    int error = write_all(fd, bytes, len);
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    return -error;
}

JNIEXPORT jint JNICALL JNI(fsyncFd)(JNIEnv *env, jobject self, jint fd) {
    (void)env;
    (void)self;
    int rc;
    do rc = fsync(fd); while (rc < 0 && errno == EINTR);
    return rc == 0 ? 0 : -errno;
}

static int read_key(int fd, jbyte *bytes) {
    struct stat st;
    if (fstat(fd, &st) != 0) return -errno;
    if (!S_ISREG(st.st_mode) || st.st_uid != geteuid() || (st.st_mode & 0077)) return -EACCES;
    if (st.st_size <= 0 || st.st_size > KEY_LIMIT) return -EINVAL;
    // One extra byte distinguishes EOF from a file that grew after fstat.
    size_t used = 0;
    while (used <= (size_t)st.st_size) {
        ssize_t n = read(fd, bytes + used, st.st_size + 1 - used);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) return -errno;
        if (n == 0) return used == (size_t)st.st_size ? (int)used : -EIO;
        used += n;
    }
    return -EIO;
}

JNIEXPORT jbyteArray JNICALL JNI(readPrivateKeyFile)(JNIEnv *env, jobject self, jstring path) {
    (void)self;
    char *file = NULL;
    int error = copy_string(env, path, &file);
    if ((*env)->ExceptionCheck(env)) return NULL;
    // O_NONBLOCK prevents a FIFO substituted for a key from hanging before we can check its type.
    int fd = error ? -1 : open(file, O_RDONLY | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK | O_NOCTTY);
    if (fd < 0 && !error) error = errno;
    free(file);
    jbyte bytes[KEY_LIMIT + 1];
    int n = error ? -error : read_key(fd, bytes);
    if (fd >= 0) close(fd);
    jbyteArray result = NULL;
    if (n > 0) {
        result = (*env)->NewByteArray(env, n);
        if (result) (*env)->SetByteArrayRegion(env, result, 0, n, bytes);
    } else {
        jclass cls = (*env)->FindClass(env, "splice/lifecycle/gym/GymKeyReadFailure");
        jmethodID init = cls ? (*env)->GetMethodID(env, cls, "<init>", "(I)V") : NULL;
        jthrowable failure = init ? (*env)->NewObject(env, cls, init, -n) : NULL;
        if (failure) (*env)->Throw(env, failure);
    }
    for (size_t i = 0; i < sizeof(bytes); i++) ((volatile jbyte *)bytes)[i] = 0;
    return result;
}
#endif
