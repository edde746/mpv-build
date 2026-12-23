// Behavioral regression for certificate checks and dropped connections in the
// OpenSSL TLS backend, whose connection setup ffmpeg patch 0035 (read-ahead)
// changes, linked by test_tls_numeric_host.sh against a minimal host build of
// the patched FFmpeg with OpenSSL: https:// URLs read through the real
// libavformat http, tls and tcp protocols, with the test CA as ca_file, from
// TLS servers on 127.0.0.1 and ::1 that this file runs.
//
// Before n8.0.4 upstream checked the peer's identity only for a host that is a
// name: https://<IP>/ took any certificate the CA had signed. What must hold:
//   - with verification on, an IPv4 or IPv6 literal matches only an IP
//     address in the certificate's subjectAltName: a certificate for a name,
//     or for another address, fails the handshake as a verification error;
//   - a name still matches a DNS name and nothing else, as before;
//   - verifyhost overrides the host checked, a name or an unbracketed IPv6
//     literal alike, whatever the URL's host;
//   - with verification off every certificate is still accepted;
//   - a body cut off without a close_notify goes on over a new connection.
#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

#include <openssl/err.h>
#include <openssl/ssl.h>

#include <libavformat/avio.h>
#include <libavutil/dict.h>
#include <libavutil/error.h>
#include <libavutil/log.h>

static const char *certs;
static int failures;

#define SIZE 400000
#define CUT  100000     // where /cut drops the connection
static atomic_int nb_conns, nb_cuts;

static uint8_t resource_byte(uint32_t i)
{
    return (uint8_t)((i * 2654435761u) >> 13 ^ (i >> 16));
}

// ---------------------------------------------------------------- server

static int send_range(SSL *ssl, uint32_t from, uint32_t to)
{
    uint8_t buf[8192];
    while (from < to) {
        int n = to - from < sizeof(buf) ? to - from : sizeof(buf);
        for (int i = 0; i < n; i++)
            buf[i] = resource_byte(from + i);
        if (SSL_write(ssl, buf, n) <= 0)
            return -1;
        from += n;
    }
    return 0;
}

// The requests for /cut, a resource of SIZE bytes read by ranges
// over a connection that stays open. Returns 1 to drop the connection.
static int serve_ranges(SSL *ssl, char *head)
{
    do {
        uint32_t start = 0, end = SIZE;
        char *r = strstr(head, "\r\nRange: bytes="), reply[256];
        if (r) {
            char *p;
            start = strtoul(r + 15, &p, 10);
            if (*p == '-' && p[1] >= '0' && p[1] <= '9')
                end = strtoul(p + 1, NULL, 10) + 1;
            if (end > SIZE)
                end = SIZE;
        }
        int cut = !nb_cuts;
        int n = snprintf(reply, sizeof(reply), "HTTP/1.1 206 Partial Content\r\nAccept-Ranges: bytes\r\n"
                         "Content-Length: %u\r\nContent-Range: bytes %u-%u/%d\r\n\r\n",
                         end - start, start, end - 1, SIZE);
        if (SSL_write(ssl, reply, n) <= 0)
            return 0;
        if (cut) {
            send_range(ssl, start, CUT);
            nb_cuts++;
            return 1;
        }
        if (send_range(ssl, start, end) < 0)
            return 0;
        int have = 0;
        do {
            n = SSL_read(ssl, head + have, 4095 - have);
            if (n <= 0)
                return 0;
            have += n;
            head[have] = 0;
        } while (!strstr(head, "\r\n\r\n"));
    } while (1);
}

// One server per leaf certificate, listening on 127.0.0.1 and ::1 at the same
// port. It answers every request on a connection that completes the handshake
// with a two-byte body, but for /cut.
struct server {
    const char *name;
    SSL_CTX *ctx;
    int fd[2];
    int port;
};

static void *serve(void *arg)
{
    struct server *s = arg;
    struct pollfd pfd[2] = { { .fd = s->fd[0], .events = POLLIN }, { .fd = s->fd[1], .events = POLLIN } };
    for (;;) {
        if (poll(pfd, 2, -1) < 0)
            continue;
        for (int i = 0; i < 2; i++) {
            if (!(pfd[i].revents & POLLIN))
                continue;
            int fd = accept(s->fd[i], NULL, NULL);
            if (fd < 0)
                continue;
            struct timeval tv = { .tv_sec = 5 };
            setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
            setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
            SSL *ssl = SSL_new(s->ctx);
            SSL_set_fd(ssl, fd);
            nb_conns++;
            if (SSL_accept(ssl) == 1) {
                char head[4096];
                size_t have = 0;
                while (have < sizeof(head) - 1) {
                    int n = SSL_read(ssl, head + have, sizeof(head) - 1 - have);
                    if (n <= 0)
                        break;
                    have += n;
                    head[have] = 0;
                    if (strstr(head, "\r\n\r\n") && strncmp(head, "GET / ", 6)) {
                        if (!serve_ranges(ssl, head))
                            SSL_shutdown(ssl);
                        break;
                    }
                    if (strstr(head, "\r\n\r\n")) {
                        static const char reply[] = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n"
                                                    "Connection: close\r\n\r\nok";
                        SSL_write(ssl, reply, sizeof(reply) - 1);
                        SSL_shutdown(ssl);
                        break;
                    }
                }
            }
            SSL_free(ssl);
            ERR_clear_error();
            close(fd);
        }
    }
    return NULL;
}

static int listen_on(int family, int port)
{
    int fd = socket(family, SOCK_STREAM, 0), one = 1;
    struct sockaddr_storage ss = { 0 };
    socklen_t len;
    if (fd < 0)
        return -1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    if (family == AF_INET) {
        struct sockaddr_in *a = (struct sockaddr_in *)&ss;
        a->sin_family = AF_INET;
        a->sin_port = htons(port);
        a->sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        len = sizeof(*a);
    } else {
        struct sockaddr_in6 *a = (struct sockaddr_in6 *)&ss;
        a->sin6_family = AF_INET6;
        a->sin6_port = htons(port);
        a->sin6_addr = in6addr_loopback;
        setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &one, sizeof(one));
        len = sizeof(*a);
    }
    if (bind(fd, (struct sockaddr *)&ss, len) < 0 || listen(fd, 16) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static void start(struct server *s)
{
    char cert[1024], key[1024];
    snprintf(cert, sizeof(cert), "%s/%s.pem", certs, s->name);
    snprintf(key, sizeof(key), "%s/%s.key", certs, s->name);
    s->ctx = SSL_CTX_new(TLS_server_method());
    if (!s->ctx || SSL_CTX_use_certificate_chain_file(s->ctx, cert) != 1 ||
        SSL_CTX_use_PrivateKey_file(s->ctx, key, SSL_FILETYPE_PEM) != 1) {
        fprintf(stderr, "cannot load %s and %s\n", cert, key);
        ERR_print_errors_fp(stderr);
        exit(1);
    }
    // The IPv4 socket takes an ephemeral port; ::1 needs the same one, which
    // another process may hold, so try a few.
    for (int attempt = 0; attempt < 32; attempt++) {
        struct sockaddr_in a;
        socklen_t len = sizeof(a);
        s->fd[0] = listen_on(AF_INET, 0);
        if (s->fd[0] < 0 || getsockname(s->fd[0], (struct sockaddr *)&a, &len) < 0) {
            perror("listen on 127.0.0.1");
            exit(1);
        }
        s->port = ntohs(a.sin_port);
        s->fd[1] = listen_on(AF_INET6, s->port);
        if (s->fd[1] >= 0)
            break;
        if (errno != EADDRINUSE) {
            perror("listen on ::1");
            exit(1);
        }
        close(s->fd[0]);
    }
    if (s->fd[1] < 0) {
        fprintf(stderr, "no port free on both 127.0.0.1 and ::1\n");
        exit(1);
    }
    pthread_t th;
    pthread_create(&th, NULL, serve, s);
    pthread_detach(th);
}

// ---------------------------------------------------------------- client

static char log_buf[16384];
static size_t log_len;

static void log_cb(void *avcl, int level, const char *fmt, va_list vl)
{
    if (level > AV_LOG_WARNING || log_len >= sizeof(log_buf) - 1)
        return;
    int n = vsnprintf(log_buf + log_len, sizeof(log_buf) - log_len, fmt, vl);
    if (n > 0)
        log_len += (size_t)n < sizeof(log_buf) - log_len ? (size_t)n : sizeof(log_buf) - 1 - log_len;
}

enum outcome { READ_OK, VERIFY_FAILED };

struct test_case {
    const char *what;
    struct server *server;
    const char *host;       // as the URL spells it
    int verify;
    const char *verifyhost; // NULL: the URL's host
    enum outcome expect;
};

// Reads https://<host>:<port>/. Returns 0 when the body arrived, else the
// error, with the error lines libavformat logged in log_buf.
static int fetch(const struct test_case *t)
{
    char url[256], ca[1024];
    AVDictionary *opts = NULL;
    AVIOContext *io = NULL;
    unsigned char body[2];
    int ret;

    snprintf(url, sizeof(url), "https://%s:%d/", t->host, t->server->port);
    snprintf(ca, sizeof(ca), "%s/ca.pem", certs);
    av_dict_set(&opts, "tls_verify", t->verify ? "1" : "0", 0);
    av_dict_set(&opts, "ca_file", ca, 0);
    if (t->verifyhost)
        av_dict_set(&opts, "verifyhost", t->verifyhost, 0);
    av_dict_set(&opts, "rw_timeout", "5000000", 0);

    log_len = 0;
    log_buf[0] = 0;
    ret = avio_open2(&io, url, AVIO_FLAG_READ, NULL, &opts);
    av_dict_free(&opts);
    if (ret < 0)
        return ret;
    ret = avio_read(io, body, 2);
    avio_closep(&io);
    if (ret != 2 || memcmp(body, "ok", 2))
        return ret < 0 ? ret : AVERROR_INVALIDDATA;
    return 0;
}

// Whether libavformat's error lines carry OpenSSL's certificate verification
// failure: its text, or its code alone from an OpenSSL built with no-err, as
// the apple and android builds are (ERR_LIB_SSL, SSL_R_CERTIFICATE_VERIFY_FAILED).
static int verify_failed(void)
{
    return strstr(log_buf, "certificate verify failed") || strstr(log_buf, ":0A000086:");
}

static void run(const struct test_case *t)
{
    int ret = fetch(t);
    const char *verdict;
    if (t->expect == READ_OK) {
        verdict = ret ? "FAIL" : "ok";
    } else {
        // The handshake has to end on the certificate, not on anything else.
        verdict = !ret ? "FAIL" : verify_failed() ? "ok" : "FAIL";
    }
    printf("%-4s  %-58s %s\n", verdict, t->what,
           !ret ? "read" : verify_failed() ? "certificate verify failed" : av_err2str(ret));
    if (strcmp(verdict, "ok")) {
        failures++;
        if (log_len)
            printf("      libavformat: %s", log_buf);
    }
}

// The server closes the socket 100000 bytes into the body.
static void test_dropped(const struct server *s)
{
    static uint8_t buf[SIZE];
    char url[256];
    AVDictionary *opts = NULL;
    AVIOContext *io = NULL;
    snprintf(url, sizeof(url), "https://127.0.0.1:%d/cut", s->port);
    av_dict_set(&opts, "rw_timeout", "5000000", 0);
    av_dict_set(&opts, "reconnect", "1", 0);
    nb_conns = 0;
    log_len = 0;
    log_buf[0] = 0;
    int ret = avio_open2(&io, url, AVIO_FLAG_READ, NULL, &opts), right = 0;
    av_dict_free(&opts);
    if (ret >= 0) {
        ret = avio_read(io, buf, SIZE);
        for (right = 0; right < ret && buf[right] == resource_byte(right);)
            right++;
        avio_closep(&io);
    }
    int ok = right == SIZE && nb_cuts == 1 && nb_conns == 2;
    printf("%-4s  %-58s %d bytes, %d connections\n", ok ? "ok" : "FAIL", "a body cut off goes on over a new connection",
           right, nb_conns);
    if (!ok) {
        failures++;
        printf("      libavformat: %s", log_buf);
    }
}

int main(int argc, char **argv)
{
    if (argc != 2) {
        fprintf(stderr, "usage: %s <directory with ca.pem and the leaf certificates>\n", argv[0]);
        return 2;
    }
    certs = argv[1];
    signal(SIGPIPE, SIG_IGN);
    av_log_set_callback(log_cb);

    // dns: DNS:localhost only. ip: IP:127.0.0.1 and IP:::1 only. other:
    // IP:127.0.0.2 and IP:::2, addresses no test connects to. All three are
    // signed by ca.pem.
    static struct server dns = { .name = "dns" }, ip = { .name = "ip" }, other = { .name = "other" };
    start(&dns);
    start(&ip);
    start(&other);

    const struct test_case cases[] = {
        { "127.0.0.1, certificate for DNS:localhost", &dns, "127.0.0.1", 1, NULL, VERIFY_FAILED },
        { "127.0.0.1, certificate for IP:127.0.0.1", &ip, "127.0.0.1", 1, NULL, READ_OK },
        { "127.0.0.1, certificate for IP:127.0.0.2", &other, "127.0.0.1", 1, NULL, VERIFY_FAILED },
        { "[::1], certificate for DNS:localhost", &dns, "[::1]", 1, NULL, VERIFY_FAILED },
        { "[::1], certificate for IP:::1", &ip, "[::1]", 1, NULL, READ_OK },
        { "[::1], certificate for IP:::2", &other, "[::1]", 1, NULL, VERIFY_FAILED },
        { "localhost, certificate for DNS:localhost", &dns, "localhost", 1, NULL, READ_OK },
        { "localhost, certificate for IP addresses only", &ip, "localhost", 1, NULL, VERIFY_FAILED },
        { "127.0.0.1 verifyhost=localhost, DNS:localhost", &dns, "127.0.0.1", 1, "localhost", READ_OK },
        { "127.0.0.1 verifyhost=::1, certificate for IP:::1", &ip, "127.0.0.1", 1, "::1", READ_OK },
        { "127.0.0.1 verifyhost=::1, DNS:localhost", &dns, "127.0.0.1", 1, "::1", VERIFY_FAILED },
        { "verify off: 127.0.0.1, DNS:localhost", &dns, "127.0.0.1", 0, NULL, READ_OK },
        { "verify off: [::1], DNS:localhost", &dns, "[::1]", 0, NULL, READ_OK },
        { "verify off: 127.0.0.1, IP:127.0.0.2", &other, "127.0.0.1", 0, NULL, READ_OK },
        { "verify off: localhost, IP addresses only", &ip, "localhost", 0, NULL, READ_OK },
    };
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); i++)
        run(&cases[i]);
    test_dropped(&ip);

    if (failures) {
        printf("%d case(s) failed\n", failures);
        return 1;
    }
    printf("all cases passed\n");
    return 0;
}
