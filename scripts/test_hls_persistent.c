// Behavioral regression for ffmpeg patches 0086 (HLS keeps its connections when
// the caller reads the playlist through a stream of its own, as mpv does) and
// 0087 (the next segment is requested ahead of time once), and for 0049, 0084
// and 0085 (http reads that are interrupted, reconnect or start over) on the
// connections HLS keeps, linked by test_hls_persistent.sh against a minimal host build of the patched
// FFmpeg: the real hls and aac demuxers over the real http protocol, against an
// HTTP/1.1 server on loopback that this file runs.
//
// What must hold, with every segment's packets delivered once and in order:
//   - a caller with its own AVIOContext for the playlist and libavformat's
//     io_open reads all segments over the two connections http_multiple takes
//     turns on, as one that leaves the playlist to libavformat does;
//   - a caller whose io_open returns contexts of its own is asked to open every
//     segment, and to close each one it opened;
//   - a segment the server refuses ahead of time is asked for once more, when
//     it is reached, and one it does not answer for holds the segment at hand
//     up for no retries;
//   - a segment cut off in the middle goes on where it stopped, with ranges and
//     without;
//   - a read or a request ahead that waits for a silent server ends when the
//     caller interrupts it, and a seek or the end of the stream follows at once.
#include <arpa/inet.h>
#include <netinet/in.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include <libavformat/avformat.h>
#include <libavutil/mem.h>

#define SEGMENTS 8
#define FRAMES 40 // per segment, 1024 samples each
#define PAYLOAD 200

static int failures, port;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static int nb_conns, nb_segment_reqs, reqs[SEGMENTS];

// What the server does with FAULTY's requests.
#define FAULTY 3
static enum {
    NOTHING,
    REFUSE_ONCE,   // 503 to the first request
    HANG_UP,       // closes the connection without a reply for 3 s
    CUT_ONCE,      // half of the body to the first request, then closes
    STALL_BODY,    // half of the body, then silence
    STALL_REPLY,   // silence
} fault;
static bool ranges;
static int64_t hang_up_until;

static int64_t now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000LL + ts.tv_nsec / 1000000;
}

static void silence(int fd)
{
    char c;
    while (recv(fd, &c, 1, 0) > 0)
        ;
}

#define CHECK(c, ...) do { if (!(c)) { printf("FAIL: " __VA_ARGS__); printf("\n"); failures++; } } while (0)

// ADTS frames (AAC LC, 48 kHz, stereo) whose payload carries their number.
static size_t segment(int seg, uint8_t *out)
{
    size_t n = 0;
    for (int i = 0; i < FRAMES; i++) {
        int len = 7 + PAYLOAD, id = seg * FRAMES + i;
        uint8_t *p = out + n;
        p[0] = 0xff;
        p[1] = 0xf1;
        p[2] = 0x4c;
        p[3] = 0x80 | len >> 11;
        p[4] = len >> 3;
        p[5] = (len & 7) << 5 | 0x1f;
        p[6] = 0xfc;
        memset(p + 7, 0x11, PAYLOAD);
        p[7] = id >> 8;
        p[8] = id;
        n += len;
    }
    return n;
}

static size_t playlist(char *out, size_t size)
{
    size_t n = snprintf(out, size, "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-PLAYLIST-TYPE:VOD\n");
    for (int i = 0; i < SEGMENTS; i++)
        n += snprintf(out + n, size - n, "#EXTINF:0.853,\nhttp://127.0.0.1:%d/seg%d.aac\n", port, i);
    return n + snprintf(out + n, size - n, "#EXT-X-ENDLIST\n");
}

static void *serve_one(void *arg)
{
    int fd = (int)(intptr_t)arg, seg;
    char req[4096];
    static _Thread_local uint8_t body[FRAMES * (7 + PAYLOAD) + 4096];
    size_t have = 0;
    for (;;) {
        ssize_t r = recv(fd, req + have, sizeof(req) - 1 - have, 0);
        if (r <= 0)
            break;
        have += r;
        req[have] = 0;
        if (!strstr(req, "\r\n\r\n"))
            continue;
        have = 0;
        size_t len, start = 0;
        bool faulty = false;
        const char *range = strstr(req, "Range: bytes=");
        if (range && ranges)
            start = strtoul(range + 13, NULL, 10);
        if (sscanf(req, "GET /seg%d.aac", &seg) == 1 && seg < SEGMENTS) {
            len = segment(seg, body);
            pthread_mutex_lock(&lock);
            nb_segment_reqs++;
            reqs[seg]++;
            faulty = seg == FAULTY && (reqs[seg] == 1 || (fault != REFUSE_ONCE && fault != CUT_ONCE));
            if (faulty && fault == HANG_UP && !hang_up_until)
                hang_up_until = now_ms() + 3000;
            if (hang_up_until && now_ms() >= hang_up_until)
                faulty = false;
            pthread_mutex_unlock(&lock);
        } else {
            len = playlist((char *)body, sizeof(body));
        }
        if (faulty && fault == HANG_UP)
            break;
        if (faulty && fault == STALL_REPLY)
            silence(fd);
        if (faulty && fault == REFUSE_ONCE) {
            static const char no[] = "HTTP/1.1 503 Not yet\r\nContent-Length: 0\r\n\r\n";
            if (send(fd, no, sizeof(no) - 1, 0) < 0)
                break;
            continue;
        }
        char head[300];
        int n = start ? snprintf(head, sizeof(head), "HTTP/1.1 206 Part\r\nAccept-Ranges: bytes\r\n"
                                 "Content-Range: bytes %zu-%zu/%zu\r\nContent-Length: %zu\r\n\r\n",
                                 start, len - 1, len, len - start)
                      : snprintf(head, sizeof(head), "HTTP/1.1 200 OK\r\nAccept-Ranges: %s\r\nContent-Length: %zu\r\n\r\n",
                                 ranges ? "bytes" : "none", len);
        size_t part = faulty && (fault == CUT_ONCE || fault == STALL_BODY) ? len / 2 : len - start;
        if (send(fd, head, n, 0) != n || send(fd, body + start, part, 0) != (ssize_t)part)
            break;
        if (faulty && fault == STALL_BODY)
            silence(fd);
        if (faulty && fault == CUT_ONCE)
            break;
        if (strstr(req, "Connection: close"))
            break;
    }
    close(fd);
    return NULL;
}

static void *serve(void *arg)
{
    for (;;) {
        int fd = accept((int)(intptr_t)arg, NULL, NULL);
        if (fd < 0)
            return NULL;
        pthread_mutex_lock(&lock);
        nb_conns++;
        pthread_mutex_unlock(&lock);
        pthread_t t;
        pthread_create(&t, NULL, serve_one, (void *)(intptr_t)fd);
        pthread_detach(t);
    }
}

// An AVIOContext of the caller's own: over the playlist in memory, or over a
// context of libavformat's.
struct memory {
    char data[4096];
    size_t size, pos;
};

static int read_memory(void *p, uint8_t *buf, int size)
{
    struct memory *m = p;
    size_t n = m->size - m->pos < (size_t)size ? m->size - m->pos : (size_t)size;
    if (!n)
        return AVERROR_EOF;
    memcpy(buf, m->data + m->pos, n);
    m->pos += n;
    return n;
}

static int read_inner(void *p, uint8_t *buf, int size)
{
    return avio_read_partial(p, buf, size);
}

static int nb_opened, nb_closed;

static int own_open(AVFormatContext *s, AVIOContext **pb, const char *url, int flags, AVDictionary **opts)
{
    AVIOContext *inner;
    int ret = avio_open2(&inner, url, flags, NULL, opts);
    if (ret < 0)
        return ret;
    *pb = avio_alloc_context(av_malloc(4096), 4096, 0, inner, read_inner, NULL, NULL);
    nb_opened++;
    return 0;
}

static int own_close(AVFormatContext *s, AVIOContext *pb)
{
    AVIOContext *inner = pb->opaque;
    avio_close(inner);
    av_freep(&pb->buffer);
    avio_context_free(&pb);
    nb_closed++;
    return 0;
}

static void play(const char *name, int own_playlist, int own_io, int conns)
{
    nb_conns = nb_segment_reqs = nb_opened = nb_closed = 0;
    AVFormatContext *s = avformat_alloc_context();
    struct memory m = {.pos = 0};
    char url[64];
    snprintf(url, sizeof(url), "http://127.0.0.1:%d/list.m3u8", port);
    AVIOContext *pb = NULL;
    if (own_playlist) {
        m.size = playlist(m.data, sizeof(m.data));
        pb = s->pb = avio_alloc_context(av_malloc(4096), 4096, 0, &m, read_memory, NULL, NULL);
    }
    if (own_io) {
        s->io_open = own_open;
        s->io_close2 = own_close;
    }
    int ret = avformat_open_input(&s, url, av_find_input_format("hls"), NULL);
    CHECK(ret >= 0, "%s: open: %s", name, av_err2str(ret));
    int next = 0;
    AVPacket *pkt = av_packet_alloc();
    while (ret >= 0 && (ret = av_read_frame(s, pkt)) >= 0) {
        // The demuxer may leave the ADTS header on.
        const uint8_t *d = pkt->data + (pkt->size == 7 + PAYLOAD ? 7 : 0);
        CHECK((d[0] << 8 | d[1]) == next, "%s: frame %d instead of %d", name, d[0] << 8 | d[1], next);
        next = (d[0] << 8 | d[1]) + 1;
        av_packet_unref(pkt);
    }
    CHECK(ret == AVERROR_EOF, "%s: ended with %s", name, av_err2str(ret));
    CHECK(next == SEGMENTS * FRAMES, "%s: %d frames instead of %d", name, next, SEGMENTS * FRAMES);
    av_packet_free(&pkt);
    avformat_close_input(&s);
    if (pb) {
        av_freep(&pb->buffer);
        avio_context_free(&pb);
    }
    CHECK(nb_segment_reqs == SEGMENTS, "%s: %d requests for %d segments", name, nb_segment_reqs, SEGMENTS);
    CHECK(nb_conns == conns, "%s: %d connections instead of %d", name, nb_conns, conns);
    CHECK(nb_opened == nb_closed, "%s: %d contexts opened, %d closed", name, nb_opened, nb_closed);
    CHECK(nb_opened == (own_io ? SEGMENTS : 0), "%s: %d contexts opened", name, nb_opened);
}

static atomic_int_fast64_t interrupt_at; // 0: not at all

static int interrupted(void *opaque)
{
    int64_t at = interrupt_at;
    return at && now_ms() >= at;
}

static int frame_number(const AVPacket *pkt)
{
    const uint8_t *d = pkt->data + (pkt->size == 7 + PAYLOAD ? 7 : 0);
    return d[0] << 8 | d[1];
}

// The options reach the segments as mpv passes them: through io_open.
static int (*default_open)(AVFormatContext *, AVIOContext **, const char *, int, AVDictionary **);
static int open_with_options(AVFormatContext *s, AVIOContext **pb, const char *url, int flags, AVDictionary **opts)
{
    av_dict_parse_string(opts, "reconnect=1,reconnect_streamed=1,reconnect_on_network_error=1,"
                               "reconnect_delay_cap=5,reconnect_delay_total_max=247", "=", ",", AV_DICT_DONT_OVERWRITE);
    return default_open(s, pb, url, flags, opts);
}

// As mpv opens it, with the options the engines set for a transcode.
static AVFormatContext *open_faulty(struct memory *m, AVIOContext **pb)
{
    memset(reqs, 0, sizeof(reqs));
    nb_conns = nb_segment_reqs = 0;
    hang_up_until = interrupt_at = 0;
    AVFormatContext *s = avformat_alloc_context();
    m->pos = 0;
    m->size = playlist(m->data, sizeof(m->data));
    *pb = s->pb = avio_alloc_context(av_malloc(4096), 4096, 0, m, read_memory, NULL, NULL);
    s->interrupt_callback = (AVIOInterruptCB){interrupted, NULL};
    default_open = s->io_open;
    s->io_open = open_with_options;
    char url[64];
    snprintf(url, sizeof(url), "http://127.0.0.1:%d/list.m3u8", port);
    int ret = avformat_open_input(&s, url, av_find_input_format("hls"), NULL);
    CHECK(ret >= 0, "open: %s", av_err2str(ret));
    return ret < 0 ? NULL : s;
}

static void close_faulty(AVFormatContext *s, AVIOContext *pb)
{
    avformat_close_input(&s);
    av_freep(&pb->buffer);
    avio_context_free(&pb);
}

// Reads on from frame `next` to the end; returns when the frame before FAULTY's
// first one was there.
static int64_t read_rest(const char *name, AVFormatContext *s, int next)
{
    AVPacket *pkt = av_packet_alloc();
    int64_t before = 0;
    int ret;
    while ((ret = av_read_frame(s, pkt)) >= 0) {
        int n = frame_number(pkt);
        CHECK(n == next, "%s: frame %d instead of %d", name, n, next);
        next = n + 1;
        if (next == FAULTY * FRAMES)
            before = now_ms();
        av_packet_unref(pkt);
    }
    CHECK(ret == AVERROR_EOF && next == SEGMENTS * FRAMES, "%s: ended at frame %d with %s", name, next, av_err2str(ret));
    av_packet_free(&pkt);
    return before;
}

static void faults(void)
{
    struct memory m;
    AVIOContext *pb;
    AVFormatContext *s;

    fault = REFUSE_ONCE;
    if ((s = open_faulty(&m, &pb))) {
        read_rest("refused ahead of time", s, 0);
        CHECK(reqs[FAULTY] == 2, "refused ahead of time: asked for %d times", reqs[FAULTY]);
        close_faulty(s, pb);
    }

    fault = HANG_UP;
    if ((s = open_faulty(&m, &pb))) {
        int64_t start = now_ms();
        int64_t before = read_rest("no answer ahead of time", s, 0) - start;
        CHECK(before < 500, "no answer ahead of time: the segment before took %d ms", (int)before);
        CHECK(now_ms() - start < 9000, "no answer ahead of time: went on after %d ms", (int)(now_ms() - start));
        close_faulty(s, pb);
    }

    fault = CUT_ONCE;
    for (int i = 0; i < 2; i++) {
        ranges = i;
        const char *name = i ? "cut off, with ranges" : "cut off, without ranges";
        if ((s = open_faulty(&m, &pb))) {
            read_rest(name, s, 0);
            CHECK(reqs[FAULTY] == 2, "%s: asked for %d times", name, reqs[FAULTY]);
            CHECK(nb_conns <= 4, "%s: %d connections", name, nb_conns);
            close_faulty(s, pb);
        }
    }

    for (int i = 0; i < 4; i++) {
        bool quit = i & 1;
        fault = i & 2 ? STALL_REPLY : STALL_BODY;
        char name[64];
        snprintf(name, sizeof(name), "%s, then %s", i & 2 ? "a silent request ahead" : "a silent segment", quit ? "the end" : "a seek");
        if (!(s = open_faulty(&m, &pb)))
            continue;
        AVPacket *pkt = av_packet_alloc();
        int64_t at = interrupt_at = now_ms() + 700;
        int ret, next = 0;
        while ((ret = av_read_frame(s, pkt)) >= 0) {
            CHECK(frame_number(pkt) == next, "%s: frame %d instead of %d", name, frame_number(pkt), next);
            next++;
            av_packet_unref(pkt);
        }
        int late = now_ms() - at;
        CHECK(late >= 0 && late < 1000, "%s: the read ended %d ms after the interruption", name, late);
        if (!quit) {
            interrupt_at = 0;
            ret = av_seek_frame(s, 0, av_rescale_q(6 * 853 + 100, (AVRational){1, 1000}, s->streams[0]->time_base), 0);
            CHECK(ret >= 0, "%s: seek: %s", name, av_err2str(ret));
            ret = av_read_frame(s, pkt);
            next = ret < 0 ? -1 : frame_number(pkt);
            CHECK(next / FRAMES == 6, "%s: the seek went to frame %d", name, next);
            av_packet_free(&pkt);
            read_rest(name, s, next + 1);
        }
        av_packet_free(&pkt);
        at = now_ms();
        close_faulty(s, pb);
        CHECK(now_ms() - at < 1000, "%s: closing took %d ms", name, (int)(now_ms() - at));
    }
    fault = NOTHING;
}

int main(void)
{
    signal(SIGPIPE, SIG_IGN);
    av_log_set_level(AV_LOG_ERROR);
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    struct sockaddr_in a = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    socklen_t len = sizeof(a);
    if (bind(fd, (struct sockaddr *)&a, len) || listen(fd, 64) || getsockname(fd, (struct sockaddr *)&a, &len)) {
        perror("listen");
        return 1;
    }
    port = ntohs(a.sin_port);
    pthread_t t;
    pthread_create(&t, NULL, serve, (void *)(intptr_t)fd);

    play("libavformat's playlist and segments", 0, 0, 3);
    play("the caller's playlist (mpv)", 1, 0, 2);
    play("the caller's playlist and segments", 1, 1, SEGMENTS);

    faults();

    if (failures)
        return 1;
    printf("test_hls_persistent: ok\n");
    return 0;
}
