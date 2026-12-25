// Behavioral regression for mpv patch 0264, built by test_sub_rtl_order.sh.
//
// What must hold with --sub-vsfilter-bidi-compat=yes, by the direction libass is
// told to lay a converted track out in:
//   - a file whose right-to-left lines start with their full stop, as those
//     written for left-to-right players do, keeps the left-to-right direction;
//   - one whose lines end with it gets the detected direction, also with a few
//     lines of the other kind, and also if they come first;
//   - tags, ellipses, dashes, quotes, left-to-right lines and lines with
//     direction marks of their own decide nothing.
#include <stdbool.h>
#include <stdio.h>

#include "misc/bstr.h"
#include "misc/ctype.h"

// What bstr.c takes from common.c.
unsigned int mp_log2(uint32_t v) { return 31 - __builtin_clz(v | 1); }
void mp_append_utf8_bstr(void *talloc_ctx, struct bstr *buf, uint32_t codepoint) {}

#define MPMAX(a, b) ((a) > (b) ? (a) : (b))
#define MP_VERBOSE(ctx, ...) ((void)(ctx))
#define LIBASS_VERSION 0x01704000
enum { ASS_FEATURE_BIDI_BRACKETS, ASS_FEATURE_WHOLE_TEXT_LAYOUT };

typedef struct { int Encoding; } ASS_Style;
typedef struct { char *Text; } ASS_Event;
typedef struct { ASS_Style *styles; int n_styles; ASS_Event *events; int n_events; int features; } ASS_Track;
static void ass_track_set_feature(ASS_Track *track, int feature, int enable)
{
    track->features = (track->features & ~(1 << feature)) | enable << feature;
}

struct mp_subtitle_opts { bool sub_vsfilter_bidi_compat; };
struct sd_ass_priv { ASS_Track *ass_track, *shadow_track; int rtl_logical, rtl_ltr; bool rtl_auto; };
struct sd { void *priv; struct mp_subtitle_opts *opts; };

#include "rtl_order.inc"

static int failures;

// Decodes the lines one by one, as events of a track; `want` is whether the
// direction is detected at the end.
static void check(const char *what, bool want, const char *const *lines)
{
    ASS_Style style = {1}, shadow_style = {1};
    ASS_Event events[16];
    ASS_Track track = {&style, 1, events}, shadow = {&shadow_style, 1};
    struct sd_ass_priv ctx = {&track, &shadow};
    struct mp_subtitle_opts opts = {true};
    struct sd sd = {&ctx, &opts};
    set_base_direction(&sd, &track);
    for (int n = 0; lines[n]; n++) {
        events[track.n_events++].Text = (char *)lines[n];
        update_rtl_order(&sd, n);
    }
    if (style.Encoding != (want ? -1 : 1) || shadow_style.Encoding != style.Encoding || !track.features == want) {
        printf("FAIL: %s: encoding %d, features %d (%d to %d)\n", what, style.Encoding, track.features,
               ctx.rtl_logical, ctx.rtl_ltr);
        failures++;
    }
}
#define CHECK(what, want, ...) check(what, want, (const char *const[]){__VA_ARGS__, NULL})

int main(void)
{
    CHECK("written for left-to-right players", false, ".שלום עולם", ",מה שלומך\\N!טוב", "?באמת");
    CHECK("logical order", true, "שלום עולם.", "מה שלומך,\\Nטוב!", "באמת?");
    CHECK("Arabic, both", true, "مرحبا بالعالم.", "نعم، سأذهب،");
    CHECK("Arabic for left-to-right players", false, ".مرحبا بالعالم", "،نعم، سأذهب");
    CHECK("tags around the text", true, "{\\i1}שלום עולם.{\\i0}", "{\\an8}- כן.");
    CHECK("one line of the other kind first", true, ".שלום", "אחד.", "שניים.", "שלוש.", "ארבע.");
    CHECK("a few of the other kind", false, ".אחד", ".שניים", ".שלוש", "ארבע.", "חמש.");
    CHECK("a single line", false, "שלום.");
    CHECK("turned back by the rest of the file", false, "אחד.", "שניים.", ".שלוש", ".ארבע", ".חמש");
    CHECK("ellipses", false, "שלום...", "עולם...", "כן...");
    CHECK("dashes and quotes", false, "שלום -", "\"עולם\"", "כן -");
    CHECK("left-to-right text", false, "Hello.", "Привет, мир.", "Windows של דני.");
    CHECK("lines with marks", false, "\u202Bשלום עולם.\u202C", "\u200Fכן.", "\u200Fלא.");
    CHECK("broken UTF-8 and tags", false, "{\\i1", "\xff\xfe.", "", "\\", "\xd7");
    if (failures)
        return 1;
    printf("test_sub_rtl_order: ok\n");
    return 0;
}
