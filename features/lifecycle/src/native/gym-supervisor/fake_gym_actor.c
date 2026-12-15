// Test fixtures only. An independent peer using the child's public fd 5 contract.
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <ctype.h>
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

enum { MAX_FDS = 1024 };

static int inherited_fds(int *fds) {
    DIR *dir = opendir("/proc/self/fd");
    if (!dir) return -1;
    size_t count = 0;
    struct dirent *entry;
    errno = 0;
    while ((entry = readdir(dir))) {
        if (entry->d_name[0] == '.') continue;
        int fd = atoi(entry->d_name);
        if (fd == dirfd(dir)) continue;
        if (count == MAX_FDS) {
            closedir(dir);
            return -1;
        }
        fds[count++] = fd;
    }
    int error = errno;
    closedir(dir);
    if (error) return -1;
    qsort(fds, count, sizeof(*fds), order_fds);
    return (int)count;
}

static int inspect(char **envp) {
    int fds[MAX_FDS];
    int n = inherited_fds(fds);
    if (n < 0) return 1;
    size_t count = (size_t)n;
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

// The fixture daemon mints 32-byte management keys as hex. Reject the entire
// shape, so the test never has to give the actor a key to compare against.
static int has_management_key(const char *s) {
    unsigned digits = 0;
    for (; *s; s++) {
        digits = isxdigit((unsigned char)*s) ? digits + 1 : 0;
        if (digits >= 64) return 1;
    }
    return 0;
}

// Never print a failing packet, HTTP request or environment string.
static void failed(int line) {
    fprintf(stderr, "actor check failed on line %d\n", line);
    exit(3);
}

#define require(condition) do { if (!(condition)) failed(__LINE__); } while (0)

static void check_launch(char **argv, char **envp) {
    int fds[MAX_FDS];
    const int expected[] = {0, 1, 2, CHANNEL};
    require(inherited_fds(fds) == 4 && !memcmp(fds, expected, sizeof(expected)));
    int type, domain;
    socklen_t size = sizeof(type);
    require(!getsockopt(CHANNEL, SOL_SOCKET, SO_TYPE, &type, &size) && type == SOCK_SEQPACKET);
    require(!getsockopt(CHANNEL, SOL_SOCKET, SO_DOMAIN, &domain, &size) && domain == AF_UNIX);
    for (; *argv; argv++) require(!has_management_key(*argv));
    for (; *envp; envp++) {
        require(strncmp(*envp, "SPLICE_", 7) && strncmp(*envp, "OPENAI_API_KEY=", 15));
        require(!has_management_key(*envp));
    }
    puts("isolated");
}

#define SCHEMA "qgre.gym.splice-handoff.v1"

static void announce(const char *run, const char *episode, int ordinal) {
    char packet[512];
    const char *kind = ordinal < 0 ? "finished" : "ready";
    const char *extra = ordinal < 0 ? "" : ordinal == 0 ? ",\"ordinal\":0" : ",\"ordinal\":1";
    int n = snprintf(packet, sizeof(packet),
        "{\"schema\":\"" SCHEMA "\",\"kind\":\"%s\",\"run_id\":\"%s\",\"episode_id\":\"%s\"%s}",
        kind, run, episode, extra);
    require(n > 0 && (size_t)n < sizeof(packet) && !send_packet(packet, n));
    printf("%s %s\n", kind, episode);
}

// The handoff fixture uses compact JSON with unescaped ASCII string fields only.
struct grant {
    char origin[64], command[129], session[37], owner[257], proof[257], auth[257];
};

static void field(const char *packet, const char *name, char *out, size_t capacity) {
    char prefix[64];
    int n = snprintf(prefix, sizeof(prefix), "\"%s\":\"", name);
    require(n > 0 && (size_t)n < sizeof(prefix));
    const char *start = strstr(packet, prefix);
    require(start != NULL);
    start += n;
    size_t len = strcspn(start, "\"\\\r\n");
    require(start[len] == '"' && len && len < capacity);
    memcpy(out, start, len);
    out[len] = 0;
}

static void receive_frame(const char *run, const char *episode, const char *kind, struct grant *g) {
    char packet[LIMIT + 1], value[64];
    ssize_t n = recv(CHANNEL, packet, sizeof(packet), MSG_TRUNC);
    require(n > 0 && n <= LIMIT && !memchr(packet, 0, n));
    packet[n] = 0;
    require(!has_management_key(packet));
    field(packet, "schema", value, sizeof(value));
    require(!strcmp(value, SCHEMA));
    field(packet, "kind", value, sizeof(value));
    require(!strcmp(value, kind));
    field(packet, "run_id", value, sizeof(value));
    require(!strcmp(value, run));
    field(packet, "episode_id", value, sizeof(value));
    require(!strcmp(value, episode));
    if (g) {
        field(packet, "server_origin", g->origin, sizeof(g->origin));
        field(packet, "command", g->command, sizeof(g->command));
        field(packet, "session_id", g->session, sizeof(g->session));
        field(packet, "launch_owner", g->owner, sizeof(g->owner));
        field(packet, "proof", g->proof, sizeof(g->proof));
        field(packet, "authorization", g->auth, sizeof(g->auth));
    } else {
        require(!strstr(packet, "\"proof\"") && !strstr(packet, "\"authorization\""));
        if (!strcmp(kind, "unsupported")) field(packet, "reason", value, sizeof(value));
    }
    printf("%s %s\n", kind, episode);
}

static void chat(const struct grant *g, const char *run, const char *episode, int attempt, int expected) {
    const char body[] = "{\"model\":\"team-model\",\"messages\":[{\"role\":\"user\",\"content\":\"prompt-sentinel\"}]}";
    char request[37], extra;
    FILE *uuid = fopen("/proc/sys/kernel/random/uuid", "r");
    require(uuid && fgets(request, sizeof(request), uuid) && strlen(request) == 36);
    fclose(uuid);
    unsigned port;
    require(sscanf(g->origin, "http://127.0.0.1:%u%c", &port, &extra) == 1 && port && port <= 65535);
    struct sockaddr_in addr = {.sin_family = AF_INET, .sin_port = htons(port),
                               .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    require(fd >= 0 && connect(fd, (struct sockaddr *)&addr, sizeof(addr)) == 0);
    require(dprintf(fd,
        "POST /%s/v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:%u\r\nConnection: close\r\n"
        "Authorization: Bearer %s\r\nContent-Type: application/json\r\nContent-Length: %zu\r\n"
        "x-splice-launch-owner: %s\r\nx-splice-session-id: %s\r\n"
        "x-splice-gym-proof: %s\r\nx-splice-gym-run-id: %s\r\nx-splice-gym-episode-id: %s\r\n"
        "x-splice-gym-decision: 1\r\nx-splice-gym-attempt: %d\r\nx-splice-gym-request-id: %s\r\n"
        "x-splice-gym-future: private\r\nx-splice-gym-extension: private\r\n\r\n%s",
        g->command, port, g->auth, sizeof(body) - 1, g->owner, g->session, g->proof,
        run, episode, attempt, request, body) > 0);
    FILE *response = fdopen(fd, "r");
    int status;
    require(response && fscanf(response, "HTTP/1.1 %d", &status) == 1 && status == expected);
    while (fgetc(response) != EOF) {}
    require(!ferror(response));
    fclose(response);
    printf("http %d %s\n", status, request);
}

static void rejected_ready(const char *run, const char *episode) {
    announce(run, episode, 0);
    char byte;
    require(recv(CHANNEL, &byte, 1, 0) == 0);
}

static int scenario(char **argv, char **envp) {
    setbuf(stdout, NULL);
    puts("started");
    alarm(45);
    check_launch(argv, envp);
    require(!strcmp(argv[2], "--splice-correlation") && !strcmp(argv[3], "--decision-events"));
    require(!strcmp(argv[4], "--scenario"));
    const char *mode = argv[5], *run = argv[6], *a = argv[7], *b = argv[8];
    if (!strcmp(mode, "cross-run-ready")) rejected_ready(b, a);
    else if (!strcmp(mode, "out-of-scope-ready")) rejected_ready(run, b);
    else if (!strcmp(mode, "conflict-409")) rejected_ready(run, a);
    else {
        announce(run, a, 0);
        if (!strcmp(mode, "unsupported-probe")) {
            receive_frame(run, a, "unsupported", NULL);
            return 0;
        }
        struct grant first, second;
        receive_frame(run, a, "grant", &first);
        if (!strcmp(mode, "happy-retry")) {
            chat(&first, run, a, 1, 429);
            chat(&first, run, a, 2, 200);
        } else if (!strcmp(mode, "overlapping-reversed")) {
            announce(run, b, 1);
            receive_frame(run, b, "grant", &second);
            require(strcmp(first.session, second.session) && !strcmp(first.owner, second.owner));
            chat(&first, run, a, 1, 200);
            chat(&second, run, b, 1, 200);
            announce(run, b, -1);
            chat(&first, run, a, 2, 200);
        } else if (!strcmp(mode, "happy-failover") || !strcmp(mode, "crash-mid-episode")) {
            chat(&first, run, a, 1, 200);
            if (!strcmp(mode, "crash-mid-episode")) _exit(99);
        } else {
            if (!strcmp(mode, "duplicate-ready")) announce(run, a, 1);
            else if (!strcmp(mode, "second-ready")) announce(run, b, 1);
            else if (!strcmp(mode, "send-trunc-after-grant")) {
                char oversized[LIMIT + 1] = {0};
                require(!send_packet(oversized, sizeof(oversized)));
            } else if (!strcmp(mode, "send-scm-rights-after-grant")) require(!send_rights(1));
            else if (!strcmp(mode, "send-broken-after-grant")) require(!send_packet("{", 1));
            else require(!strcmp(mode, "wait-for-cancel"));
            receive_frame(run, a, "cancel", NULL);
            return 0;
        }
        announce(run, a, -1);
    }
    return 0;
}

int main(int argc, char **argv, char **envp) {
    if (argc == 9 && (!strcmp(argv[1], "run-model") || !strcmp(argv[1], "eval-model")))
        return scenario(argv, envp);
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
