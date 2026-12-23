// Behavioral regression for the libass series' threaded rendering: a frame
// must not depend on which thread got to an event first. A font's fallback
// faces are the exception to beware of: a glyph the style's font lacks comes
// from the first face added that has it, so the order in which events add
// faces decides which font shows. Render the same seeks with one thread and
// with eight, each time with fresh renderers (the faces are kept for a
// renderer's lifetime), over events in scripts that a Latin font lacks.
#include "libass/ass.h"
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>

#define EVENTS 400
#define ROUNDS 60
#define FRAMES 6

static const char header[] =
    "[Script Info]\nScriptType: v4.00+\nPlayResX: 1280\nPlayResY: 720\n\n"
    "[V4+ Styles]\n"
    "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, "
    "BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, "
    "BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
    "Style: S0,Arial,30,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,2,1,2,10,10,10,1\n"
    "Style: S1,Helvetica Bold,32,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,-1,0,0,0,100,100,0,0,1,2,1,2,10,10,10,1\n"
    "Style: S2,Helvetica,34,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,-1,0,0,100,100,0,0,1,2,1,2,10,10,10,1\n"
    "Style: S3,No Such Font,36,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,2,1,2,10,10,10,1\n\n"
    "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n";

static const char *const texts[] = {
    "Hello", "日本語", "Привет", "العرب", "שלום", "हि", "♪ ✓", "한국", "ไทย",
};
#define TEXTS (int) (sizeof(texts) / sizeof(texts[0]))

static void quiet(int level, const char *fmt, va_list args, void *data)
{
    (void) level; (void) fmt; (void) args; (void) data;
}

static uint64_t mix(uint64_t hash, uint32_t value)
{
    return (hash ^ value) * UINT64_C(1099511628211);
}

static uint64_t frame_hash(const ASS_Image *img)
{
    uint64_t hash = UINT64_C(14695981039346656037);
    for (; img; img = img->next) {
        hash = mix(hash, img->w);
        hash = mix(hash, img->h);
        hash = mix(hash, img->dst_x);
        hash = mix(hash, img->dst_y);
        hash = mix(hash, img->color);
        for (int y = 0; y < img->h; y++)
            for (int x = 0; x < img->w; x++)
                hash = mix(hash, img->bitmap[(size_t) y * img->stride + x]);
    }
    return hash;
}

static bool render(ASS_Library *library, char *script, size_t size,
                   unsigned threads, uint64_t *hashes)
{
    ASS_Renderer *renderer = ass_renderer_init(library);
    ASS_Track *track = ass_read_memory(library, script, size, NULL);
    if (!renderer || !track)
        return false;
    ass_set_threads(renderer, threads);
    ass_set_frame_size(renderer, 640, 360);
    ass_set_fonts(renderer, NULL, "Arial", ASS_FONTPROVIDER_AUTODETECT, NULL, 1);
    for (int i = 0; i < FRAMES; i++)
        hashes[i] = frame_hash(ass_render_frame(renderer, track, i * 7919 % 41000, NULL));
    ass_free_track(track);
    ass_renderer_done(renderer);
    return true;
}

int main(void)
{
    size_t capacity = sizeof(header) + EVENTS * 256, size = sizeof(header) - 1;
    char *script = malloc(capacity);
    ASS_Library *library = ass_library_init();
    if (!script || !library) {
        fprintf(stderr, "FAIL: libass init\n");
        return 1;
    }
    ass_set_message_cb(library, quiet, NULL);
    memcpy(script, header, size);
    for (int i = 0; i < EVENTS; i++) {
        int start = i % 40;
        size += snprintf(script + size, capacity - size,
            "Dialogue: %d,0:00:%02d.00,0:00:%02d.50,S%d,,0,0,0,,{\\move(%d,100,%d,500)}%s %s\n",
            i % 3, start, start + 1 + i % 3, (i * 3 + i / 7) % 4,
            i * 37 % 1200, i * 91 % 1200, texts[(i * 7 + i / 11) % TEXTS],
            texts[(i + i / 5) % TEXTS]);
    }

    int differing = 0;
    for (int round = 0; round < ROUNDS; round++) {
        uint64_t serial[FRAMES], threaded[FRAMES];
        if (!render(library, script, size, 1, serial) ||
            !render(library, script, size, 8, threaded)) {
            fprintf(stderr, "FAIL: libass renderer or track init\n");
            return 1;
        }
        for (int i = 0; i < FRAMES; i++)
            differing += serial[i] != threaded[i];
    }
    ass_library_done(library);
    free(script);
    if (differing) {
        fprintf(stderr, "FAIL: %d of %d frames rendered by 8 threads differ from one thread's\n",
                differing, ROUNDS * FRAMES);
        return 1;
    }
    printf("PASS: 8 threads render the frames one thread does, fallback fonts included\n");
    return 0;
}
