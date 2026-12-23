// Behavioral regression for ffmpeg patch 0084 (pace the reconnects, stop at a
// final 4xx) and 0085 (do not repeat a body that starts over), linked by test_http_persistent.sh against its minimal host build
// of the patched FFmpeg: a file read through avio from a server that drops the
// connection in the middle of the body and then stays away or answers with an
// error. Every case runs in its own thread with a server of its own, so the
// whole takes as long as the longest one, the 404 that is given up after 60 s.
//
// What must hold, with the options the engines set for a media server's file
// (SERVER below):
//   - a server that comes back after 35 s is reading again within about 5 s,
//     the longest wait, and the bytes go on where they stopped;
//   - a 4xx after the drop (400, 401, 403, 410) ends the read at once with that
//     error, also when it answers the request that continues a bounded range;
//   - a 404 is asked again for the first 60 s of the outage, as a reverse proxy
//     answers it while the server behind it restarts, by a read and by a seek
//     alike; past that it is the answer, and on opening a file it is at once;
//   - 408, 429 and 5xx are asked again until the server answers, and a
//     Retry-After it sends is waited for, beyond the cap too;
//   - a server that never comes back is given up once reconnect_delay_total_max
//     has passed since the drop, once: the retries of the connect and those of
//     the read share that time.
// From a server without ranges, which can only start over, the bytes already
// read are not returned a second time (0085), also when it drops the
// connection again before it got there.
// The log tells an outage that ended from one that did not ("Reconnected at").
// And without reconnect_delay_cap the waits are the old ones (0, 1, 3 s and so
// on, reconnect_delay_max the threshold), and a 4xx that
// reconnect_on_http_error lists is still asked again.
#define _GNU_SOURCE // memmem
#include <arpa/inet.h>
#include <inttypes.h>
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
#include <time.h>
#include <unistd.h>

#include <libavformat/avformat.h>
#include <libavformat/avio.h>
#include <libavutil/dict.h>
#include <libavutil/error.h>

#define SIZE 3000000
#define CUT  1500000

// What mpv's stream layer sets on every open, then what MpvLoad adds for a
// media server's file.
#define MPV "reconnect=1:reconnect_delay_max=7:timeout=20000000"
#define SERVER MPV ":reconnect_on_network_error=1:reconnect_on_http_error=503:reconnect_streamed=1:" \
    "reconnect_delay_max=600:reconnect_delay_cap=5:reconnect_delay_total_max=500"

// Reads that go on with another range.
#define RANGES ":multiple_requests=1:initial_request_size=1500000:short_seek_size=1048576"

static atomic_int failures;
// Whether the last line logged on this thread left the outage open.
static _Thread_local int outage_logged;

struct test {
    const char *name;
    const char *opts;
    // The server after the drop: nothing listens for down_ms, then the first
    // nb_errors requests (-1: all) get this status, with Retry-After if set.
    int down_ms;            // -1: forever
    int status, nb_errors, retry_after;
    int no_ranges;          // every reply is a 200 with the whole file
    int second_cut;         // where the reply after the drop is dropped, too
    int errors_ms;          // the errors last this long after the drop instead
    int fail_at;            // no drop: the errors answer requests from this offset on
    int fail_open;          // no drop: they answer the first request
    int seek_to;            // the client seeks there after 100000 bytes
    // What the read past the drop must return, and between how many ms.
    int expect;             // 0: the rest of the file
    int min_ms, max_ms;
    int requests;           // after the drop; 0: not checked

    int port;
    pthread_mutex_t lock;
    int64_t drop_time, back_time;
    int nb_requests;        // after the drop
    int64_t request_time[32];
    atomic_int done;
};

static void fail(const struct test *t, const char *fmt, ...)
{
    char msg[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);
    printf("FAIL: %s: %s\n", t->name, msg);
    failures++;
}

static int64_t now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000LL + ts.tv_nsec / 1000000;
}

static void log_cb(void *avcl, int level, const char *fmt, va_list vl)
{
    if (level > AV_LOG_WARNING)
        return;
    if (strstr(fmt, "HTTP error") || strstr(fmt, "Will %s at"))
        outage_logged = 1;
    if (strstr(fmt, "Reconnected at"))
        outage_logged = 0;
    if (getenv("VERBOSE"))
        vprintf(fmt, vl);
}

static uint8_t resource_byte(uint32_t i)
{
    return (uint8_t)((i * 2654435761u) >> 13 ^ (i >> 16));
}

// ---------------------------------------------------------------- server

static int listen_on(int *port)
{
    int fd = socket(AF_INET, SOCK_STREAM, 0), one = 1;
    struct sockaddr_in a = {.sin_family = AF_INET, .sin_port = htons(*port),
                            .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    socklen_t len = sizeof(a);
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    if (fd < 0 || bind(fd, (struct sockaddr *)&a, sizeof(a)) < 0 || listen(fd, 16) < 0 ||
        getsockname(fd, (struct sockaddr *)&a, &len) < 0) {
        perror("server");
        exit(2);
    }
    *port = ntohs(a.sin_port);
    return fd;
}

static int send_all(int fd, const void *buf, size_t len)
{
    const char *p = buf;
    while (len) {
        ssize_t n = send(fd, p, len, 0);
        if (n <= 0)
            return -1;
        p += n;
        len -= n;
    }
    return 0;
}

// Answers one connection's requests; returns 1 when it dropped the body.
static int serve(struct test *t, int fd, int *dropped)
{
    char head[4096];
    size_t have = 0;
    for (;;) {
        char *end;
        while (!(end = memmem(head, have, "\r\n\r\n", 4))) {
            ssize_t n = have < sizeof(head) - 1 ? recv(fd, head + have, sizeof(head) - 1 - have, 0) : 0;
            if (n <= 0)
                return 0;
            have += n;
        }
        *end = 0;
        uint32_t start = 0, last = SIZE - 1;
        char *r = strstr(head, "\r\nRange: bytes="), reply[512];
        if (r && !t->no_ranges) {
            char *p;
            start = strtoul(r + 15, &p, 10);
            if (*p == '-' && p[1] >= '0' && p[1] <= '9')
                last = strtoul(p + 1, NULL, 10);
            if (last > SIZE - 1)
                last = SIZE - 1;
        }
        have = 0;

        if (t->fail_open || (t->fail_at && start == (uint32_t)t->fail_at)) {
            pthread_mutex_lock(&t->lock);
            if (!t->drop_time)
                t->drop_time = t->back_time = now_ms();
            pthread_mutex_unlock(&t->lock);
            *dropped = 1;
        }
        if (*dropped) {
            pthread_mutex_lock(&t->lock);
            int n = t->nb_requests++;
            if (n < 32)
                t->request_time[n] = now_ms();
            pthread_mutex_unlock(&t->lock);
            if (t->status && (t->errors_ms ? now_ms() - t->drop_time < t->errors_ms
                                           : t->nb_errors < 0 || n < t->nb_errors)) {
                int len = snprintf(reply, sizeof(reply), "HTTP/1.1 %d Nope\r\nContent-Length: 0\r\n", t->status);
                if (t->retry_after)
                    len += snprintf(reply + len, sizeof(reply) - len, "Retry-After: %d\r\n", t->retry_after);
                len += snprintf(reply + len, sizeof(reply) - len, "Connection: close\r\n\r\n");
                send_all(fd, reply, len);
                return 0;
            }
        }

        int len = snprintf(reply, sizeof(reply),
                           "HTTP/1.1 206 Partial Content\r\nContent-Length: %u\r\nAccept-Ranges: bytes\r\n"
                           "Content-Range: bytes %u-%u/%d\r\n\r\n", last - start + 1, start, last, SIZE);
        if (t->no_ranges)
            len = snprintf(reply, sizeof(reply), "HTTP/1.1 200 OK\r\nContent-Length: %d\r\n\r\n", SIZE);
        if (send_all(fd, reply, len) < 0)
            return 0;
        uint32_t cut = t->fail_at ? 0 : !*dropped ? CUT : t->nb_requests == 1 ? t->second_cut : 0;
        uint8_t buf[16384];
        for (uint32_t at = start; at <= last;) {
            uint32_t n = last + 1 - at < sizeof(buf) ? last + 1 - at : sizeof(buf);
            if (at < cut && at + n > cut)
                n = cut - at;
            for (uint32_t i = 0; i < n; i++)
                buf[i] = resource_byte(at + i);
            if (send_all(fd, buf, n) < 0)
                return 0;
            at += n;
            if (at == cut)
                return !*dropped;
            // The client that seeks away holds this connection until the next
            // one answers, which this thread has to accept.
            if (t->seek_to && start == 0 && at >= 150000)
                return 0;
        }
    }
}

static void *server(void *arg)
{
    struct test *t = arg;
    int lfd = listen_on(&t->port), dropped = 0;
    pthread_mutex_unlock(&t->lock);
    for (;;) {
        int fd = accept(lfd, NULL, NULL);
        if (fd < 0)
            continue;
#ifdef SO_NOSIGPIPE
        int one = 1;
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof(one));
#endif
        int drop = serve(t, fd, &dropped);
        if (drop) {
            dropped = 1;
            if (t->down_ms)
                close(lfd);
            pthread_mutex_lock(&t->lock);
            t->drop_time = t->back_time = now_ms();
            pthread_mutex_unlock(&t->lock);
        }
        close(fd);
        if (drop && t->down_ms) {
            if (t->down_ms < 0)
                return NULL;
            usleep(t->down_ms * 1000);
            lfd = listen_on(&t->port);
            pthread_mutex_lock(&t->lock);
            t->back_time = now_ms();
            pthread_mutex_unlock(&t->lock);
        }
    }
}

// ---------------------------------------------------------------- client

static void *read_file(void *arg)
{
    struct test *t = arg;
    pthread_t th;
    char url[64];
    uint8_t *buf = malloc(SIZE);
    AVDictionary *dict = NULL;
    AVIOContext *io = NULL;

    pthread_mutex_init(&t->lock, NULL);
    pthread_mutex_lock(&t->lock);
    pthread_create(&th, NULL, server, t);
    pthread_detach(th);
    pthread_mutex_lock(&t->lock);       // the server listens
    pthread_mutex_unlock(&t->lock);

    snprintf(url, sizeof(url), "http://127.0.0.1:%d/file", t->port);
    av_dict_parse_string(&dict, t->opts, "=", ":", 0);
    int ret = avio_open2(&io, url, AVIO_FLAG_READ, NULL, &dict);
    if (t->fail_open) {
        int took = now_ms() - t->drop_time;
        if (ret != t->expect || took > t->max_ms || t->nb_requests != t->requests)
            fail(t, "open: %s after %d ms and %d request(s); want %s", ret < 0 ? av_err2str(ret) : "success", took,
                 t->nb_requests, av_err2str(t->expect));
        avio_closep(&io);
        return NULL;
    }
    if (ret < 0) {
        fail(t, "open: %s", av_err2str(ret));
        return NULL;
    }
    if (av_dict_count(dict))
        fail(t, "option not taken: %s", av_dict_iterate(dict, NULL)->key);
    av_dict_free(&dict);

    int done = 0, resume = t->seek_to ? t->seek_to : CUT;
    int64_t progress = 0;               // when the first byte after the drop was read
    if (t->seek_to) {
        if (avio_read(io, buf, 100000) != 100000)
            fail(t, "the first 100000 bytes");
        int64_t pos = avio_seek(io, t->seek_to, SEEK_SET);
        if (pos != t->seek_to)
            fail(t, "seek: %s", pos < 0 ? av_err2str(pos) : "elsewhere");
        done = t->seek_to;
    }
    while (done < SIZE) {
        ret = avio_read_partial(io, buf + done, SIZE - done);
        if (ret <= 0)
            break;
        for (int i = done; i < done + ret; i++) {
            if (buf[i] != resource_byte(i)) {
                fail(t, "wrong byte at %d", i);
                return NULL;
            }
        }
        done += ret;
        if (done > resume && !progress)
            progress = now_ms();
    }
    int64_t end = now_ms();

    pthread_mutex_lock(&t->lock);
    if (t->expect) {
        int took = end - t->drop_time;
        if (done != CUT || ret != t->expect)
            fail(t, "read %d bytes, then %s; want %d, %s", done, ret < 0 ? av_err2str(ret) : "EOF",
                 CUT, av_err2str(t->expect));
        if (took < t->min_ms || took > t->max_ms)
            fail(t, "gave up after %d ms, want %d to %d", took, t->min_ms, t->max_ms);
    } else {
        int took = progress - t->back_time;
        if (done != SIZE)
            fail(t, "read %d bytes, then %s", done, ret < 0 ? av_err2str(ret) : "EOF");
        else if (took < t->min_ms || took > t->max_ms)
            fail(t, "went on after %d ms, want %d to %d", took, t->min_ms, t->max_ms);
    }
    if (outage_logged != (t->expect != 0))
        fail(t, "the log says the outage is %s", outage_logged ? "still on" : "over");
    if (t->requests && t->nb_requests != t->requests) {
        fail(t, "%d request(s) after the drop, want %d", t->nb_requests, t->requests);
        for (int i = 0; i < t->nb_requests && i < 32; i++)
            printf("      at %" PRId64 " ms\n", t->request_time[i] - t->drop_time);
    }
    pthread_mutex_unlock(&t->lock);
    avio_closep(&io);
    free(buf);
    return NULL;
}

static void *run(void *arg)
{
    struct test *t = arg;
    read_file(t);
    t->done = 1;
    return NULL;
}

int main(void)
{
    signal(SIGPIPE, SIG_IGN);
    setvbuf(stdout, NULL, _IOLBF, 0);
    av_log_set_callback(log_cb);
    avformat_network_init();

    static struct test tests[] = {
        // A server that restarts. The waits are at most 5 s.
        { "back after 35 s", SERVER, .down_ms = 35000, .max_ms = 7000 },
        { "back after 2 s", SERVER, .down_ms = 2000, .max_ms = 5000 },
        { "dropped once", SERVER, .max_ms = 1500, .requests = 1 },

        // A final answer.
        { "403", SERVER, .status = 403, .nb_errors = -1, .expect = AVERROR_HTTP_FORBIDDEN, .max_ms = 1500, .requests = 1 },
        { "401", SERVER, .status = 401, .nb_errors = -1, .expect = AVERROR_HTTP_UNAUTHORIZED, .max_ms = 1500, .requests = 1 },
        { "400", SERVER, .status = 400, .nb_errors = -1, .expect = AVERROR_HTTP_BAD_REQUEST, .max_ms = 1500, .requests = 1 },
        { "410", SERVER, .status = 410, .nb_errors = -1, .expect = AVERROR_HTTP_OTHER_4XX, .max_ms = 1500, .requests = 1 },
        { "403 to the next range", SERVER RANGES, .status = 403, .nb_errors = -1, .fail_at = CUT,
          .expect = AVERROR_HTTP_FORBIDDEN, .max_ms = 1500, .requests = 1 },
        { "403, mpv's own options", MPV, .status = 403, .nb_errors = -1, .expect = AVERROR_HTTP_FORBIDDEN, .max_ms = 1500,
          .requests = 1 },

        // A proxy whose server restarts.
        { "404 for 20 s", SERVER, .status = 404, .errors_ms = 20000, .min_ms = 20000, .max_ms = 27000 },
        { "nothing for 5 s, then 404 for 20 s", SERVER, .down_ms = 5000, .status = 404, .errors_ms = 25000,
          .min_ms = 19000, .max_ms = 27000 },
        { "404 twice to the next range", SERVER RANGES, .status = 404, .nb_errors = 2, .fail_at = CUT, .min_ms = 900,
          .max_ms = 3500, .requests = 3 },
        { "404 twice to a seek", SERVER, .status = 404, .nb_errors = 2, .fail_at = 2000000, .seek_to = 2000000,
          .min_ms = 900, .max_ms = 3500, .requests = 3 },
        { "404 for good", SERVER, .status = 404, .nb_errors = -1, .expect = AVERROR_HTTP_NOT_FOUND, .min_ms = 60000,
          .max_ms = 67000 },
        // Waits of 0, 1, 3 and 7 s.
        { "404 for good, mpv's own options", MPV, .status = 404, .nb_errors = -1, .expect = AVERROR_HTTP_NOT_FOUND,
          .min_ms = 10900, .max_ms = 14000, .requests = 5 },
        { "404 on opening", SERVER, .status = 404, .nb_errors = -1, .fail_open = 1, .expect = AVERROR_HTTP_NOT_FOUND,
          .max_ms = 1500, .requests = 1 },

        // Errors that pass: asked again after 0, 1, 3 and 5 s of wait.
        { "408 twice", SERVER, .status = 408, .nb_errors = 2, .min_ms = 3900, .max_ms = 6500, .requests = 3 },
        { "429 twice", SERVER, .status = 429, .nb_errors = 2, .min_ms = 3900, .max_ms = 6500, .requests = 3 },
        { "500 twice", SERVER, .status = 500, .nb_errors = 2, .min_ms = 3900, .max_ms = 6500, .requests = 3 },
        { "502 three times", SERVER, .status = 502, .nb_errors = 3, .min_ms = 8900, .max_ms = 11500, .requests = 4 },
        // http_open_cnx() asks again by itself, from no wait again.
        { "503 three times", SERVER, .status = 503, .nb_errors = 3, .min_ms = 3900, .max_ms = 6500, .requests = 4 },
        { "404 listed", SERVER ":reconnect_on_http_error=404,503", .status = 404, .nb_errors = 3, .min_ms = 3900,
          .max_ms = 6500, .requests = 4 },

        // Retry-After, from a listed status and from one that is not.
        { "503 with Retry-After: 8", SERVER, .status = 503, .nb_errors = 1, .retry_after = 8, .min_ms = 7900, .max_ms = 10500,
          .requests = 2 },
        { "429 with Retry-After: 8", SERVER, .status = 429, .nb_errors = 1, .retry_after = 8, .min_ms = 7900, .max_ms = 10500,
          .requests = 2 },
        // A later option wins, so these bounds are the test's.
        { "429 with a Retry-After past reconnect_delay_max", SERVER ":reconnect_delay_max=6", .status = 429, .nb_errors = 1,
          .retry_after = 8, .expect = AVERROR(EIO), .max_ms = 1500, .requests = 1 },

        // A server that is gone: one budget, whichever loop asks.
        { "gone, 8 s", SERVER ":reconnect_delay_total_max=8", .down_ms = -1, .expect = AVERROR(EIO), .min_ms = 8000,
          .max_ms = 15500 },
        { "500 forever, 8 s", SERVER ":reconnect_delay_total_max=8", .status = 500, .nb_errors = -1, .expect = AVERROR(EIO),
          .min_ms = 8000, .max_ms = 15500, .requests = 4 },

        // A server that starts over.
        { "no ranges", SERVER, .no_ranges = 1, .max_ms = 1500, .requests = 1 },
        { "no ranges, 408 once", SERVER, .no_ranges = 1, .status = 408, .nb_errors = 1, .min_ms = 900, .max_ms = 3500,
          .requests = 2 },
        { "no ranges, dropped again before there", SERVER, .no_ranges = 1, .second_cut = 700000, .min_ms = 900,
          .max_ms = 3500, .requests = 2 },
        { "no ranges, dropped again behind it", SERVER, .no_ranges = 1, .second_cut = 2000000, .max_ms = 1500,
          .requests = 2 },

        // Without the cap nothing changes: 0, 1, 3 and 7 s of wait, then 15 is
        // past the threshold.
        { "500 forever, mpv's own options", MPV, .status = 500, .nb_errors = -1, .expect = AVERROR(EIO), .min_ms = 10900,
          .max_ms = 14000, .requests = 4 },
    };
    enum { N = sizeof(tests) / sizeof(tests[0]) };
    pthread_t th[N];
    for (int i = 0; i < N; i++)
        pthread_create(&th[i], NULL, run, &tests[i]);
    for (int i = 0; i < N; i++)
        pthread_detach(th[i]);
    // A read that keeps being retried would hold the test for minutes.
    int64_t end = now_ms() + 90000;
    for (int i = 0; i < N; i++) {
        while (!tests[i].done && now_ms() < end)
            usleep(20000);
        if (!tests[i].done)
            fail(&tests[i], "still reading after 90 s");
    }

    if (failures) {
        printf("%d failure(s)\n", failures);
        return 1;
    }
    printf("test_http_reconnect: all %d cases passed\n", (int)N);
    return 0;
}
