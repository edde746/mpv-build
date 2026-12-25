// Behavioral regression for mpv patch 0265, built by test_demux_hls_master.sh.
//
// What must hold: of an HLS master's quality levels only the first is an entry,
// so the film doesn't start again in the next one at its end, while every line
// of an ordinary playlist and of an HLS media playlist still is one.
#include <stdbool.h>
#include <stdio.h>
#include <string.h>

#include "misc/bstr.h"
#include "mpv_talloc.h"

// What bstr.c takes from common.c.
unsigned int mp_log2(uint32_t v) { return 31 - __builtin_clz(v | 1); }
void mp_append_utf8_bstr(void *talloc_ctx, struct bstr *buf, uint32_t codepoint) {}

#define PROBE_SIZE 8192
enum demux_check { DEMUX_CHECK_NORMAL, DEMUX_CHECK_UNSAFE };
struct stream { char *url; };
struct playlist_entry { char *title, name[64]; };
struct playlist { struct playlist_entry *entries[8]; int num_entries; };
struct pl_parser {
    const char *text;
    struct stream *real_stream;
    struct playlist *pl;
    bool probing;
    enum demux_check check_level;
    const char *format;
};
static bool pl_eof(struct pl_parser *p) { return !*p->text; }
static bstr pl_get_line(struct pl_parser *p)
{
    size_t len = strcspn(p->text, "\n");
    bstr line = {(unsigned char *)p->text, len};
    p->text += len + (p->text[len] == '\n');
    return line;
}
static void pl_free_line(struct pl_parser *p, bstr line) {}
static void pl_add(struct pl_parser *p, bstr entry)
{
    struct playlist_entry *e = talloc_zero(p->pl, struct playlist_entry);
    snprintf(e->name, sizeof(e->name), "%.*s", BSTR_P(entry));
    p->pl->entries[p->pl->num_entries++] = e;
}
static struct playlist_entry *playlist_get_last(struct playlist *pl) { return pl->entries[pl->num_entries - 1]; }
static bstr mp_get_ext(bstr path) { return (bstr){0}; }
static int stream_read_peek(struct stream *s, void *buf, int size) { return 0; }
static bool maybe_text(bstr d) { return false; }

#include "parse_m3u.inc"

static int failures;
static void check(const char *what, const char *text, int entries, const char *first)
{
    struct stream s = {"http://host/list.m3u8"};
    struct playlist *pl = talloc_zero(NULL, struct playlist);
    struct pl_parser p = {.text = text, .real_stream = &s, .pl = pl};
    if (parse_m3u(&p) < 0 || pl->num_entries != entries || strcmp(pl->entries[0]->name, first)) {
        printf("FAIL: %s: %d entries, the first %s\n", what, pl->num_entries, pl->num_entries ? pl->entries[0]->name : "-");
        failures++;
    }
    talloc_free(pl);
}

int main(void)
{
    check("an HLS master",
          "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"en\",URI=\"en.m3u8\"\n"
          "#EXT-X-STREAM-INF:BANDWIDTH=1\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2\nhigh.m3u8\n", 1, "low.m3u8");
    check("an HLS media playlist",
          "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\n1.ts\n#EXTINF:6,\n2.ts\n#EXT-X-ENDLIST\n", 2, "1.ts");
    check("a list of channels",
          "#EXTM3U\n#EXTINF:-1,One\nhttp://host/one.m3u8\n#EXTINF:-1,Two\nhttp://host/two.m3u8\n", 2, "http://host/one.m3u8");
    if (failures)
        return 1;
    printf("test_demux_hls_master: ok\n");
    return 0;
}
