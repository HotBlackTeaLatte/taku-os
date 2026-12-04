#if defined(__APPLE__)
#define _DARWIN_C_SOURCE
#else
#define _GNU_SOURCE
#endif

#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

#ifdef __linux__
#include <sys/prctl.h>
#endif

#define KEY_HEX_LEN 64
#define MAX_HEADER_BYTES 65536
#define IO_BUF_BYTES 16384
#define MAX_ACTIVE_WORKERS 64
#define HEADER_TIMEOUT_SEC 15

static char g_key[KEY_HEX_LEN + 1];
static struct sockaddr_in g_upstream_addr;
static volatile sig_atomic_t g_stop = 0;

static pthread_mutex_t g_worker_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_active_workers = 0;

static void on_stop_signal(int sig) {
    (void)sig;
    g_stop = 1;
}

static int is_lower_hex(int ch) {
    return (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f');
}

static int ct_equal_64(const char *candidate, size_t len, const char *expected) {
    volatile unsigned char diff = (len == KEY_HEX_LEN) ? 0u : 1u;
    for (size_t i = 0; i < KEY_HEX_LEN; i++) {
        unsigned char c = (i < len) ? (unsigned char)candidate[i] : 0u;
        diff |= (unsigned char)(c ^ (unsigned char)expected[i]);
    }
    return diff == 0u;
}

static int load_key_file(const char *path) {
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) {
        fprintf(stderr, "taku-magpie-gate: cannot open key file %s: %s\n", path, strerror(errno));
        return -1;
    }
    char buf[128];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    int saved = errno;
    close(fd);
    if (n < 0) {
        fprintf(stderr, "taku-magpie-gate: cannot read key file %s: %s\n", path, strerror(saved));
        return -1;
    }
    buf[n] = '\0';
    size_t len = (size_t)n;
    while (len > 0 && (buf[len - 1] == '\n' || buf[len - 1] == '\r' || buf[len - 1] == ' ' || buf[len - 1] == '\t')) {
        len--;
    }
    if (len != KEY_HEX_LEN) {
        fprintf(stderr, "taku-magpie-gate: invalid key length (%zu, expected %d)\n", len, KEY_HEX_LEN);
        return -1;
    }
    for (size_t i = 0; i < KEY_HEX_LEN; i++) {
        if (!is_lower_hex((unsigned char)buf[i])) {
            fprintf(stderr, "taku-magpie-gate: invalid key format (must be 64 lowercase hex chars)\n");
            return -1;
        }
    }
    memcpy(g_key, buf, KEY_HEX_LEN);
    g_key[KEY_HEX_LEN] = '\0';
    return 0;
}

static int parse_loopback_v4(const char *spec, struct sockaddr_in *out) {
    const char *colon = strchr(spec, ':');
    if (!colon || strchr(colon + 1, ':') != NULL) {
        return -1;
    }
    size_t host_len = (size_t)(colon - spec);
    if (host_len == 0 || host_len >= INET_ADDRSTRLEN) {
        return -1;
    }
    char host[INET_ADDRSTRLEN];
    memcpy(host, spec, host_len);
    host[host_len] = '\0';

    struct in_addr ip;
    if (inet_pton(AF_INET, host, &ip) != 1) {
        return -1;
    }
    if (ntohl(ip.s_addr) != INADDR_LOOPBACK) {
        return -1;
    }

    char *end = NULL;
    errno = 0;
    long port = strtol(colon + 1, &end, 10);
    if (errno != 0 || end == colon + 1 || *end != '\0' || port < 1024 || port > 65535) {
        return -1;
    }

    memset(out, 0, sizeof(*out));
    out->sin_family = AF_INET;
    out->sin_addr = ip;
    out->sin_port = htons((uint16_t)port);
    return 0;
}

static int write_all(int fd, const void *data, size_t len) {
    const unsigned char *p = (const unsigned char *)data;
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = send(fd, p + sent, len - sent, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        sent += (size_t)n;
    }
    return 0;
}

static void send_json_error(int fd, int status, const char *reason, const char *msg) {
    char body[160];
    int blen = snprintf(body, sizeof(body), "{\"error\":\"%s\"}\n", msg);
    if (blen < 0 || (size_t)blen >= sizeof(body)) return;
    char resp[512];
    int rlen = snprintf(
        resp, sizeof(resp),
        "HTTP/1.1 %d %s\r\n"
        "Content-Type: application/json; charset=utf-8\r\n"
        "Content-Length: %d\r\n"
        "Connection: close\r\n"
        "\r\n"
        "%s",
        status, reason, blen, body);
    if (rlen > 0 && (size_t)rlen < sizeof(resp)) {
        (void)write_all(fd, resp, (size_t)rlen);
    }
}

static int set_socket_timeout(int fd, int seconds) {
    struct timeval tv;
    tv.tv_sec = seconds;
    tv.tv_usec = 0;
    if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv)) < 0) return -1;
    if (setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv)) < 0) return -1;
    return 0;
}

static void set_nodelay(int fd) {
    int one = 1;
    (void)setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
}

static int header_name_eq(const char *name, size_t len, const char *target) {
    size_t tlen = strlen(target);
    return len == tlen && strncasecmp(name, target, len) == 0;
}

static int is_stripped_header(const char *name, size_t len) {
    return header_name_eq(name, len, "authorization") ||
           header_name_eq(name, len, "x-api-key") ||
           header_name_eq(name, len, "connection") ||
           header_name_eq(name, len, "proxy-connection") ||
           header_name_eq(name, len, "keep-alive") ||
           header_name_eq(name, len, "forwarded") ||
           header_name_eq(name, len, "x-forwarded-for") ||
           header_name_eq(name, len, "x-real-ip") ||
           header_name_eq(name, len, "cf-connecting-ip") ||
           header_name_eq(name, len, "true-client-ip") ||
           header_name_eq(name, len, "tailscale-user-login");
}

static int contains_ctl_or_space(const char *s, size_t len) {
    for (size_t i = 0; i < len; i++) {
        unsigned char c = (unsigned char)s[i];
        if (c <= 0x20 || c >= 0x7f) return 1;
    }
    return 0;
}

static void trim_ows(const char **ptr, size_t *len) {
    const char *s = *ptr;
    size_t n = *len;
    while (n > 0 && (s[0] == ' ' || s[0] == '\t')) {
        s++;
        n--;
    }
    while (n > 0 && (s[n - 1] == ' ' || s[n - 1] == '\t')) {
        n--;
    }
    *ptr = s;
    *len = n;
}

static int parse_uint64_decimal(const char *s, size_t len, uint64_t *out) {
    if (len == 0 || len > 20) return -1;
    uint64_t v = 0;
    for (size_t i = 0; i < len; i++) {
        if (s[i] < '0' || s[i] > '9') return -1;
        uint64_t d = (uint64_t)(s[i] - '0');
        if (v > (UINT64_MAX - d) / 10u) return -1;
        v = v * 10u + d;
    }
    *out = v;
    return 0;
}

static int validate_request_line(const char *line, size_t len) {
    const char *sp1 = memchr(line, ' ', len);
    if (!sp1 || sp1 == line) return -1;
    size_t mlen = (size_t)(sp1 - line);
    const char *rest = sp1 + 1;
    size_t rlen = len - mlen - 1;
    const char *sp2 = memchr(rest, ' ', rlen);
    if (!sp2 || sp2 == rest) return -1;
    size_t tlen = (size_t)(sp2 - rest);
    const char *ver = sp2 + 1;
    size_t vlen = rlen - tlen - 1;

    if (mlen > 16) return -1;
    for (size_t i = 0; i < mlen; i++) {
        if (line[i] < 'A' || line[i] > 'Z') return -1;
    }
    if (rest[0] != '/') return -1;
    for (size_t i = 0; i < tlen; i++) {
        unsigned char c = (unsigned char)rest[i];
        if (c <= 0x20 || c >= 0x7f) return -1;
    }
    if (vlen != 8 || memcmp(ver, "HTTP/1.", 7) != 0 || (ver[7] != '0' && ver[7] != '1')) {
        return -1;
    }
    return 0;
}

struct chunk_tracker {
    int state; /* 0: size line, 1: chunk data, 2: data CR, 3: data LF, 4: trailer line, 5: done, -1: err */
    uint64_t remaining;
    int saw_hex;
    int in_ext;
    int line_has_bytes;
};

static void chunk_tracker_init(struct chunk_tracker *ct) {
    memset(ct, 0, sizeof(*ct));
}

static int hex_val(unsigned char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
    if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
    return -1;
}

static int chunk_tracker_feed(struct chunk_tracker *ct, const unsigned char *data, size_t len) {
    for (size_t i = 0; i < len; i++) {
        unsigned char c = data[i];
        switch (ct->state) {
            case 0: /* reading chunk size until \r\n */
                if (c == '\r') {
                    if (!ct->saw_hex) { ct->state = -1; return -1; }
                    ct->state = 6; /* expect LF after size CR */
                } else if (c == ';') {
                    ct->in_ext = 1;
                } else if (!ct->in_ext) {
                    if (c == ' ' || c == '\t') {
                        /* optional whitespace before ; or CR */
                    } else {
                        int hv = hex_val(c);
                        if (hv < 0) { ct->state = -1; return -1; }
                        if (ct->remaining > (UINT64_MAX >> 4)) { ct->state = -1; return -1; }
                        ct->remaining = (ct->remaining << 4) | (uint64_t)hv;
                        ct->saw_hex = 1;
                    }
                }
                break;
            case 6: /* LF after chunk size */
                if (c != '\n') { ct->state = -1; return -1; }
                ct->saw_hex = 0;
                ct->in_ext = 0;
                if (ct->remaining == 0) {
                    ct->line_has_bytes = 0;
                    ct->state = 4; /* trailers */
                } else {
                    ct->state = 1; /* chunk data */
                }
                break;
            case 1: /* chunk payload bytes */
                ct->remaining--;
                if (ct->remaining == 0) ct->state = 2;
                break;
            case 2: /* CR after chunk payload */
                if (c != '\r') { ct->state = -1; return -1; }
                ct->state = 3;
                break;
            case 3: /* LF after chunk payload */
                if (c != '\n') { ct->state = -1; return -1; }
                ct->remaining = 0;
                ct->state = 0;
                break;
            case 4: /* trailer line or final empty line */
                if (c == '\r') {
                    ct->state = 7;
                } else {
                    ct->line_has_bytes = 1;
                }
                break;
            case 7: /* LF ending trailer line */
                if (c != '\n') { ct->state = -1; return -1; }
                if (!ct->line_has_bytes) {
                    ct->state = 5; /* done */
                } else {
                    ct->line_has_bytes = 0;
                    ct->state = 4;
                }
                break;
            case 5:
                return 1;
            default:
                return -1;
        }
    }
    return ct->state == 5 ? 1 : 0;
}

static int connect_upstream(void) {
    for (int attempt = 0; attempt < 5; attempt++) {
        int fd = socket(AF_INET, SOCK_STREAM, 0);
        if (fd < 0) return -1;
        set_socket_timeout(fd, 5);
        set_nodelay(fd);
        if (connect(fd, (const struct sockaddr *)&g_upstream_addr, sizeof(g_upstream_addr)) == 0) {
            return fd;
        }
        int err = errno;
        close(fd);
        if (err != ECONNREFUSED || g_stop) return -1;
        struct timespec ts = {0, 100 * 1000 * 1000};
        nanosleep(&ts, NULL);
    }
    return -1;
}

static void handle_client(int client_fd) {
    char *raw = malloc(MAX_HEADER_BYTES + 1);
    char *fwd = malloc(MAX_HEADER_BYTES + 256);
    unsigned char *io = malloc(IO_BUF_BYTES);
    int upstream_fd = -1;
    if (!raw || !fwd || !io) {
        send_json_error(client_fd, 503, "Service Unavailable", "Out of memory");
        goto cleanup;
    }

    set_nodelay(client_fd);
    set_socket_timeout(client_fd, HEADER_TIMEOUT_SEC);

    size_t total = 0;
    size_t header_end = 0;
    while (total < MAX_HEADER_BYTES) {
        ssize_t n = recv(client_fd, raw + total, MAX_HEADER_BYTES - total, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            goto cleanup;
        }
        if (n == 0) goto cleanup;
        total += (size_t)n;
        raw[total] = '\0';
        char *marker = strstr(raw, "\r\n\r\n");
        if (marker != NULL) {
            header_end = (size_t)(marker - raw) + 4;
            break;
        }
    }
    if (header_end == 0) {
        send_json_error(client_fd, 431, "Request Header Fields Too Large", "Headers too large");
        goto cleanup;
    }

    /* Reject NUL bytes anywhere in request headers. */
    if (memchr(raw, '\0', header_end) != NULL) {
        send_json_error(client_fd, 400, "Bad Request", "Bad Request");
        goto cleanup;
    }

    char *first_crlf = strstr(raw, "\r\n");
    if (!first_crlf || (size_t)(first_crlf - raw) >= header_end) {
        send_json_error(client_fd, 400, "Bad Request", "Bad Request");
        goto cleanup;
    }
    size_t req_line_len = (size_t)(first_crlf - raw);
    if (memchr(raw, '\n', req_line_len) != NULL || validate_request_line(raw, req_line_len) != 0) {
        send_json_error(client_fd, 400, "Bad Request", "Bad Request");
        goto cleanup;
    }

    size_t fwd_len = 0;
    memcpy(fwd + fwd_len, raw, req_line_len + 2);
    fwd_len += req_line_len + 2;

    const char *bearer = NULL;
    size_t bearer_len = 0;
    const char *api_key = NULL;
    size_t api_key_len = 0;
    int auth_conflict = 0;

    int has_cl = 0;
    uint64_t content_length = 0;
    int is_chunked = 0;

    const char *cursor = first_crlf + 2;
    const char *headers_limit = raw + header_end - 2; /* points at final \r\n */
    while (cursor < headers_limit) {
        const char *eol = strstr(cursor, "\r\n");
        if (!eol || eol > headers_limit) {
            send_json_error(client_fd, 400, "Bad Request", "Bad Request");
            goto cleanup;
        }
        size_t line_len = (size_t)(eol - cursor);
        if (memchr(cursor, '\n', line_len) != NULL) {
            send_json_error(client_fd, 400, "Bad Request", "Bad Request");
            goto cleanup;
        }
        const char *colon = memchr(cursor, ':', line_len);
        if (!colon || colon == cursor) {
            send_json_error(client_fd, 400, "Bad Request", "Bad Request");
            goto cleanup;
        }
        const char *name = cursor;
        size_t name_len = (size_t)(colon - cursor);
        for (size_t i = 0; i < name_len; i++) {
            unsigned char c = (unsigned char)name[i];
            if (c <= 0x20 || c >= 0x7f) {
                send_json_error(client_fd, 400, "Bad Request", "Bad Request");
                goto cleanup;
            }
        }
        const char *val = colon + 1;
        size_t val_len = line_len - name_len - 1;
        trim_ows(&val, &val_len);

        if (header_name_eq(name, name_len, "authorization")) {
            if (val_len <= 7 || strncasecmp(val, "Bearer ", 7) != 0) {
                auth_conflict = 1;
            } else {
                const char *tok = val + 7;
                size_t tlen = val_len - 7;
                trim_ows(&tok, &tlen);
                if (tlen == 0 || contains_ctl_or_space(tok, tlen)) {
                    auth_conflict = 1;
                } else if (bearer == NULL) {
                    bearer = tok;
                    bearer_len = tlen;
                } else if (bearer_len != tlen || memcmp(bearer, tok, tlen) != 0) {
                    auth_conflict = 1;
                }
            }
        } else if (header_name_eq(name, name_len, "x-api-key")) {
            if (val_len == 0 || contains_ctl_or_space(val, val_len)) {
                auth_conflict = 1;
            } else if (api_key == NULL) {
                api_key = val;
                api_key_len = val_len;
            } else if (api_key_len != val_len || memcmp(api_key, val, val_len) != 0) {
                auth_conflict = 1;
            }
        } else if (header_name_eq(name, name_len, "content-length")) {
            uint64_t parsed = 0;
            if (parse_uint64_decimal(val, val_len, &parsed) != 0) {
                send_json_error(client_fd, 400, "Bad Request", "Invalid Content-Length");
                goto cleanup;
            }
            if (has_cl && content_length != parsed) {
                send_json_error(client_fd, 400, "Bad Request", "Conflicting Content-Length");
                goto cleanup;
            }
            has_cl = 1;
            content_length = parsed;
        } else if (header_name_eq(name, name_len, "transfer-encoding")) {
            /* Only accept chunked transfer encoding; reject ambiguous TE headers. */
            if (header_name_eq(val, val_len, "chunked")) {
                is_chunked = 1;
            } else {
                send_json_error(client_fd, 400, "Bad Request", "Unsupported Transfer-Encoding");
                goto cleanup;
            }
        }

        if (!is_stripped_header(name, name_len)) {
            if (fwd_len + line_len + 2 > MAX_HEADER_BYTES) {
                send_json_error(client_fd, 431, "Request Header Fields Too Large", "Headers too large");
                goto cleanup;
            }
            memcpy(fwd + fwd_len, cursor, line_len + 2);
            fwd_len += line_len + 2;
        }
        cursor = eol + 2;
    }

    if (has_cl && is_chunked) {
        send_json_error(client_fd, 400, "Bad Request", "Conflicting framing headers");
        goto cleanup;
    }

    if (auth_conflict ||
        (bearer != NULL && api_key != NULL && (bearer_len != api_key_len || memcmp(bearer, api_key, bearer_len) != 0))) {
        send_json_error(client_fd, 401, "Unauthorized", "Unauthorized");
        goto cleanup;
    }

    const char *presented = bearer != NULL ? bearer : api_key;
    size_t presented_len = bearer != NULL ? bearer_len : api_key_len;
    if (presented == NULL || !ct_equal_64(presented, presented_len, g_key)) {
        send_json_error(client_fd, 401, "Unauthorized", "Unauthorized");
        goto cleanup;
    }

    static const char kInjected[] = "Authorization: Bearer taku-android\r\nConnection: close\r\n\r\n";
    memcpy(fwd + fwd_len, kInjected, sizeof(kInjected) - 1);
    fwd_len += sizeof(kInjected) - 1;

    upstream_fd = connect_upstream();
    if (upstream_fd < 0) {
        send_json_error(client_fd, 502, "Bad Gateway", "Local Magpie unavailable");
        goto cleanup;
    }

    /* Clear timeouts for long-lived inference / SSE responses. */
    set_socket_timeout(client_fd, 0);
    set_socket_timeout(upstream_fd, 0);

    if (write_all(upstream_fd, fwd, fwd_len) != 0) {
        send_json_error(client_fd, 502, "Bad Gateway", "Upstream write failed");
        goto cleanup;
    }

    size_t extra_len = total - header_end;
    uint64_t remaining_cl = has_cl ? content_length : 0;
    struct chunk_tracker chunked;
    chunk_tracker_init(&chunked);
    int body_done = (!has_cl && !is_chunked) || (has_cl && remaining_cl == 0);

    if (extra_len > 0 && !body_done) {
        size_t to_send = extra_len;
        if (has_cl && (uint64_t)to_send > remaining_cl) {
            to_send = (size_t)remaining_cl;
        }
        if (to_send > 0) {
            if (write_all(upstream_fd, raw + header_end, to_send) != 0) goto cleanup;
            if (has_cl) {
                remaining_cl -= (uint64_t)to_send;
                if (remaining_cl == 0) body_done = 1;
            } else if (is_chunked) {
                int rc = chunk_tracker_feed(&chunked, (const unsigned char *)(raw + header_end), to_send);
                if (rc < 0) goto cleanup;
                if (rc > 0) body_done = 1;
            }
        }
    }

    int watch_client_read = 1;
    for (;;) {
        struct pollfd fds[2];
        fds[0].fd = upstream_fd;
        fds[0].events = POLLIN;
        fds[0].revents = 0;
        fds[1].fd = client_fd;
        fds[1].events = watch_client_read ? POLLIN : 0;
        fds[1].revents = 0;

        int ready = poll(fds, 2, 1000);
        if (ready < 0) {
            if (errno == EINTR) {
                if (g_stop) break;
                continue;
            }
            break;
        }
        if (ready == 0) {
            if (g_stop) break;
            continue;
        }

        if (fds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t n = recv(upstream_fd, io, IO_BUF_BYTES, 0);
            if (n > 0) {
                if (write_all(client_fd, io, (size_t)n) != 0) break;
            } else if (n == 0) {
                break;
            } else if (errno != EINTR) {
                break;
            }
        }

        if (fds[1].revents & (POLLERR | POLLNVAL)) {
            break;
        }
        if (fds[1].revents & (POLLIN | POLLHUP)) {
            if (!body_done) {
                size_t want = IO_BUF_BYTES;
                if (has_cl && remaining_cl < (uint64_t)want) {
                    want = (size_t)remaining_cl;
                }
                ssize_t n = recv(client_fd, io, want, 0);
                if (n <= 0) {
                    if (n < 0 && errno == EINTR) continue;
                    break;
                }
                if (write_all(upstream_fd, io, (size_t)n) != 0) break;
                if (has_cl) {
                    remaining_cl -= (uint64_t)n;
                    if (remaining_cl == 0) body_done = 1;
                } else if (is_chunked) {
                    int rc = chunk_tracker_feed(&chunked, io, (size_t)n);
                    if (rc < 0) break;
                    if (rc > 0) body_done = 1;
                }
            } else {
                /* Body already forwarded; check for client disconnect/cancel. */
                unsigned char probe;
                ssize_t n = recv(client_fd, &probe, 1, MSG_PEEK | MSG_DONTWAIT);
                if (n == 0) {
                    break;
                } else if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
                    break;
                } else if (n > 0) {
                    /* Unexpected trailing/pipelined bytes after Connection: close request; stop polling client read. */
                    watch_client_read = 0;
                }
            }
        }
    }

cleanup:
    if (upstream_fd >= 0) close(upstream_fd);
    close(client_fd);
    free(io);
    free(fwd);
    free(raw);
}

struct worker_arg {
    int client_fd;
};

static void *worker_main(void *ptr) {
    struct worker_arg *arg = (struct worker_arg *)ptr;
    int fd = arg->client_fd;
    free(arg);

    handle_client(fd);

    pthread_mutex_lock(&g_worker_mu);
    g_active_workers--;
    pthread_mutex_unlock(&g_worker_mu);
    return NULL;
}

static pid_t spawn_child(char **argv) {
    pid_t pid = fork();
    if (pid < 0) return -1;
    if (pid == 0) {
#ifdef __linux__
        (void)prctl(PR_SET_PDEATHSIG, SIGTERM);
        if (getppid() == 1) _exit(1);
#endif
        execv(argv[0], argv);
        fprintf(stderr, "taku-magpie-gate: execv(%s) failed: %s\n", argv[0], strerror(errno));
        _exit(127);
    }
    return pid;
}

int main(int argc, char **argv) {
    const char *listen_spec = getenv("TAKU_MAGPIE_GATE_LISTEN");
    const char *upstream_spec = getenv("TAKU_MAGPIE_GATE_UPSTREAM");
    const char *key_path = getenv("TAKU_MAGPIE_GATE_KEY_FILE");
    if (!listen_spec || !*listen_spec) listen_spec = "127.0.0.1:3425";
    if (!upstream_spec || !*upstream_spec) upstream_spec = "127.0.0.1:3427";
    if (!key_path || !*key_path) key_path = "/data/local/agentos/magpie/gateway.key";

    struct sockaddr_in listen_addr;
    if (parse_loopback_v4(listen_spec, &listen_addr) != 0) {
        fprintf(stderr, "taku-magpie-gate: invalid IPv4 loopback listen address: %s\n", listen_spec);
        return 2;
    }
    if (parse_loopback_v4(upstream_spec, &g_upstream_addr) != 0) {
        fprintf(stderr, "taku-magpie-gate: invalid IPv4 loopback upstream address: %s\n", upstream_spec);
        return 2;
    }
    if (load_key_file(key_path) != 0) {
        return 1;
    }

    signal(SIGPIPE, SIG_IGN);
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_stop_signal;
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);

    int listen_fd = socket(AF_INET, SOCK_STREAM, 0);
    if (listen_fd < 0) {
        perror("taku-magpie-gate: socket");
        return 1;
    }
    int one = 1;
    (void)setsockopt(listen_fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    int flags = fcntl(listen_fd, F_GETFD);
    if (flags >= 0) (void)fcntl(listen_fd, F_SETFD, flags | FD_CLOEXEC);

    if (bind(listen_fd, (const struct sockaddr *)&listen_addr, sizeof(listen_addr)) != 0) {
        perror("taku-magpie-gate: bind");
        close(listen_fd);
        return 1;
    }
    if (listen(listen_fd, 64) != 0) {
        perror("taku-magpie-gate: listen");
        close(listen_fd);
        return 1;
    }

    pid_t child = -1;
    if (argc > 1) {
        child = spawn_child(&argv[1]);
        if (child < 0) {
            perror("taku-magpie-gate: fork");
            close(listen_fd);
            return 1;
        }
    }

    int exit_code = 0;
    while (!g_stop) {
        if (child > 0) {
            int st = 0;
            pid_t done = waitpid(child, &st, WNOHANG);
            if (done == child) {
                child = -1;
                exit_code = WIFEXITED(st) ? WEXITSTATUS(st) : 1;
                if (exit_code == 0) exit_code = 1;
                break;
            }
        }

        struct pollfd pfd;
        pfd.fd = listen_fd;
        pfd.events = POLLIN;
        pfd.revents = 0;
        int rc = poll(&pfd, 1, 250);
        if (rc <= 0) continue;

        int client_fd = accept(listen_fd, NULL, NULL);
        if (client_fd < 0) continue;
        int cflags = fcntl(client_fd, F_GETFD);
        if (cflags >= 0) (void)fcntl(client_fd, F_SETFD, cflags | FD_CLOEXEC);

        pthread_mutex_lock(&g_worker_mu);
        if (g_active_workers >= MAX_ACTIVE_WORKERS) {
            pthread_mutex_unlock(&g_worker_mu);
            send_json_error(client_fd, 503, "Service Unavailable", "Too many concurrent requests");
            close(client_fd);
            continue;
        }
        g_active_workers++;
        pthread_mutex_unlock(&g_worker_mu);

        struct worker_arg *arg = malloc(sizeof(*arg));
        if (!arg) {
            pthread_mutex_lock(&g_worker_mu);
            g_active_workers--;
            pthread_mutex_unlock(&g_worker_mu);
            close(client_fd);
            continue;
        }
        arg->client_fd = client_fd;

        pthread_t tid;
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        if (pthread_create(&tid, &attr, worker_main, arg) != 0) {
            pthread_attr_destroy(&attr);
            free(arg);
            pthread_mutex_lock(&g_worker_mu);
            g_active_workers--;
            pthread_mutex_unlock(&g_worker_mu);
            close(client_fd);
            continue;
        }
        pthread_attr_destroy(&attr);
    }

    close(listen_fd);
    if (child > 0) {
        kill(child, SIGTERM);
        for (int i = 0; i < 30; i++) {
            int st = 0;
            if (waitpid(child, &st, WNOHANG) == child) {
                child = -1;
                break;
            }
            struct timespec ts = {0, 100 * 1000 * 1000};
            nanosleep(&ts, NULL);
        }
        if (child > 0) {
            kill(child, SIGKILL);
            (void)waitpid(child, NULL, 0);
        }
    }
    return exit_code;
}
