// Behavioral regression for mpv patch 0259 (a queued seek interrupts a blocked
// read of the stream layer) and FFmpeg patch 0049 (an interrupted read can be
// continued), built by test_seek_interrupt.sh: mpv's stream code over the
// patched FFmpeg's http, with this file as the demuxer thread and the server.
// Every case runs over http and https, with the options mpv and the engines set.
//
// What must hold:
//   - a seek queued while a read waits for a server that went silent, or for
//     the next reconnect to one that is gone, starts at once, not when the read
//     times out (20 s here), and delivers the bytes of its target;
//   - so does one to a position the stream reads up to instead of requesting it
//     (close ahead, or still buffered): not from the silent connection;
//   - the interrupted read is no end of file: reading on where it stopped
//     returns the bytes that follow, also after a seek that was given up;
//   - a connection that delivers, only slowly, is kept, over TLS too;
//   - seeks queued faster than the server answers do not each open a
//     connection: a seek has a second before the next one ends it;
//   - a fragment of an MP4 whose header an interrupted read cut off is there
//     for a later seek.
#include <arpa/inet.h>
#include <errno.h>
#include <inttypes.h>
#include <limits.h>
#include <netinet/in.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include <openssl/err.h>
#include <openssl/ssl.h>

#include <libavformat/avformat.h>
#include <libavformat/avio.h>
#include <libavutil/dict.h>
#include <libavutil/intreadwrite.h>

#define SIZE (8 << 20)

static int failures;
static const char *scenario;
#define CHECK(cond, ...) \
    do { \
        if (!(cond)) { \
            printf("FAIL: %s: ", scenario); \
            printf(__VA_ARGS__); \
            printf("\n"); \
            failures++; \
        } \
    } while (0)

static int64_t now_ms(void);
static uint8_t resource_byte(uint32_t i)
{
    return (uint8_t)((i * 2654435761u) >> 13 ^ (i >> 16));
}

// ---- what the extracted code needs of mpv --------------------------------

#define mp_assert(cond) do { if (!(cond)) { printf("assert: %s\n", #cond); abort(); } } while (0)
#define MPMIN(a, b) ((a) < (b) ? (a) : (b))
#define MPMAX(a, b) ((a) > (b) ? (a) : (b))
enum { MSGL_ERR, MSGL_V };
static atomic_int errors_logged;
static void log_line(int level, const char *fmt, ...)
{
    if (level == MSGL_ERR)
        errors_logged++;
}
#define MP_MSG(s, level, ...) ((void)(s), log_line(level, __VA_ARGS__))
#define MP_ERR(s, ...) MP_MSG(s, MSGL_ERR, __VA_ARGS__)
#define MP_VERBOSE(s, ...) MP_MSG(s, MSGL_V, __VA_ARGS__)
#define MP_DBG(s, ...) MP_MSG(s, MSGL_V, __VA_ARGS__)
#define MP_TRACE(s, ...) MP_MSG(s, MSGL_V, __VA_ARGS__)
#define MP_TIME_S_TO_NS(s) ((s) * INT64_C(1000000000))
#define STREAM_WRITE 1
#define STREAM_EOF -1
#define STREAM_MAX_BUFFER_SIZE (512 * 1024 * 1024)
#define ta_alloc_size(parent, size) malloc(size)
#define ta_free free

struct mp_cancel { atomic_bool triggered; };
static bool mp_cancel_test(struct mp_cancel *c) { return c && c->triggered; }

static int64_t mp_time_ns(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * INT64_C(1000000000) + ts.tv_nsec;
}

static int64_t now_ms(void) { return mp_time_ns() / 1000000; }

static uint32_t mp_round_next_power_of_2(uint32_t v)
{
    uint32_t r = 1;
    while (r < v)
        r <<= 1;
    return r;
}

struct demux_internal {
    atomic_bool seeking, thread_terminate;
    int64_t seek_start_time;
};
struct demuxer {
    struct demux_internal *in;
    struct mp_cancel *cancel;
};

struct stream_info_st;
#include "stream_types.inc"
static int64_t stream_get_size(stream_t *s) { return s->get_size(s); }
bool stream_interrupted(stream_t *s);
void stream_drop_buffers(stream_t *s);
int stream_read_partial(stream_t *s, void *buf, int buf_size);
#include "stream.inc"
#include "stream_lavf.inc"
#include "demux.inc"

// ---- the server ----------------------------------------------------------

struct server {
    SSL_CTX *tls;
    int fd, port;
    atomic_int gen;         // connections of earlier generations are silent
    atomic_bool silent;     // so is every connection, before its reply
    atomic_int pause_ms;    // before every 16 KiB
    atomic_int conns, reqs;
    pthread_mutex_t lock;
    int fds[256];
    int num_fds;
};

struct conn {
    struct server *s;
    SSL *ssl;
    int fd, gen;
};

static int conn_io(struct conn *c, void *buf, int len, bool wr)
{
    if (c->ssl)
        return wr ? SSL_write(c->ssl, buf, len) : SSL_read(c->ssl, buf, len);
    return wr ? send(c->fd, buf, len, 0) : recv(c->fd, buf, len, 0);
}

static bool conn_write(struct conn *c, char *buf, int len)
{
    for (int n; len > 0; buf += n, len -= n) {
        n = conn_io(c, buf, len, true);
        if (n <= 0)
            return false;
    }
    return true;
}

// Until the client gives up, or its connection is no longer to be silent.
static bool wait_silent(struct conn *c, bool reply)
{
    while (c->gen < c->s->gen || (reply && c->s->silent)) {
        char b;
        int n = recv(c->fd, &b, 1, MSG_PEEK | MSG_DONTWAIT);
        if (n == 0 || (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK))
            return false;
        usleep(5000);
    }
    return true;
}

static void *serve(void *arg)
{
    struct conn *c = arg;
    if (c->ssl && SSL_accept(c->ssl) != 1)
        goto done;
    char head[4096];
    int have = 0;
    while (1) {
        char *end = NULL;
        while (!end) {
            int n = conn_io(c, head + have, sizeof(head) - 1 - have, false);
            if (n <= 0)
                goto done;
            have += n;
            head[have] = 0;
            end = strstr(head, "\r\n\r\n");
        }
        c->s->reqs++;
        char *range = strstr(head, "Range: bytes=");
        int64_t start = range ? strtoll(range + 13, NULL, 10) : 0;
        have -= end + 4 - head;
        memmove(head, end + 4, have);
        if (!wait_silent(c, true))
            goto done;
        char reply[512];
        int len = snprintf(reply, sizeof(reply), "HTTP/1.1 206 Partial Content\r\n"
                           "Accept-Ranges: bytes\r\nContent-Length: %" PRId64 "\r\n"
                           "Content-Range: bytes %" PRId64 "-%d/%d\r\n\r\n",
                           SIZE - start, start, SIZE - 1, SIZE);
        if (!conn_write(c, reply, len))
            goto done;
        while (start < SIZE) {
            char body[16384];
            int n = MPMIN((int64_t)sizeof(body), SIZE - start);
            for (int i = 0; i < n; i++)
                body[i] = resource_byte(start + i);
            usleep(c->s->pause_ms * 1000);
            if (!wait_silent(c, false) || !conn_write(c, body, n))
                goto done;
            start += n;
        }
    }
done:
    pthread_mutex_lock(&c->s->lock);
    for (int n = 0; n < c->s->num_fds; n++) {
        if (c->s->fds[n] == c->fd)
            c->s->fds[n] = c->s->fds[--c->s->num_fds];
    }
    pthread_mutex_unlock(&c->s->lock);
    SSL_free(c->ssl);
    close(c->fd);
    free(c);
    return NULL;
}

static void *accept_loop(void *arg)
{
    struct server *s = arg;
    int listener = s->fd, fd;
    while ((fd = accept(listener, NULL, NULL)) >= 0) {
        s->conns++;
        struct conn *c = calloc(1, sizeof(*c));
        *c = (struct conn){.s = s, .fd = fd, .gen = s->gen};
        int buf = 65536;
        setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &buf, sizeof(buf));
        if (s->tls) {
            c->ssl = SSL_new(s->tls);
            SSL_set_fd(c->ssl, fd);
        }
        pthread_mutex_lock(&s->lock);
        s->fds[s->num_fds++] = fd;
        pthread_mutex_unlock(&s->lock);
        pthread_t t;
        pthread_create(&t, NULL, serve, c);
        pthread_detach(t);
    }
    return NULL;
}

static void server_up(struct server *s)
{
    struct sockaddr_in a = {.sin_family = AF_INET, .sin_port = htons(s->port),
                            .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    socklen_t len = sizeof(a);
    int one = 1;
    s->fd = socket(AF_INET, SOCK_STREAM, 0);
    setsockopt(s->fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    if (bind(s->fd, (struct sockaddr *)&a, sizeof(a)) < 0 || listen(s->fd, 64) < 0 ||
        getsockname(s->fd, (struct sockaddr *)&a, &len) < 0) {
        perror("server");
        exit(2);
    }
    s->port = ntohs(a.sin_port);
    pthread_t t;
    pthread_create(&t, NULL, accept_loop, s);
    pthread_detach(t);
}

static void server_down(struct server *s)
{
    shutdown(s->fd, SHUT_RDWR);
    close(s->fd);
    pthread_mutex_lock(&s->lock);
    for (int n = 0; n < s->num_fds; n++)
        shutdown(s->fds[n], SHUT_RDWR);
    pthread_mutex_unlock(&s->lock);
}

// ---- the demuxer ---------------------------------------------------------

struct player {
    struct server server;
    struct mp_cancel cancel;
    struct demux_internal in;
    struct demuxer demuxer;
    stream_t s;
    // read_until_stopped()
    pthread_t thread;
    int64_t read_bytes, stopped_ms;
};

static struct player *open_player(SSL_CTX *tls)
{
    struct player *p = calloc(1, sizeof(*p));
    pthread_mutex_init(&p->server.lock, NULL);
    p->server.tls = tls;
    server_up(&p->server);
    p->demuxer = (struct demuxer){.in = &p->in, .cancel = &p->cancel};
    p->s = (stream_t){
        .fill_buffer = fill_buffer, .seek = seek, .get_size = get_size, .seekable = true,
        .cancel = &p->cancel, .requested_buffer_size = 128 * 1024,
        .interrupted = stream_read_interrupted, .interrupted_ctx = &p->demuxer,
    };
    AVDictionary *opts = NULL;
    av_dict_parse_string(&opts, "reconnect=1:reconnect_delay_max=600:multiple_requests=1:"
                         "short_seek_size=262144:timeout=20000000:reconnect_on_network_error=1:"
                         "reconnect_on_http_error=503:reconnect_streamed=1:tls_verify=0", "=", ":", 0);
    char url[64];
    snprintf(url, sizeof(url), "%s://127.0.0.1:%d/file", tls ? "https" : "http", p->server.port);
    AVIOInterruptCB cb = {interrupt_cb, &p->s};
    AVIOContext *avio = NULL;
    int r = avio_open2(&avio, url, AVIO_FLAG_READ, &cb, &opts);
    av_dict_free(&opts);
    if (r < 0) {
        printf("open: %s\n", av_err2str(r));
        exit(2);
    }
    p->s.priv = avio;
    stream_drop_buffers(&p->s);
    return p;
}

static void close_player(struct player *p)
{
    avio_close(p->s.priv);
    server_down(&p->server);    // (its threads may still use it: not freed)
}

// Read len bytes, or as many as there are, and check them.
static int64_t read_bytes(struct player *p, int64_t len)
{
    int64_t done = 0;
    while (done < len) {
        uint8_t buf[8192];
        int64_t pos = stream_tell(&p->s);
        int n = stream_read_partial(&p->s, buf, MPMIN((int64_t)sizeof(buf), len - done));
        if (n <= 0)
            break;
        for (int i = 0; i < n; i++) {
            if (buf[i] != resource_byte(pos + i)) {
                CHECK(false, "wrong byte at %" PRId64, pos + i);
                return -1;
            }
        }
        done += n;
    }
    return done;
}

static void *read_thread(void *arg)
{
    struct player *p = arg;
    p->read_bytes = read_bytes(p, INT64_MAX);
    p->stopped_ms = now_ms();
    return NULL;
}

// demux_seek() while the demuxer thread reads: returns after how many ms the
// read stopped.
static int interrupt_read_after(struct player *p, int ms)
{
    pthread_create(&p->thread, NULL, read_thread, p);
    usleep(ms * 1000);
    int64_t queued = now_ms();
    p->in.seeking = true;
    pthread_join(p->thread, NULL);
    return p->stopped_ms - queued;
}

// execute_seek()
static bool execute_seek(struct player *p, int64_t pos)
{
    p->in.seeking = false;
    p->in.seek_start_time = mp_time_ns();
    return stream_seek(&p->s, pos);
}

struct queue { struct player *p; int ms; };
static void *queue_thread(void *arg)
{
    struct queue *q = arg;
    usleep(q->ms * 1000);
    q->p->in.seeking = true;
    return NULL;
}

static void run(SSL_CTX *tls)
{
    struct player *p;
    char name[128];
    const char *scheme = tls ? "https" : "http";
    int64_t t;
#define SCENARIO(text) (snprintf(name, sizeof(name), "%s, %s", text, scheme), scenario = name)

    SCENARIO("far seek from a stalled connection");
    p = open_player(tls);
    read_bytes(p, 1 << 20);
    p->server.gen++;
    int waited = interrupt_read_after(p, 500);
    CHECK(waited <= 500, "the read stopped after %d ms", waited);
    t = now_ms();
    CHECK(execute_seek(p, 5 << 20), "the seek failed");
    CHECK(read_bytes(p, 1 << 20) == 1 << 20, "short read after the seek");
    CHECK(now_ms() - t < 1000, "the seek took %d ms", (int)(now_ms() - t));
    CHECK(p->server.conns == 2, "%d connections, want 2", p->server.conns);
    close_player(p);

    // 100 bytes on, which the stream buffer skips; 200 KiB on, which avio reads
    // up to; and back into the buffer.
    static const int near[] = {100, 200 << 10, -1000};
    for (int n = 0; n < 3; n++) {
        SCENARIO("near seek from a stalled connection");
        p = open_player(tls);
        read_bytes(p, 1 << 20);
        p->server.gen++;
        waited = interrupt_read_after(p, 1000);
        CHECK(waited <= 500, "the read stopped after %d ms", waited);
        t = now_ms();
        CHECK(execute_seek(p, stream_tell(&p->s) + near[n]), "the seek by %d failed", near[n]);
        CHECK(read_bytes(p, 1 << 20) == 1 << 20, "short read after the seek by %d", near[n]);
        CHECK(now_ms() - t < 1000, "the seek by %d took %d ms", near[n], (int)(now_ms() - t));
        close_player(p);
    }

    SCENARIO("a slow connection is kept");
    p = open_player(tls);
    read_bytes(p, 1 << 20);
    p->server.pause_ms = 10;
    for (int n = 0; n < 5; n++) {
        waited = interrupt_read_after(p, 333);
        CHECK(waited <= 500, "the read stopped after %d ms", waited);
        p->in.seeking = false;      // a seek that finds its target buffered
        p->in.seek_start_time = 0;
    }
    p->server.pause_ms = 0;
    CHECK(read_bytes(p, INT64_MAX) > 0 && stream_tell(&p->s) == SIZE, "the file ended at %d of %d",
          (int)stream_tell(&p->s), SIZE);
    CHECK(p->server.conns == 1, "%d connections, want 1", p->server.conns);
    close_player(p);

    SCENARIO("seek while waiting to reconnect");
    p = open_player(tls);
    read_bytes(p, 1 << 20);
    server_down(&p->server);
    waited = interrupt_read_after(p, 1500);     // the wait of 3 s after 0 and 1 s
    CHECK(waited <= 500, "the read stopped after %d ms", waited);
    server_up(&p->server);
    t = now_ms();
    CHECK(execute_seek(p, 5 << 20), "the seek failed");
    CHECK(read_bytes(p, 1 << 20) == 1 << 20, "short read after the seek");
    CHECK(now_ms() - t < 1000, "the seek took %d ms", (int)(now_ms() - t));
    close_player(p);

    SCENARIO("a seek the server does not answer");
    p = open_player(tls);
    // So close to the end that the seek gives up the old connection.
    execute_seek(p, SIZE - (100 << 10));
    read_bytes(p, 10);
    p->in.seek_start_time = 0;
    p->server.silent = true;
    errors_logged = 0;
    pthread_t thread;
    struct queue q = {p, 100};
    pthread_create(&thread, NULL, queue_thread, &q);
    t = now_ms();
    CHECK(!execute_seek(p, 3 << 20), "the seek succeeded");
    waited = now_ms() - t;
    pthread_join(thread, NULL);
    CHECK(waited >= 950 && waited <= 2000, "the next seek ended it after %d ms, want 1 s", waited);
    CHECK(errors_logged == 0, "the interrupted seek logged an error");
    p->server.silent = false;
    // The seek after it finds its target in the buffer, and reads on from there.
    int64_t pos = stream_tell(&p->s);
    CHECK(execute_seek(p, pos), "the seek back failed");
    CHECK(read_bytes(p, INT64_MAX) == SIZE - pos, "the file ended at %d of %d",
          (int)stream_tell(&p->s), SIZE);
    close_player(p);

    SCENARIO("a seek every 50 ms, no answers");
    p = open_player(tls);
    read_bytes(p, 1 << 20);
    p->server.silent = true;
    p->server.gen++;
    interrupt_read_after(p, 1000);
    int conns = p->server.conns;
    t = now_ms();
    for (int n = 0; now_ms() - t < 3500; n++) {
        q = (struct queue){p, 50};
        pthread_create(&thread, NULL, queue_thread, &q);
        execute_seek(p, (2 + n % 5) << 20);
        pthread_join(thread, NULL);
    }
    CHECK(p->server.conns - conns <= 5, "%d connections in 3.5 s", p->server.conns - conns);
    p->server.silent = false;
    CHECK(execute_seek(p, 1 << 20), "the seek after the server is back failed");
    CHECK(read_bytes(p, 1 << 20) == 1 << 20, "short read after the server is back");
    close_player(p);

    SCENARIO("cancel");
    p = open_player(tls);
    read_bytes(p, 1 << 20);
    p->server.gen++;
    pthread_create(&p->thread, NULL, read_thread, p);
    usleep(300000);
    t = now_ms();
    p->cancel.triggered = true;
    pthread_join(p->thread, NULL);
    CHECK(p->stopped_ms - t <= 500, "the read stopped after %d ms", (int)(p->stopped_ms - t));
    close_player(p);
}

// ---- fragmented MP4 ------------------------------------------------------

#define FRAG_PACKETS 10
#define NUM_FRAGS 8

struct memory { uint8_t *data; int64_t size, pos, stop; };

static int memory_read(void *opaque, uint8_t *buf, int len)
{
    struct memory *m = opaque;
    if (m->pos == m->stop)
        return AVERROR_EXIT;
    int64_t end = m->pos < m->stop ? m->stop : m->size;
    len = MPMIN((int64_t)len, end - m->pos);
    if (len <= 0)
        return AVERROR_EOF;
    memcpy(buf, m->data + m->pos, len);
    m->pos += len;
    return len;
}

static int64_t memory_seek(void *opaque, int64_t off, int whence)
{
    struct memory *m = opaque;
    return whence == AVSEEK_SIZE ? m->size : (m->pos = off);
}

static void must(int r, const char *what)
{
    if (r < 0) {
        printf("%s: %s\n", what, av_err2str(r));
        exit(2);
    }
}

// Two tracks, a packet every 40 ms, with an index of the fragments (sidx).
static void write_fragments(const char *path)
{
    AVFormatContext *mux = NULL;
    must(avformat_alloc_output_context2(&mux, NULL, "mp4", path), "muxer");
    for (int n = 0; n < 2; n++) {
        AVStream *st = avformat_new_stream(mux, NULL);
        st->codecpar->codec_type = AVMEDIA_TYPE_VIDEO;
        st->codecpar->codec_id = AV_CODEC_ID_MPEG4;
        st->codecpar->width = st->codecpar->height = 64;
        st->time_base = (AVRational){1, 1000};
    }
    must(avio_open(&mux->pb, path, AVIO_FLAG_WRITE), path);
    AVDictionary *opts = NULL;
    av_dict_set(&opts, "movflags", "empty_moov+default_base_moof+frag_custom+global_sidx", 0);
    must(avformat_write_header(mux, &opts), "header");
    av_dict_free(&opts);
    AVPacket *pkt = av_packet_alloc();
    for (int n = 0; n < FRAG_PACKETS * NUM_FRAGS; n++) {
        for (int i = 0; i < 2; i++) {
            must(av_new_packet(pkt, 9000), "packet");
            memset(pkt->data, n, pkt->size);
            pkt->stream_index = i;
            pkt->pts = pkt->dts = av_rescale_q(n * 40, (AVRational){1, 1000}, mux->streams[i]->time_base);
            pkt->duration = av_rescale_q(40, (AVRational){1, 1000}, mux->streams[i]->time_base);
            pkt->flags = n % FRAG_PACKETS ? 0 : AV_PKT_FLAG_KEY;
            must(av_write_frame(mux, pkt), "write");
            av_packet_unref(pkt);
        }
        if (n % FRAG_PACKETS == FRAG_PACKETS - 1)
            must(av_write_frame(mux, NULL), "flush");
    }
    must(av_write_trailer(mux), "trailer");
    av_packet_free(&pkt);
    avio_closep(&mux->pb);
    avformat_free_context(mux);
}

// Read to stop, where a read is interrupted, then seek away and to fragment n.
static void interrupt_fragment(struct memory *m, int n, int64_t stop)
{
    AVFormatContext *s = avformat_alloc_context();
    s->pb = avio_alloc_context(av_malloc(4096), 4096, 0, m, memory_read, NULL, memory_seek);
    m->pos = 0;
    m->stop = -1;
    must(avformat_open_input(&s, NULL, NULL, NULL), "open");
    AVPacket *pkt = av_packet_alloc();
    m->stop = stop;
    while (av_read_frame(s, pkt) >= 0)
        av_packet_unref(pkt);
    m->stop = -1;
    const int targets[] = {NUM_FRAGS - 1, n};
    for (int i = 0; i < 2; i++) {
        clear_interruption(s->pb);
        int64_t ts = av_rescale_q(targets[i] * FRAG_PACKETS * 40, (AVRational){1, 1000},
                                  s->streams[0]->time_base);
        int r = av_seek_frame(s, 0, ts, AVSEEK_FLAG_BACKWARD);
        int64_t got = -1;
        if (r >= 0 && av_read_frame(s, pkt) >= 0)
            got = pkt->dts;
        av_packet_unref(pkt);
        CHECK(got == ts, "stopped at %" PRId64 ", the seek to fragment %d came to %" PRId64
              ", want %" PRId64, stop, targets[i], got, ts);
    }
    av_packet_free(&pkt);
    AVIOContext *pb = s->pb;
    avformat_close_input(&s);
    av_freep(&pb->buffer);
    avio_context_free(&pb);
}

static void run_fragments(const char *path)
{
    scenario = "a fragment header cut off";
    write_fragments(path);
    struct memory m = {0};
    FILE *f = fopen(path, "rb");
    fseek(f, 0, SEEK_END);
    m.size = ftell(f);
    rewind(f);
    m.data = malloc(m.size);
    if (fread(m.data, m.size, 1, f) != 1)
        exit(2);
    fclose(f);
    int frag = 0;
    for (int64_t pos = 0; pos + 8 <= m.size; ) {
        uint32_t size = AV_RB32(m.data + pos);
        if (!memcmp(m.data + pos + 4, "moof", 4) && frag++ == 4) {
            // (In the second track's part, the first one's samples are known.)
            const int64_t stops[] = {4, 20, size / 2, size - 20};
            for (int n = 0; n < 4; n++)
                interrupt_fragment(&m, frag - 1, pos + stops[n]);
        }
        pos += size;
    }
    CHECK(frag == NUM_FRAGS, "%d fragments, want %d", frag, NUM_FRAGS);
    free(m.data);
}

int main(int argc, char **argv)
{
    setvbuf(stdout, NULL, _IOLBF, 0);
    signal(SIGPIPE, SIG_IGN);
    av_log_set_level(getenv("VERBOSE") ? AV_LOG_VERBOSE : AV_LOG_QUIET);
    SSL_CTX *tls = SSL_CTX_new(TLS_server_method());
    if (argc != 4 || !tls || SSL_CTX_use_certificate_chain_file(tls, argv[1]) != 1 ||
        SSL_CTX_use_PrivateKey_file(tls, argv[2], SSL_FILETYPE_PEM) != 1) {
        ERR_print_errors_fp(stderr);
        return 2;
    }
    run_fragments(argv[3]);
    run(NULL);
    run(tls);
    if (failures) {
        printf("%d failure(s)\n", failures);
        return 1;
    }
    printf("test_seek_interrupt: ok\n");
    return 0;
}
