// Test fixtures only. An independent peer using the child's public fd 5 contract.
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

enum { CHANNEL = 5, LIMIT = 16384 };

static int send_packet(const char *packet, size_t size) {
    return send(CHANNEL, packet, size, MSG_NOSIGNAL) == (ssize_t)size ? 0 : 1;
}

static int order_fds(const void *a, const void *b) {
    return *(const int *)a - *(const int *)b;
}

static int order_strings(const void *a, const void *b) {
    return strcmp(*(const char *const *)a, *(const char *const *)b);
}

static void json_string(FILE *out, const char *s) {
    fputc('"', out);
    for (const unsigned char *p = (const unsigned char *)s; *p; p++) {
        if (*p < ' ') fprintf(out, "\\u%04x", *p);
        else {
            if (*p == '"' || *p == '\\') fputc('\\', out);
            fputc(*p, out);
        }
    }
    fputc('"', out);
}

static int inspect(char **envp) {
    DIR *dir = opendir("/proc/self/fd");
    if (!dir) return 1;
    int fds[1024];
    size_t count = 0;
    struct dirent *entry;
    errno = 0;
    while ((entry = readdir(dir))) {
        if (entry->d_name[0] == '.') continue;
        int fd = atoi(entry->d_name);
        if (fd == dirfd(dir)) continue;
        if (count == sizeof(fds) / sizeof(*fds)) {
            closedir(dir);
            return 1;
        }
        fds[count++] = fd;
    }
    int error = errno;
    closedir(dir);
    if (error) return 1;
    qsort(fds, count, sizeof(*fds), order_fds);
    size_t vars = 0;
    while (envp[vars]) vars++;
    qsort(envp, vars, sizeof(*envp), order_strings);

    char *packet = NULL;
    size_t len = 0;
    FILE *out = open_memstream(&packet, &len);
    if (!out) return 1;
    fputs("{\"fds\":[", out);
    for (size_t i = 0; i < count; i++) fprintf(out, "%s%d", i ? "," : "", fds[i]);
    fputs("],\"env\":[", out);
    for (size_t i = 0; i < vars; i++) {
        if (i) fputc(',', out);
        json_string(out, envp[i]);
    }
    fputs("]}", out);
    int rc = fclose(out) == 0 ? send_packet(packet, len) : 1;
    free(packet);
    return rc;
}

static int send_rights(size_t count) {
    int pipe_fds[2];
    if (pipe(pipe_fds) < 0) return 1;
    struct iovec iov = {.iov_base = "{}", .iov_len = 2};
    _Alignas(struct cmsghdr) char buf[CMSG_SPACE(sizeof(int) * 64)] = {0};
    struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = buf,
                         .msg_controllen = CMSG_SPACE(sizeof(int) * count)};
    struct cmsghdr *c = CMSG_FIRSTHDR(&msg);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = CMSG_LEN(sizeof(int) * count);
    int *rights = (int *)CMSG_DATA(c);
    for (size_t i = 0; i < count; i++) rights[i] = pipe_fds[0];
    ssize_t n = sendmsg(CHANNEL, &msg, MSG_NOSIGNAL);
    close(pipe_fds[0]);
    close(pipe_fds[1]);
    return n == 2 ? 0 : 1;
}

int main(int argc, char **argv, char **envp) {
    if (argc != 2) return 2;
    char packet[LIMIT + 1] = {0};
    const char *mode = argv[1];
    if (!strcmp(mode, "inspect-env-fds")) return inspect(envp);
    if (!strcmp(mode, "send-oversized")) return send_packet(packet, sizeof(packet));
    if (!strcmp(mode, "send-scm-rights")) return send_rights(1);
    if (!strcmp(mode, "send-many-rights")) return send_rights(64);
    if (!strcmp(mode, "echo")) {
        ssize_t n = recv(CHANNEL, packet, sizeof(packet), 0);
        return n > 0 ? send_packet(packet, n) : 1;
    }
    if (!strcmp(mode, "sleep-until-term")) {
        ssize_t n;
        do n = recv(CHANNEL, packet, sizeof(packet), 0); while (n > 0 || (n < 0 && errno == EINTR));
        return n == 0 ? 0 : 1;
    }
    return 2;
}
