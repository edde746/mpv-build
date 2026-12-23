// Behavioral regression for mpv patch 0262, built by test_demux_programs.sh.
//
// What must hold for a file with several programs, whose tracks mpv lists only
// for the selected one:
//   - the first program with video is selected, not a radio station before it;
//   - without video, the first program that has a track;
//   - HLS variants go by their bitrate, and --edition wins.
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define MPMAX(a, b) ((a) > (b) ? (a) : (b))
#define MP_VERBOSE(ctx, ...) ((void)(ctx))
#define MP_TARRAY_APPEND(ctx, a, n, ...) \
    do { (a) = realloc(a, ((n) + 1) * sizeof(*(a))); (a)[(n)++] = __VA_ARGS__; } while (0)
#define TA_FREEP(p) ((void)(p))
#define talloc_free(p) ((void)(p))
#define talloc_zero(ctx, type) ((type *)calloc(1, sizeof(type)))
#define talloc_zero_array(ctx, type, n) ((type *)calloc(n, sizeof(type)))
#define talloc_memdup(ctx, p, size) memcpy(malloc(size), p, size)
#define mp_tprintf_buf(buf, size, ...) (snprintf(buf, size, __VA_ARGS__), buf)

enum stream_type { STREAM_VIDEO, STREAM_AUDIO };
struct mp_tags { const char *bitrate; };
typedef struct { const char *bitrate; } AVDictionary;
typedef struct AVProgram {
    int id;
    unsigned nb_stream_indexes;
    unsigned stream_index[4];
    AVDictionary *metadata;
} AVProgram;
typedef struct { AVProgram **programs; unsigned nb_programs; } AVFormatContext;
struct sh_stream { enum stream_type type; struct mp_tags *tags; };
struct stream_info { struct sh_stream *sh; };
typedef struct { AVFormatContext *avfc; struct stream_info **streams; int num_streams; } lavf_priv_t;
struct demux_edition { int demuxer_id; struct mp_tags *metadata; };
typedef struct demuxer {
    void *priv, *global;
    struct demux_edition *editions;
    int num_editions, edition;
    bool edition_is_track_mapping;
} demuxer_t;
struct MPOpts { int hls_bitrate, edition_id; bool flatten_editions; };

static struct MPOpts opts;
static int mp_opt_root;
static void *mp_get_config_group(void *ctx, void *global, int *root)
{
    (void)ctx, (void)global, (void)root;
    return &opts;
}
static void mp_tags_copy_from_av_dictionary(struct mp_tags *tags, AVDictionary *dict)
{
    tags->bitrate = dict->bitrate;
}
static char *mp_tags_get_str(struct mp_tags *tags, const char *key)
{
    return strcmp(key, "variant_bitrate") ? NULL : (char *)tags->bitrate;
}
static void mp_tags_set_str(struct mp_tags *tags, const char *key, const char *value)
{
    (void)tags, (void)key, (void)value;
}
static char *demux_compose_edition_title(demuxer_t *a, demuxer_t *b, int id, const char *prefix)
{
    (void)a, (void)b, (void)id, (void)prefix;
    return NULL;
}
static int dict_get_decimal(AVDictionary *dict, const char *key, int def)
{
    (void)key;
    return dict->bitrate ? atoi(dict->bitrate) : def;
}

#include "programs.inc"

static int failures;
static struct mp_tags no_tags;

// Each program's tracks (v, a), in the order of their ids; the bitrates of HLS.
static void check(const char *what, const char *const tracks[3], const char *const bitrates[3],
                  int edition, int want)
{
    struct sh_stream sh[12];
    struct stream_info info[12], *infos[12];
    AVProgram progs[3], *list[3];
    AVDictionary meta[3];
    int num = 0;
    for (int n = 0; n < 3; n++) {
        meta[n].bitrate = bitrates ? bitrates[n] : NULL;
        progs[n] = (AVProgram){.id = 10 + n, .metadata = &meta[n]};
        list[2 - n] = &progs[n];    // (FFmpeg finds them in any order.)
        for (const char *t = tracks[n]; *t; t++, num++) {
            sh[num] = (struct sh_stream){*t == 'v' ? STREAM_VIDEO : STREAM_AUDIO, &no_tags};
            info[num].sh = &sh[num];
            infos[num] = &info[num];
            progs[n].stream_index[progs[n].nb_stream_indexes++] = num;
        }
    }
    AVFormatContext avfc = {list, 3};
    lavf_priv_t priv = {&avfc, infos, num};
    demuxer_t demuxer = {.priv = &priv};
    opts = (struct MPOpts){.hls_bitrate = INT32_MAX, .edition_id = edition};
    build_editions(&demuxer);
    if (demuxer.num_editions != 3 || demuxer.edition != want) {
        printf("FAIL: %s: program %d of %d selected, want %d\n", what, demuxer.edition,
               demuxer.num_editions, want);
        failures++;
    }
}

int main(void)
{
    const char *const radio_first[] = {"a", "va", "va"};
    const char *const no_video[] = {"", "a", "a"};
    const char *const empty[] = {"", "", ""};
    const char *const variants[] = {"va", "va", "a"};
    const char *const bitrates[] = {"900000", "3000000", "64000"};
    check("radio before television", radio_first, NULL, -1, 1);
    check("radio only", no_video, NULL, -1, 1);
    check("no tracks yet", empty, NULL, -1, 0);
    check("HLS", variants, bitrates, -1, 1);
    check("--edition", radio_first, NULL, 0, 0);
    if (failures)
        return 1;
    printf("test_demux_programs: ok\n");
    return 0;
}
