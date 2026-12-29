// Behavioral regression for spdifenc's TrueHD MAT packing across the branches
// of a seamless-branching disc's remux (patches 0039 and 0050).
//
// A TrueHD unit's input_timing names its place on the IEC 61937 carrier: 64
// carrier bytes per 48 kHz sample, so 2560 bytes per 40-sample unit, and
// spdifenc pads between units to keep them there. Major syncs also carry
// output_timing, when the unit plays; the difference is how far ahead of that
// the unit arrives (its advance). At a branch either of them can jump:
//
// - edde746/plezy#2925: output_timing runs on, input_timing jumps by 1821
//   samples. n8.0.4 rejects padding of half a MAT frame or more, so every
//   later unit went out ~114 KB early.
// - edde746/plezy#3436: the remux dropped a unit, so output_timing jumps by
//   one unit more than it should ("expected 23512 got 23552"), and the advance
//   grows from 147 to 190. Keeping the output contiguous would put the unit
//   before the one that precedes it. Patch 0039 alone then drops all padding,
//   and every later unit is 1678 bytes ahead of its input_timing. Where the
//   advance grows less it leaves them 2560 bytes ahead.
//
// Either way the receiver stayed silent until the carrier was interrupted.
//
// This encodes noise with FFmpeg's TrueHD encoder, joins pieces of it as such
// a remux does, rewrites their timing (and the checks over it), and drives the
// real spdif muxer with the result. The MAT frames it writes are then read as
// a receiver would: every code in its place, every unit whole, in order and at
// the carrier offset it belongs, and decoded back to the encoder's input.

#include <inttypes.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <libavcodec/avcodec.h>
#include <libavcodec/mlp.h>
#include <libavformat/avformat.h>
#include <libavutil/channel_layout.h>
#include <libavutil/intreadwrite.h>
#include <libavutil/mem.h>
#include <libavutil/opt.h>

#define ARRAY_LEN(a) (sizeof(a) / sizeof((a)[0]))

#define CHANNELS 6
#define ENCODED_UNITS 1024
#define MAJOR_SYNC_EVERY 16
#define UNIT_SLOT 2560 // carrier bytes per unit at every rate
#define MAX_UNITS 1024
#define OUTPUT_TIMING_BASE 64000 // both timings wrap in the first piece

// spdifenc's MAT layout: a 61424-byte frame every 61440 carrier bytes, each
// burst led by the 8-byte IEC 61937 preamble and closed by 8 zero bytes.
#define MAT_PKT_OFFSET 61440
#define MAT_FRAME_SIZE 61424
#define BURST_HEADER 8
#define MAT_START_LEN 20
#define MAT_MIDDLE_POS 30708
#define MAT_MIDDLE_LEN 12
#define MAT_END_LEN 16
#define MAT_END_POS (MAT_FRAME_SIZE - MAT_END_LEN)

// A unit whose carrier offset falls inside the end code, the gap after it or
// the next frame's start code begins right after them: at most 16 + 16 + 20
// bytes late. The next unit's padding takes the difference back.
#define CODE_SLACK 52

static const uint8_t mat_start_code[MAT_START_LEN] = {
    0x07, 0x9E, 0x00, 0x03, 0x84, 0x01, 0x01, 0x01, 0x80, 0x00,
    0x56, 0xA5, 0x3B, 0xF4, 0x81, 0x83, 0x49, 0x80, 0x77, 0xE0,
};
static const uint8_t mat_middle_code[MAT_MIDDLE_LEN] = {
    0xC3, 0xC1, 0x42, 0x49, 0x3B, 0xFA, 0x82, 0x83, 0x49, 0x80, 0x77, 0xE0,
};
static const uint8_t mat_end_code[MAT_END_LEN] = {
    0xC3, 0xC2, 0xC0, 0xC4, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x97, 0x11,
};

// A run of consecutive units. All but the first piece open with a branch.
struct piece {
    int units;
    int output_gap;     // samples output_timing jumps by, beyond running on
    int advance, advance_end; // samples a unit arrives ahead of its output
    int step;           // samples on the carrier from the unit before the branch
};

static const struct scenario {
    const char *name;
    int rate;
    int seek; // start at the last major sync before the first branch
    struct piece pieces[6];
} scenarios[] = {
    {"a unit dropped, a longer advance (plezy#3436)", 48000, 0,
     {{100, 0, 160, 147, 0}, {180, 40, 190, 175, 37}}},
    {"the same at 96 kHz", 96000, 0,
     {{100, 0, 320, 294, 0}, {180, 80, 380, 350, 74}}},
    {"the same right after a seek", 48000, 1,
     {{100, 0, 160, 147, 0}, {180, 40, 190, 175, 37}}},
    // 0039 finds room for the unit here, but too early by the missing one.
    {"a unit dropped, the same advance", 48000, 0,
     {{100, 0, 160, 147, 0}, {180, 40, 147, 160, 80}}},
    {"that one right after a seek", 48000, 1,
     {{100, 0, 160, 147, 0}, {180, 40, 147, 160, 80}}},
    {"a unit dropped, nearly the most padding 0039 takes", 48000, 0,
     {{120, 0, 1000, 2015, 0}, {180, 40, 150, 160, 1945}}},
    // What 0039 places right stays as it was. A row that passes both without
    // 0050 and with it is byte-identical: the checks leave no byte open.
    {"no unit dropped, a longer advance that fits", 48000, 0,
     {{100, 0, 160, 147, 0}, {60, 17960, 160, 147, 27}, {60, 39, 160, 147, 27},
      {60, 41, 160, 150, 27}}},
    // Two or more missing units look like unrelated timing by chance on the
    // same grid. No remux is known to leave them; 0039's place is kept.
    {"two units dropped, a longer advance that fits", 48000, 0,
     {{100, 0, 160, 147, 0}, {180, 80, 160, 150, 27}}},
    {"two units dropped, a longer advance", 48000, 0,
     {{100, 0, 160, 147, 0}, {180, 80, 190, 175, 40}}},
    {"input_timing jumps, twice (plezy#2925)", 48000, 0,
     {{120, 0, 1000, 1961, 0}, {210, 0, 180, 1897, 1821}, {120, 0, 180, 150, 1757}}},
    // The output stays contiguous, as 0039 has it, which real receivers play.
    {"a unit repeated, a shorter advance", 48000, 0,
     {{120, 0, 1000, 1955, 0}, {180, -40, 181, 170, 1814}}},
    {"unrelated timing, a shorter advance", 48000, 0,
     {{120, 0, 1000, 1928, 0}, {180, 17960, 181, 170, 1787}}},
    // Nothing tells the place of the unit: the one before gets its nominal
    // space, also if input_timing happens to land within two MAT frames.
    {"unrelated timing, a longer advance", 48000, 0,
     {{100, 0, 160, 147, 0}, {180, 17960, 190, 175, 40}}},
    {"unrelated timing close by, a longer advance", 48000, 0,
     {{100, 0, 160, 147, 0}, {180, 1800, 190, 175, 40}}},
    {"a unit repeated, a longer advance", 48000, 0,
     {{100, 0, 160, 147, 0}, {180, -40, 190, 175, 40}}},
    {"several branches of every kind", 48000, 0,
     {{100, 0, 160, 147, 0}, {230, 40, 190, 1961, 37}, {70, 0, 180, 147, 1821},
      {50, 17960, 190, 147, 40}, {90, 40, 190, 160, 37}}},
};

struct encoded {
    int rate, samples; // per unit
    int32_t *pcm;      // interleaved, 24 bits in the high bytes
    AVPacket *units[ENCODED_UNITS];
};

struct unit {
    uint8_t *data;
    int size;
    int source;       // its number in the encoder's output
    int64_t place;    // carrier offset it belongs at
};

struct sink {
    uint8_t *data;
    size_t len, cap;
};

static int failures;
static int decoder_errors;

#define CHECK(cond, ...)                                                       \
    do {                                                                       \
        if (!(cond)) {                                                         \
            fprintf(stderr, "FAIL %s:%d: ", __FILE__, __LINE__);               \
            fprintf(stderr, __VA_ARGS__);                                      \
            fputc('\n', stderr);                                               \
            failures++;                                                        \
        }                                                                      \
    } while (0)

#define REQUIRE(cond)                                                          \
    do {                                                                       \
        if (!(cond)) {                                                         \
            fprintf(stderr, "%s:%d: setup failed: %s\n", __FILE__, __LINE__, #cond); \
            exit(1);                                                           \
        }                                                                      \
    } while (0)

static void log_callback(void *avcl, int level, const char *fmt, va_list args)
{
    // The decoder logs a wrong check over the rewritten timing, and decodes.
    // Its lossless check only warns; at a join it covers samples left out.
    if (level <= AV_LOG_ERROR) {
        decoder_errors++;
        vfprintf(stderr, fmt, args);
    }
}

static int sink_write(void *opaque, const uint8_t *buf, int size)
{
    struct sink *s = opaque;
    if (s->len + size > s->cap) {
        size_t cap = s->cap ? s->cap * 2 : 1 << 20;
        while (cap < s->len + size)
            cap *= 2;
        uint8_t *data = realloc(s->data, cap);
        if (!data)
            return AVERROR(ENOMEM);
        s->data = data;
        s->cap = cap;
    }
    memcpy(s->data + s->len, buf, size);
    s->len += size;
    return size;
}

// Noise whose level changes every few units, for units of very different sizes.
static void encode(struct encoded *e, int rate)
{
    const AVCodec *codec = avcodec_find_encoder(AV_CODEC_ID_TRUEHD);
    AVCodecContext *c = avcodec_alloc_context3(codec);
    AVFrame *frame = av_frame_alloc();
    REQUIRE(c && frame);
    c->sample_rate = rate;
    c->sample_fmt = AV_SAMPLE_FMT_S32P;
    c->bits_per_raw_sample = 24;
    c->time_base = (AVRational){1, rate};
    c->strict_std_compliance = FF_COMPLIANCE_EXPERIMENTAL;
    c->ch_layout = (AVChannelLayout)AV_CHANNEL_LAYOUT_5POINT1;
    REQUIRE(av_opt_set_int(c->priv_data, "max_interval", MAJOR_SYNC_EVERY, 0) >= 0);
    REQUIRE(avcodec_open2(c, codec, NULL) >= 0);

    e->rate = rate;
    e->samples = c->frame_size;
    const size_t values = (size_t)e->samples * CHANNELS;
    e->pcm = malloc(ENCODED_UNITS * values * sizeof(*e->pcm));
    REQUIRE(e->pcm && e->samples == rate / 1200);
    uint32_t seed = 1;
    for (size_t n = 0; n < ENCODED_UNITS * values; n++) {
        seed = seed * 1664525u + 1013904223u;
        const int quiet = 1 + (n / values / 5 * 7) % 15;
        e->pcm[n] = ((int32_t)seed >> quiet) & ~0xff;
    }

    int got = 0;
    for (int k = 0; k <= ENCODED_UNITS; k++) {
        if (k < ENCODED_UNITS) {
            frame->format = c->sample_fmt;
            frame->nb_samples = e->samples;
            frame->sample_rate = rate;
            REQUIRE(av_channel_layout_copy(&frame->ch_layout, &c->ch_layout) >= 0);
            REQUIRE(av_frame_get_buffer(frame, 0) >= 0);
            for (size_t n = 0; n < values; n++)
                ((int32_t *)frame->extended_data[n % CHANNELS])[n / CHANNELS] =
                    e->pcm[k * values + n];
            frame->pts = (int64_t)k * e->samples;
        }
        REQUIRE(avcodec_send_frame(c, k < ENCODED_UNITS ? frame : NULL) >= 0);
        av_frame_unref(frame);
        for (;;) {
            AVPacket *pkt = av_packet_alloc();
            REQUIRE(pkt);
            if (avcodec_receive_packet(c, pkt) < 0) {
                av_packet_free(&pkt);
                break;
            }
            REQUIRE(got < ENCODED_UNITS);
            e->units[got++] = pkt;
        }
    }
    REQUIRE(got == ENCODED_UNITS);
    av_frame_free(&frame);
    avcodec_free_context(&c);
}

static int is_major_sync(const uint8_t *u)
{
    return AV_RB32(u + 4) == 0xf8726fba;
}

static int major_sync_size(const uint8_t *u)
{
    return 28 + (u[29] & 1 ? 2 + (u[30] >> 4) * 2 : 0);
}

// Rewrite a unit's timing fields and every check that covers them.
static void set_timing(uint8_t *u, int substreams, uint16_t input, uint16_t output)
{
    const int major = is_major_sync(u);
    uint8_t *dir = u + 4 + (major ? major_sync_size(u) : 0);
    uint8_t *segments = dir;
    for (int i = 0; i < substreams; i++)
        segments += segments[0] & 0x80 ? 4 : 2;

    AV_WB16(u + 2, input);
    const uint8_t *entry = dir;
    int start = 0;
    for (int i = 0; major && i < substreams; i++) {
        const int word = AV_RB16(entry);
        const int end = (word & 0xfff) * 2;
        uint8_t *s = segments + start;
        const int len = end - start;
        // Block and restart header present, then the restart sync word.
        REQUIRE(AV_RB16(s) == (0xc000 | 0x31ea));
        AV_WB16(s + 2, output);
        // The restart header's own checksum closes it, after 6 bits for each
        // of its matrix channels.
        const int bits = 113 + 6 * ((s[5] >> 4) + 1), at = 2 + bits;
        const unsigned sum = ff_mlp_restart_checksum(s, bits);
        const int shift = 8 - at % 8;
        const unsigned old = AV_RB16(s + at / 8);
        AV_WB16(s + at / 8, (old & ~(0xffu << shift)) | sum << shift);
        if (word & 0x2000) {
            s[len - 2] = ff_mlp_calculate_parity(s, len - 2) ^ 0xa9;
            s[len - 1] = ff_mlp_checksum8(s, len - 2);
        }
        entry += word & 0x8000 ? 4 : 2;
        start = end;
    }

    u[0] &= 0x0f;
    uint8_t nibbles = ff_mlp_calculate_parity(u, 4) ^
                      ff_mlp_calculate_parity(dir, segments - dir);
    u[0] |= (((nibbles >> 4) ^ nibbles) & 0xf) << 4 ^ 0xf0;
}

// Join the scenario's pieces, the first `phase` units longer so that the
// branches move through the MAT frame. Returns the number of units.
static int build(const struct encoded *e, const struct scenario *sc, int phase,
                 struct unit *units)
{
    const int bytes_per_sample = UNIT_SLOT / e->samples;
    const int substreams = e->units[0]->data[20] >> 4;
    int count = 0, source = 0;
    uint16_t output = OUTPUT_TIMING_BASE, prev_input = 0;
    int64_t place = 0;

    for (size_t p = 0; p < ARRAY_LEN(sc->pieces) && sc->pieces[p].units; p++) {
        const struct piece *piece = &sc->pieces[p];
        const int len = piece->units + (p ? 0 : phase);
        output += piece->output_gap;
        for (int k = 0; k < len; k++) {
            const int advance = piece->advance +
                (piece->advance_end - piece->advance) * k / (len - 1);
            const uint16_t input = output - e->samples - advance;
            REQUIRE(count < MAX_UNITS && source + k < ENCODED_UNITS);
            struct unit *u = &units[count];
            const AVPacket *pkt = e->units[source + k];
            REQUIRE(is_major_sync(pkt->data) == ((source + k) % MAJOR_SYNC_EVERY == 0));
            u->size = pkt->size;
            u->source = source + k;
            u->data = malloc(pkt->size);
            REQUIRE(u->data);
            memcpy(u->data, pkt->data, pkt->size);
            set_timing(u->data, substreams, input, output);

            if (count) {
                const int step = p && !k ? piece->step : (uint16_t)(input - prev_input);
                // The stream must leave the unit before this one its room.
                REQUIRE(step * bytes_per_sample >= units[count - 1].size + CODE_SLACK);
                place += step * bytes_per_sample;
            }
            u->place = place;
            prev_input = input;
            output += e->samples;
            count++;
        }
        source = (source + len + 2 * MAJOR_SYNC_EVERY - 1) /
                 MAJOR_SYNC_EVERY * MAJOR_SYNC_EVERY;
    }
    return count;
}

// As mpv's ad_spdif feeds it: one unit per packet, no timestamps, the output
// flushed after each, a new muxer after a seek.
static void mux(const struct unit *units, int count, int rate, struct sink *out)
{
    AVFormatContext *oc = NULL;
    REQUIRE(avformat_alloc_output_context2(&oc, NULL, "spdif", NULL) >= 0);
    AVStream *st = avformat_new_stream(oc, NULL);
    uint8_t *iobuf = av_malloc(4096);
    AVPacket *pkt = av_packet_alloc();
    REQUIRE(st && iobuf && pkt);
    st->codecpar->codec_type = AVMEDIA_TYPE_AUDIO;
    st->codecpar->codec_id = AV_CODEC_ID_TRUEHD;
    st->codecpar->sample_rate = rate;
    av_channel_layout_default(&st->codecpar->ch_layout, CHANNELS);
    oc->pb = avio_alloc_context(iobuf, 4096, 1, out, NULL, sink_write, NULL);
    REQUIRE(oc->pb && avformat_write_header(oc, NULL) >= 0);

    for (int k = 0; k < count; k++) {
        REQUIRE(av_new_packet(pkt, units[k].size) >= 0);
        memcpy(pkt->data, units[k].data, units[k].size);
        pkt->pts = pkt->dts = 0;
        const size_t before = out->len;
        const int ret = av_write_frame(oc, pkt);
        av_packet_unref(pkt);
        avio_flush(oc->pb);
        CHECK(ret >= 0, "unit %d: av_write_frame failed (%d)", k, ret);
        CHECK(out->len - before <= MAT_PKT_OFFSET, "unit %d: %zu bytes written at once",
              k, out->len - before);
    }

    av_packet_free(&pkt);
    av_freep(&oc->pb->buffer);
    avio_context_free(&oc->pb);
    avformat_free_context(oc);
}

static int in_code(size_t pos)
{
    size_t j = pos % MAT_PKT_OFFSET;
    return j < MAT_START_LEN || (j >= MAT_MIDDLE_POS && j < MAT_MIDDLE_POS + MAT_MIDDLE_LEN) ||
           j >= MAT_END_POS;
}

// The carrier timeline: each burst's MAT frame, un-swapped from the 16-bit
// words the muxer wrote, then the inter-frame gap.
static uint8_t *unpack_bursts(const struct sink *out)
{
    CHECK(out->len % MAT_PKT_OFFSET == 0, "%zu output bytes are not whole bursts", out->len);
    const size_t bursts = out->len / MAT_PKT_OFFSET;
    uint8_t *tl = calloc(bursts + 1, MAT_PKT_OFFSET);
    REQUIRE(tl);
    static const uint8_t zeros[8];
    for (size_t b = 0; b < bursts; b++) {
        const uint8_t *burst = out->data + b * MAT_PKT_OFFSET;
        uint8_t *mat = tl + b * MAT_PKT_OFFSET;
        CHECK(AV_RL16(burst) == 0xF872 && AV_RL16(burst + 2) == 0x4E1F &&
                  AV_RL16(burst + 4) == 0x16 && AV_RL16(burst + 6) == MAT_FRAME_SIZE,
              "burst %zu: not a TrueHD MAT burst preamble", b);
        for (size_t j = 0; j < MAT_FRAME_SIZE; j++)
            mat[j] = burst[BURST_HEADER + (j ^ 1)];
        CHECK(!memcmp(mat, mat_start_code, MAT_START_LEN), "burst %zu: no start code", b);
        CHECK(!memcmp(mat + MAT_MIDDLE_POS, mat_middle_code, MAT_MIDDLE_LEN),
              "burst %zu: no middle code", b);
        CHECK(!memcmp(mat + MAT_END_POS, mat_end_code, MAT_END_LEN),
              "burst %zu: no end code", b);
        CHECK(!memcmp(burst + BURST_HEADER + MAT_FRAME_SIZE, zeros, sizeof(zeros)),
              "burst %zu: the gap after the frame is not empty", b);
    }
    return tl;
}

// Decode a unit read off the carrier and compare it with what was encoded.
static void check_samples(AVCodecContext *dec, const struct encoded *e, int k,
                          const struct unit *u, const uint8_t *data)
{
    AVPacket *pkt = av_packet_alloc();
    AVFrame *frame = av_frame_alloc();
    REQUIRE(pkt && frame && av_new_packet(pkt, u->size) >= 0);
    memcpy(pkt->data, data, u->size);
    const int sent = avcodec_send_packet(dec, pkt);
    const int got = avcodec_receive_frame(dec, frame);
    const size_t values = (size_t)e->samples * CHANNELS;
    CHECK(sent >= 0 && got >= 0 && frame->nb_samples == e->samples &&
              frame->format == AV_SAMPLE_FMT_S32 && frame->ch_layout.nb_channels == CHANNELS,
          "unit %d does not decode (%d, %d)", k, sent, got);
    CHECK(failures || !memcmp(frame->data[0], e->pcm + u->source * values,
                              values * sizeof(*e->pcm)),
          "unit %d decodes to other samples than were encoded", k);
    av_frame_free(&frame);
    av_packet_free(&pkt);
}

// Read the units off the carrier in order: zero padding and MAT codes before a
// unit, its bytes around the codes. Units still in the frame being filled when
// the input ran out were never written and end the walk.
static int check_carrier(const struct encoded *e, const struct unit *units, int count,
                         const uint8_t *tl, size_t len)
{
    AVCodecContext *dec = avcodec_alloc_context3(avcodec_find_decoder(AV_CODEC_ID_TRUEHD));
    REQUIRE(dec && avcodec_open2(dec, NULL, NULL) >= 0);
    uint8_t data[2 * 0xfff];
    int k = 0;
    size_t pos = 0;
    for (; k < count && !failures; k++) {
        const struct unit *u = &units[k];
        while (pos < len && (in_code(pos) || !AV_RB16(tl + pos)))
            pos += 2;
        if (pos >= len)
            break;
        size_t place = u->place - units[0].place;
        while (in_code(place))
            place++;
        CHECK(pos == place,
              "unit %d (input_timing %d): %" PRId64 " bytes from its place on the carrier",
              k, AV_RB16(u->data + 2), (int64_t)pos - (int64_t)place);
        int i = 0;
        for (; i < u->size; i++, pos++) {
            while (pos < len && in_code(pos))
                pos++;
            if (pos >= len)
                break;
            data[i] = tl[pos];
        }
        if (i < u->size)
            break;
        CHECK(!memcmp(data, u->data, u->size), "unit %d is not whole", k);
        check_samples(dec, e, k, u, data);
        CHECK(!decoder_errors, "unit %d: the decoder reported errors", k);
    }
    avcodec_free_context(&dec);
    return k;
}

int main(void)
{
    static struct encoded encodes[2];
    static struct unit units[MAX_UNITS];
    av_log_set_callback(log_callback);
    encode(&encodes[0], 48000);
    encode(&encodes[1], 96000);

    int failed = 0;
    for (size_t n = 0; n < ARRAY_LEN(scenarios); n++) {
        const struct scenario *sc = &scenarios[n];
        const struct encoded *e = &encodes[sc->rate == 96000];
        int written = 0;
        failures = 0;
        // 24 units fill a MAT frame.
        for (int phase = 0; phase < 24 && !failures; phase++) {
            const int count = build(e, sc, phase, units);
            const int branch = sc->pieces[0].units + phase;
            const int first = sc->seek ? (branch - 1) / MAJOR_SYNC_EVERY * MAJOR_SYNC_EVERY : 0;

            struct sink out = {0};
            decoder_errors = 0;
            mux(units + first, count - first, sc->rate, &out);
            uint8_t *tl = unpack_bursts(&out);
            const int read = check_carrier(e, units + first, count - first, tl, out.len);
            // The carrier runs exactly as long as the units on it: nothing but
            // the frame being filled is missing.
            const int64_t end = units[count - 1].place - units[first].place;
            CHECK(failures || ((int64_t)out.len > end - MAT_PKT_OFFSET &&
                               (int64_t)out.len <= end + UNIT_SLOT + CODE_SLACK),
                  "%zu carrier bytes for units that take %" PRId64, out.len, end);
            CHECK(failures || first + read > branch, "no unit after the branch was read");
            if (failures)
                fprintf(stderr, "  with the first branch at unit %d of a stream read from %d\n",
                        branch, first);
            written += read;
            free(tl);
            free(out.data);
            for (int k = 0; k < count; k++)
                free(units[k].data);
        }
        printf("%s: %s (%d units)\n", failures ? "FAIL" : "ok", sc->name, written);
        failed += !!failures;
    }

    for (size_t n = 0; n < ARRAY_LEN(encodes); n++) {
        for (int k = 0; k < ENCODED_UNITS; k++)
            av_packet_free(&encodes[n].units[k]);
        free(encodes[n].pcm);
    }
    return !!failed;
}
