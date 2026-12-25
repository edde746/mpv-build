// Behavioral regression for ffmpeg patches 0086 (HLS keeps its connections when
// the caller reads the playlist through a stream of its own, as mpv does) and
// 0087 (the next segment is requested ahead of time once), for 0088 and 0089
// (segments that do not load, in HLS and in DASH), and for 0049, 0084
// and 0085 (http reads that are interrupted, reconnect or start over) on the
// connections HLS keeps, linked by test_hls_persistent.sh against a minimal host
// build of the patched FFmpeg: the real hls, dash, aac and mpegts demuxers over
// the real http protocol, against an HTTP/1.1 server on loopback that this file
// runs.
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
//   - a server that refuses every request for some seconds loses no packet with
//     the reconnect options, and one that stays away is waited for once, not
//     once per segment, playlist or representation: the open fails, or all of
//     them end at the same place, until a seek; one that refuses some segments
//     and serves the others is waited for once, and loses only those, and its
//     subtitles are waited for again after that (patch 0089);
//   - a master is read without its audio or its quality level whose segments do
//     not load, and fails when no quality level is left; one whose first
//     segments are gone is left out only if another of its kind has its first
//     ones, and a quality level that lost its own audio if another has sound
//     (patch 0088);
//   - manifests are read on several threads at once (patch 0090);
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
#include <libavutil/opt.h>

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
    OUTAGE,        // 503 to outage_from and what follows it, from the first request on,
                   // and to those before it that all readers had
    HOLE,          // 503 to outage_from and the three after it, for good, and to
                   // subtitle segment 6 for the first 500 ms
} fault;
static int outage_from = FAULTY;
static bool ranges;
static int64_t hang_up_until;
static int64_t outage_end; // of OUTAGE, once it began
static int outage_ms;
static int readers = 1; // playlists or representations with the same segments
static int nb_gone_reqs;
static int64_t cue_refused_until;
static uint8_t *pictures[SEGMENTS]; // the segments with video, MPEG-TS
static int picture_sizes[SEGMENTS];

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

static void make_pictures(void)
{
    AVFormatContext *s;
    AVPacket *pkt = av_packet_alloc();
    uint8_t frame[64] = {0, 0, 0, 1, 9, 0xf0, 0, 0, 0, 1, 0x65};
    memset(frame + 11, 0x11, sizeof(frame) - 11);
    avformat_alloc_output_context2(&s, NULL, "mpegts", NULL);
    AVStream *st = avformat_new_stream(s, NULL);
    st->codecpar->codec_type = AVMEDIA_TYPE_VIDEO;
    st->codecpar->codec_id = AV_CODEC_ID_H264;
    avio_open_dyn_buf(&s->pb);
    int ret = avformat_write_header(s, NULL);
    for (int i = 0; i < SEGMENTS * FRAMES && ret >= 0; i++) {
        pkt->data = frame;
        pkt->size = sizeof(frame);
        pkt->flags = AV_PKT_FLAG_KEY;
        pkt->pts = pkt->dts = av_rescale_q(i * 1024, (AVRational){1, 48000}, st->time_base);
        ret = av_write_frame(s, pkt);
        if (ret >= 0 && i % FRAMES == FRAMES - 1) {
            av_write_frame(s, NULL);
            picture_sizes[i / FRAMES] = avio_close_dyn_buf(s->pb, &pictures[i / FRAMES]);
            avio_open_dyn_buf(&s->pb);
            av_opt_set(s->priv_data, "mpegts_flags", "+resend_headers", 0);
        }
    }
    if (ret < 0) {
        printf("no picture: %s\n", av_err2str(ret));
        exit(1);
    }
    uint8_t *rest;
    avio_close_dyn_buf(s->pb, &rest);
    av_free(rest);
    av_packet_free(&pkt);
    avformat_free_context(s);
}

static size_t playlist(char *out, size_t size)
{
    size_t n = snprintf(out, size, "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-PLAYLIST-TYPE:VOD\n");
    for (int i = 0; i < SEGMENTS; i++)
        n += snprintf(out + n, size - n, "#EXTINF:0.853,\nhttp://127.0.0.1:%d/seg%d.aac\n", port, i);
    return n + snprintf(out + n, size - n, "#EXT-X-ENDLIST\n");
}

// A master's playlists: its separate audio, then its quality levels, whose
// segments have video unless it is sound_only. Each is the playlist above, or one
// of these.
enum state {
    GOOD,
    GONE,       // 100 segments that all answer 404
    LATE,       // three of those before the good ones
    MISSING,    // the playlist itself answers 404
    EMPTY,      // a playlist without a segment
    REFUSED,    // the playlist itself answers 503
    PICTURE,    // good ones with video, as separate audio
};
static const char *const files[] = {"list.m3u8", "gone.m3u8", "late.m3u8", "missing.m3u8", "empty.m3u8",
                                    "refused.m3u8", "picture.m3u8"};
struct master {
    const char *name;
    int nb_audio, nb_video;
    enum state audio[2], video[2];
    bool sound_only[2]; // a quality without video, nor a RESOLUTION
    bool no_size[2];    // a quality with video whose RESOLUTION is left out
    bool own_audio;     // each quality has an audio group to itself
    bool subtitles;     // the qualities have a subtitle track, a cue per segment
    int streams;        // that the demuxer has, 0 where the open fails
    int program[2];     // streams of each quality's program
    int error;          // of an open that fails
    int gone;           // requests for segments that are gone, at most
    int unread;         // the last streams that are not read
};
static const struct master *master;

static size_t master_playlist(char *out, size_t size)
{
    size_t n = snprintf(out, size, "#EXTM3U\n");
    for (int i = 0; i < master->nb_audio; i++)
        n += snprintf(out + n, size - n, "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a%d\",NAME=\"%d\",URI=\"%s?a%d\"\n",
                      master->own_audio ? i : 0, i, files[master->audio[i]], i);
    if (master->subtitles)
        n += snprintf(out + n, size - n, "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"s\",URI=\"cues.m3u8\"\n");
    for (int i = 0; i < master->nb_video; i++)
        n += snprintf(out + n, size - n, "#EXT-X-STREAM-INF:BANDWIDTH=%d%s%s%s\n%s?v%d\n", 1000 * (i + 1),
                      !master->sound_only[i] && !master->no_size[i] ? ",RESOLUTION=640x360" : "",
                      !master->nb_audio ? "" : master->own_audio && i ? ",AUDIO=\"a1\"" : ",AUDIO=\"a0\"",
                      master->subtitles ? ",SUBTITLES=\"s\"" : "",
                      files[master->video[i]], i);
    return n;
}

static size_t late_playlist(char *out, size_t size, bool picture)
{
    size_t n = snprintf(out, size, "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-PLAYLIST-TYPE:VOD\n");
    for (int i = 0; i < 3; i++)
        n += snprintf(out + n, size - n, "#EXTINF:0.853,\ngone%d.%s\n", i, picture ? "ts" : "aac");
    for (int i = 0; i < SEGMENTS; i++)
        n += snprintf(out + n, size - n, picture ? "#EXTINF:0.853,\npicture%d.ts\n" : "#EXTINF:0.853,\nseg%d.aac\n", i);
    return n + snprintf(out + n, size - n, "#EXT-X-ENDLIST\n");
}

static size_t gone_playlist(char *out, size_t size, bool picture)
{
    size_t n = snprintf(out, size, "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-PLAYLIST-TYPE:VOD\n");
    for (int i = 0; i < 100; i++)
        n += snprintf(out + n, size - n, "#EXTINF:1,\ngone%d.%s\n", i, picture ? "ts" : "aac");
    return n + snprintf(out + n, size - n, "#EXT-X-ENDLIST\n");
}

static size_t picture_playlist(char *out, size_t size)
{
    size_t n = snprintf(out, size, "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-PLAYLIST-TYPE:VOD\n");
    for (int i = 0; i < SEGMENTS; i++)
        n += snprintf(out + n, size - n, "#EXTINF:0.853,\npicture%d.ts\n", i);
    return n + snprintf(out + n, size - n, "#EXT-X-ENDLIST\n");
}

static size_t cue_playlist(char *out, size_t size)
{
    size_t n = snprintf(out, size, "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-PLAYLIST-TYPE:VOD\n");
    for (int i = 0; i < SEGMENTS; i++)
        n += snprintf(out + n, size - n, "#EXTINF:0.853,\ncue%d.vtt\n", i);
    return n + snprintf(out + n, size - n, "#EXT-X-ENDLIST\n");
}

static size_t manifest(char *out, size_t size)
{
    size_t n = snprintf(out, size, "<?xml version=\"1.0\"?>\n<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\" "
                        "profiles=\"urn:mpeg:dash:profile:isoff-live:2011\" mediaPresentationDuration=\"PT6S\"><Period>");
    for (int i = 0; i < 2; i++)
        n += snprintf(out + n, size - n, "<AdaptationSet contentType=\"%s\"><Representation id=\"%d\" bandwidth=\"1000\">"
                      "<SegmentTemplate media=\"picture$Number$.ts\" startNumber=\"0\" timescale=\"1000\" duration=\"853\"/>"
                      "</Representation></AdaptationSet>", i ? "audio" : "video", i);
    return n + snprintf(out + n, size - n, "</Period></MPD>\n");
}

static bool answer(int fd, const char *status)
{
    char head[100];
    int n = snprintf(head, sizeof(head), "HTTP/1.1 %s\r\nContent-Length: 0\r\n\r\n", status);
    return send(fd, head, n, 0) == n;
}

static void *serve_one(void *arg)
{
    int fd = (int)(intptr_t)arg, seg;
    char req[4096];
    static _Thread_local uint8_t body[64 * 1024];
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
        bool faulty = false, out = false;
        const char *range = strstr(req, "Range: bytes=");
        if (range && ranges)
            start = strtoul(range + 13, NULL, 10);
        const char *quality = strstr(req, ".m3u8?v");
        bool video = quality && !master->sound_only[quality[7] - '0'];
        bool picture = sscanf(req, "GET /picture%d.ts", &seg) == 1;
        if (picture || sscanf(req, "GET /seg%d.aac", &seg) == 1) {
            if (seg >= SEGMENTS) { // DASH looks for one past the end
                if (!answer(fd, "404 Gone"))
                    break;
                continue;
            }
            if (picture)
                memcpy(body, pictures[seg], len = picture_sizes[seg]);
            else
                len = segment(seg, body);
            pthread_mutex_lock(&lock);
            nb_segment_reqs++;
            reqs[seg]++;
            faulty = seg == FAULTY && (reqs[seg] == 1 || (fault != REFUSE_ONCE && fault != CUT_ONCE));
            if (faulty && fault == HANG_UP && !hang_up_until)
                hang_up_until = now_ms() + 3000;
            if (hang_up_until && now_ms() >= hang_up_until)
                faulty = false;
            if (fault == OUTAGE) {
                if (seg >= outage_from && !outage_end)
                    outage_end = now_ms() + outage_ms;
                out = (seg >= outage_from || reqs[seg] > readers) && now_ms() < outage_end;
                faulty = false;
            }
            if (fault == HOLE) {
                out = seg >= outage_from && seg < outage_from + 4;
                faulty = false;
            }
            pthread_mutex_unlock(&lock);
        } else if (sscanf(req, "GET /cue%d.vtt", &seg) == 1) {
            int ms = seg * 853;
            len = snprintf((char *)body, sizeof(body), "WEBVTT\n\n00:%02d.%03d --> 00:%02d.%03d\n%d\n",
                           ms / 1000, ms % 1000, (ms + 500) / 1000, (ms + 500) % 1000, seg);
            pthread_mutex_lock(&lock);
            if (seg == 6 && !cue_refused_until)
                cue_refused_until = now_ms() + 500;
            out = fault == HOLE && seg == 6 && now_ms() < cue_refused_until;
            pthread_mutex_unlock(&lock);
        } else if (!strncmp(req, "GET /cues", 9)) {
            len = cue_playlist((char *)body, sizeof(body));
        } else if (!strncmp(req, "GET /gone", 9) && !strstr(req, "m3u8")) {
            pthread_mutex_lock(&lock);
            nb_gone_reqs++;
            pthread_mutex_unlock(&lock);
            if (!answer(fd, "404 Gone"))
                break;
            continue;
        } else if (!strncmp(req, "GET /gone", 9)) {
            len = gone_playlist((char *)body, sizeof(body), video);
        } else if (!strncmp(req, "GET /missing", 12)) {
            if (!answer(fd, "404 Gone"))
                break;
            continue;
        } else if (!strncmp(req, "GET /refused", 12)) {
            if (!answer(fd, "503 Not yet"))
                break;
            continue;
        } else if (!strncmp(req, "GET /picture", 12)) {
            len = picture_playlist((char *)body, sizeof(body));
        } else if (!strncmp(req, "GET /list.mpd", 13)) {
            len = manifest((char *)body, sizeof(body));
        } else if (!strncmp(req, "GET /empty", 10)) {
            len = snprintf((char *)body, sizeof(body), "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-ENDLIST\n");
        } else if (!strncmp(req, "GET /offair", 11)) {
            len = snprintf((char *)body, sizeof(body), "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n");
        } else if (!strncmp(req, "GET /late", 9)) {
            len = late_playlist((char *)body, sizeof(body), video);
        } else if (!strncmp(req, "GET /master", 11)) {
            len = master_playlist((char *)body, sizeof(body));
        } else if (video) {
            len = picture_playlist((char *)body, sizeof(body));
        } else {
            len = playlist((char *)body, sizeof(body));
        }
        if (out) {
            if (!answer(fd, "503 Not yet"))
                break;
            continue;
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
static const char *reconnects = "reconnect=1,reconnect_streamed=1,reconnect_on_network_error=1,"
                                "reconnect_delay_cap=5,reconnect_delay_total_max=247";
static int (*default_open)(AVFormatContext *, AVIOContext **, const char *, int, AVDictionary **);
static int open_with_options(AVFormatContext *s, AVIOContext **pb, const char *url, int flags, AVDictionary **opts)
{
    av_dict_parse_string(opts, reconnects, "=", ",", AV_DICT_DONT_OVERWRITE);
    if (fault == OUTAGE || fault == HOLE)
        av_dict_set(opts, "reconnect_on_http_error", "429,5xx", 0);
    return default_open(s, pb, url, flags, opts);
}

// As mpv opens it, with the options the engines set for a transcode.
static AVFormatContext *open_faulty(struct memory *m, AVIOContext **pb)
{
    memset(reqs, 0, sizeof(reqs));
    nb_conns = nb_segment_reqs = 0;
    hang_up_until = interrupt_at = outage_end = 0;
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
    fault = OUTAGE;
    outage_ms = 2500;
    if ((s = open_faulty(&m, &pb))) {
        read_rest("refused for 2.5 s", s, 0);
        close_faulty(s, pb);
    }

    // Three waits of 0, 1 and 2 s, then two more segments without any.
    outage_ms = 60000;
    reconnects = "reconnect=1,reconnect_streamed=1,reconnect_on_network_error=1,"
                 "reconnect_delay_cap=2,reconnect_delay_total_max=2";
    if ((s = open_faulty(&m, &pb))) {
        AVPacket *pkt = av_packet_alloc();
        int64_t start = now_ms();
        int next = 0;
        while (av_read_frame(s, pkt) >= 0) {
            next = frame_number(pkt) + 1;
            av_packet_unref(pkt);
        }
        int took = now_ms() - start;
        CHECK(next == FAULTY * FRAMES, "refused for good: ended at frame %d", next);
        CHECK(took > 2000 && took < 7000, "refused for good: ended after %d ms", took);
        for (int i = FAULTY + 1; i < SEGMENTS; i++)
            CHECK(reqs[i] == (i < FAULTY + 3), "refused for good: segment %d asked for %d times", i, reqs[i]);
        av_packet_free(&pkt);
        close_faulty(s, pb);
    }
    fault = NOTHING;
}

// Opens a URL as mpv does, with the options. Unless analyze (in microseconds) is
// short, all of the separate audio is read already.
static int open_url(AVFormatContext **s, const char *file, const char *format, int analyze)
{
    char url[64];
    memset(reqs, 0, sizeof(reqs));
    outage_end = 0;
    *s = avformat_alloc_context();
    default_open = (*s)->io_open;
    (*s)->io_open = open_with_options;
    (*s)->max_analyze_duration = analyze;
    snprintf(url, sizeof(url), "http://127.0.0.1:%d/%s", port, file);
    return avformat_open_input(s, url, av_find_input_format(format), NULL);
}

static void count_frames(AVFormatContext *s, int frames[2])
{
    AVPacket *pkt = av_packet_alloc();
    frames[0] = frames[1] = 0;
    while (av_read_frame(s, pkt) >= 0) {
        if (pkt->stream_index < 2)
            frames[pkt->stream_index]++;
        av_packet_unref(pkt);
    }
    av_packet_free(&pkt);
}

// A server that is away for longer than one wait (about 3 s with the options of
// "refused for good"), and shorter than two.
static void outages(void)
{
    static const struct master separate = {.nb_audio = 1, .nb_video = 1, .audio = {PICTURE}, .video = {PICTURE}},
                               whole = {.nb_audio = 2, .nb_video = 2},
                               subtitled = {.nb_video = 1, .video = {PICTURE}, .subtitles = true},
                               refused = {.nb_audio = 1, .nb_video = 2, .video = {REFUSED, REFUSED}};
    AVFormatContext *s;
    int frames[2];
    fault = OUTAGE;
    readers = 2;
    for (int i = 0; i < 3; i++) {
        const char *name = (const char *[]){"separate audio refused for 4.5 s", "separate audio refused as the header is read",
                                            "DASH refused for 4.5 s"}[i];
        bool dash = i == 2;
        master = &separate;
        outage_ms = 4500;
        int64_t start = now_ms();
        int ret = open_url(&s, dash ? "list.mpd" : "master.m3u8", dash ? "dash" : "hls", i == 1 ? 0 : 100000);
        CHECK(ret >= 0, "%s: open: %s", name, av_err2str(ret));
        if (ret < 0)
            continue;
        count_frames(s, frames);
        // What ended as the header was read shows once the rest gets there.
        CHECK(i == 1 || now_ms() < outage_end, "%s: ended after %d ms", name, (int)(now_ms() - start));
        CHECK(frames[0] == FAULTY * FRAMES && frames[1] >= FAULTY * FRAMES && frames[1] <= (FAULTY + (i == 1)) * FRAMES,
              "%s: ended at frames %d and %d", name, frames[0], frames[1]);
        while (now_ms() < outage_end)
            usleep(10000);
        ret = av_seek_frame(s, 0, av_rescale_q(FAULTY * 853 + 100, (AVRational){1, 1000}, s->streams[0]->time_base), AVSEEK_FLAG_ANY);
        CHECK(ret >= 0, "%s: seek: %s", name, av_err2str(ret));
        count_frames(s, frames);
        CHECK(frames[0] > (SEGMENTS - FAULTY - 1) * FRAMES && frames[1] > (SEGMENTS - FAULTY - 1) * FRAMES,
              "%s: %d and %d frames after a seek", name, frames[0], frames[1]);
        avformat_close_input(&s);
    }

    outage_from = 0;
    outage_ms = 60000;
    for (int i = 0; i < 3; i++) {
        const char *name = (const char *[]){"a master of refused segments", "a master of refused playlists",
                                            "a DASH manifest of refused segments"}[i];
        master = i ? &refused : &whole;
        int64_t start = now_ms();
        int ret = open_url(&s, i == 2 ? "list.mpd" : "master.m3u8", i == 2 ? "dash" : "hls", 0);
        int took = now_ms() - start;
        CHECK(ret < 0, "%s: opened", name);
        CHECK(took > 2000 && took < 5000, "%s: failed after %d ms", name, took);
        if (ret >= 0)
            avformat_close_input(&s);
    }

    // The server is there, only four segments in a row are not.
    fault = HOLE;
    master = &separate;
    for (int i = 0; i < 4; i++) {
        const char *name = (const char *[]){"HLS with a hole", "HLS with a hole at the start",
                                            "DASH with a hole", "DASH with a hole at the start"}[i];
        outage_from = i & 1 ? 0 : FAULTY;
        int64_t start = now_ms();
        int ret = open_url(&s, i & 2 ? "list.mpd" : "master.m3u8", i & 2 ? "dash" : "hls", 100000);
        CHECK(ret >= 0, "%s: open: %s", name, av_err2str(ret));
        if (ret < 0)
            continue;
        count_frames(s, frames);
        int took = now_ms() - start;
        CHECK(frames[0] == (SEGMENTS - 4) * FRAMES && frames[1] == (SEGMENTS - 4) * FRAMES,
              "%s: %d and %d frames", name, frames[0], frames[1]);
        CHECK(took > 2000 && took < 5000, "%s: read after %d ms", name, took);
        avformat_close_input(&s);
    }

    // The picture's wait ran out; the subtitles have one of their own later on.
    master = &subtitled;
    outage_from = 1;
    int ret = open_url(&s, "master.m3u8", "hls", 100000);
    CHECK(ret >= 0, "subtitles after a hole: open: %s", av_err2str(ret));
    if (ret >= 0) {
        // The subtitles come first, and are off until the caller selects them.
        s->streams[0]->discard = AVDISCARD_DEFAULT;
        count_frames(s, frames);
        CHECK(frames[0] == SEGMENTS && frames[1] == (SEGMENTS - 4) * FRAMES,
              "subtitles after a hole: %d cues and %d frames", frames[0], frames[1]);
        avformat_close_input(&s);
    }
    outage_from = FAULTY;
    fault = NOTHING;
}

// Opens the master and reads it to its end, then seeks back.
static void read_master(const struct master *m)
{
    const char *name = m->name;
    AVFormatContext *s = NULL;
    char url[64];
    snprintf(url, sizeof(url), "http://127.0.0.1:%d/master.m3u8", port);
    master = m;
    nb_gone_reqs = 0;
    int ret = avformat_open_input(&s, url, av_find_input_format("hls"), NULL);
    CHECK((ret >= 0) == (m->streams > 0), "%s: open: %s", name, ret < 0 ? av_err2str(ret) : "opened");
    CHECK(nb_gone_reqs <= m->gone, "%s: asked for %d segments that are gone", name, nb_gone_reqs);
    if (ret < 0) {
        CHECK(!m->error || ret == m->error, "%s: failed with %s", name, av_err2str(ret));
        return;
    }
    CHECK((int)s->nb_streams == m->streams, "%s: %d streams instead of %d", name, s->nb_streams, m->streams);
    for (int i = 0; i < m->nb_video; i++)
        CHECK((int)s->programs[i]->nb_stream_indexes == m->program[i], "%s: quality %d has %d streams instead of %d",
              name, i + 1, s->programs[i]->nb_stream_indexes, m->program[i]);
    int frames[4] = {0};
    AVPacket *pkt = av_packet_alloc();
    while ((ret = av_read_frame(s, pkt)) >= 0) {
        if (pkt->stream_index < 4)
            frames[pkt->stream_index]++;
        av_packet_unref(pkt);
    }
    CHECK(ret == AVERROR_EOF, "%s: ended with %s", name, av_err2str(ret));
    for (int i = 0; i < m->streams && i < 4; i++)
        CHECK(frames[i] == (i < m->streams - m->unread ? SEGMENTS * FRAMES : 0), "%s: %d frames of stream %d", name, frames[i], i);
    ret = av_seek_frame(s, 0, 0, 0);
    CHECK(ret >= 0 && av_read_frame(s, pkt) >= 0, "%s: a seek back", name);
    av_packet_free(&pkt);
    avformat_close_input(&s);
}

static void masters(void)
{
    static const struct master all[] = {
        {"a whole master", 2, 2, .streams = 4, .program = {3, 3}},
        {"an audio that is gone", 2, 2, .audio = {GOOD, GONE}, .streams = 3, .program = {2, 2}, .gone = 3},
        {"the first quality and an audio that are gone", 2, 2, .audio = {GOOD, GONE}, .video = {GONE, GOOD},
         .streams = 2, .program = {0, 2}, .gone = 6},
        {"both qualities gone, an audio left", 2, 2, .video = {GONE, GONE}, .gone = 206},

        // Nothing replaces the only one of its kind: it is searched on.
        {"the only quality's first segments are gone", 1, 1, .video = {LATE}, .streams = 2, .program = {2}, .gone = 6},
        {"the only audio's first segments are gone", 1, 1, .audio = {LATE}, .streams = 2, .program = {2}, .gone = 6},
        // Where the late one began tells how far to search the other.
        {"one quality starts late, the other is gone", 1, 2, .video = {LATE, GONE}, .streams = 2, .program = {2, 0},
         .gone = 15},
        {"both qualities start late", 1, 2, .video = {LATE, LATE}, .streams = 3, .program = {2, 2}, .gone = 12},
        {"both audios start late", 2, 2, .audio = {LATE, LATE}, .streams = 4, .program = {3, 3}, .gone = 12},
        {"a picture starts late beside a variant without one", 0, 2, .video = {LATE, GOOD}, .sound_only = {false, true},
         .streams = 2, .program = {1, 1}, .gone = 6},

        // The sound alone is not the stream, whatever became of the rest.
        {"every quality's playlist is missing", 1, 2, .video = {MISSING, MISSING}, .error = AVERROR_HTTP_NOT_FOUND},
        {"every quality's playlist is empty", 1, 2, .video = {EMPTY, EMPTY}, .error = AVERROR_INVALIDDATA},
        {"the picture's playlist is missing beside a variant without one", 0, 2, .video = {MISSING, GOOD},
         .sound_only = {false, true}, .error = AVERROR_HTTP_NOT_FOUND},
        // A RESOLUTION is optional: what was read tells which one is the picture.
        {"only the missing quality has a RESOLUTION", 1, 2, .video = {MISSING, GOOD}, .no_size = {false, true},
         .streams = 2, .program = {0, 2}},
        {"a picture without a RESOLUTION starts late beside a variant without one", 0, 2, .video = {LATE, GOOD},
         .sound_only = {false, true}, .no_size = {true}, .streams = 2, .program = {1, 1}, .gone = 6},
        {"one quality's playlist is missing", 1, 2, .video = {MISSING, GOOD}, .streams = 2, .program = {0, 2}},
        {"sound only, by its main playlist", 0, 1, .sound_only = {true}, .streams = 1, .program = {1}},

        // A silent quality does not stand for one with sound.
        {"the best quality's own audio is gone", 2, 2, .audio = {GOOD, GONE}, .video = {PICTURE, PICTURE}, .own_audio = true,
         .streams = 3, .program = {2, 0}, .gone = 103, .unread = 1},
    };
    for (size_t i = 0; i < sizeof(all) / sizeof(all[0]); i++)
        read_master(&all[i]);
}

// A playlist on its own without a segment opens without streams. If that failed,
// mpv would read it as a list of files, find none and wait for one.
static void no_segments(void)
{
    static const struct master one = {.nb_video = 1, .video = {EMPTY}};
    master = &one;
    for (int i = 0; i < 3; i++) {
        const char *file = (const char *[]){"empty.m3u8", "offair.m3u8", "master.m3u8"}[i];
        AVFormatContext *s = NULL;
        char url[64];
        snprintf(url, sizeof(url), "http://127.0.0.1:%d/%s", port, file);
        int ret = avformat_open_input(&s, url, av_find_input_format("hls"), NULL);
        CHECK(ret >= 0, "no segment in %s: open: %s", file, av_err2str(ret));
        if (ret < 0)
            continue;
        CHECK(!s->nb_streams, "no segment in %s: %d streams", file, s->nb_streams);
        AVPacket *pkt = av_packet_alloc();
        ret = av_read_frame(s, pkt);
        CHECK(ret == AVERROR_EOF, "no segment in %s: read: %s", file, av_err2str(ret));
        av_packet_free(&pkt);
        avformat_close_input(&s);
    }
}

// Several players read manifests at once: one that is done must not free
// libxml2's state under the others. The fragment a manifest lists is asked for,
// and refused, so the open ends there.
static int refuse(AVFormatContext *s, AVIOContext **pb, const char *url, int flags, AVDictionary **opts)
{
    *(bool *)s->opaque |= !strcmp(url, "http://127.0.0.1/0.ts");
    return AVERROR(EIO);
}

static void *read_manifests(void *arg)
{
    static const char mpd[] = "<?xml version=\"1.0\"?>\n<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\" "
                              "mediaPresentationDuration=\"PT1S\"><BaseURL>http://127.0.0.1/</BaseURL><Period>"
                              "<AdaptationSet contentType=\"video\"><Representation id=\"0\" bandwidth=\"1000\">"
                              "<SegmentTemplate media=\"$Number$.ts\" startNumber=\"0\" duration=\"1\"/>"
                              "</Representation></AdaptationSet></Period></MPD>";
    intptr_t unread = 0;
    for (int i = 0; i < 1000; i++) {
        struct memory m = {.size = sizeof(mpd) - 1};
        bool asked = false;
        memcpy(m.data, mpd, m.size);
        AVFormatContext *s = avformat_alloc_context();
        AVIOContext *pb = s->pb = avio_alloc_context(av_malloc(4096), 4096, 0, &m, read_memory, NULL, NULL);
        s->opaque = &asked;
        s->io_open = refuse;
        avformat_open_input(&s, "list.mpd", av_find_input_format("dash"), NULL);
        unread += !asked;
        avformat_close_input(&s);
        av_freep(&pb->buffer);
        avio_context_free(&pb);
    }
    return (void *)unread;
}

static void manifests(void)
{
    pthread_t t[4];
    av_log_set_level(AV_LOG_QUIET);
    for (int i = 0; i < 4; i++)
        pthread_create(&t[i], NULL, read_manifests, NULL);
    for (int i = 0; i < 4; i++) {
        void *unread;
        pthread_join(t[i], &unread);
        CHECK(!unread, "manifests at once: %d not read", (int)(intptr_t)unread);
    }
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
    make_pictures();
    pthread_t t;
    pthread_create(&t, NULL, serve, (void *)(intptr_t)fd);

    play("libavformat's playlist and segments", 0, 0, 3);
    play("the caller's playlist (mpv)", 1, 0, 2);
    play("the caller's playlist and segments", 1, 1, SEGMENTS);

    faults();
    outages();
    masters();
    no_segments();
    manifests();

    if (failures)
        return 1;
    printf("test_hls_persistent: ok\n");
    return 0;
}
