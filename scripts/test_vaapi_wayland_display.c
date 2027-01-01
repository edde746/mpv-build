// Behavioral regression for mpv patch 0268, built by test_vaapi_wayland_display.sh.
//
// What vaGetDisplayWl() of each libva answers, and what mpv may go on with:
//   - a display that libva opened is used as it is;
//   - one without a device (libva before 2.21) is freed once and not used;
//   - none (libva 2.21 and later, or no Wayland display at all) stays none.
#include <stdio.h>
#include <string.h>

#include <va/va.h>

struct ra { struct wl_display *wl; };
struct wl_display { int unused; };

static void *ra_get_native_resource(struct ra *ra, const char *name)
{
    return strcmp(name, "wl") == 0 ? ra->wl : NULL;
}

static VADisplay answer, freed;
static int num_asked, num_freed;

VADisplay vaGetDisplayWl(struct wl_display *display)
{
    num_asked++;
    return answer;
}

VAStatus vaTerminate(VADisplay dpy)
{
    freed = dpy;
    num_freed++;
    return VA_STATUS_SUCCESS;
}

#include "wayland_display.inc"

static int failures;

static void check(const char *name, struct wl_display *wl, VADisplay from_libva,
                  int asked, VADisplay used, int terminated)
{
    answer = from_libva;
    freed = NULL;
    num_asked = num_freed = 0;
    VADisplay got = create_wayland_va_display(&(struct ra){wl});
    if (got != used || num_asked != asked || num_freed != terminated ||
        (terminated && freed != from_libva))
    {
        fprintf(stderr, "%s: used %p of %p, asked %d times, freed %d times\n",
                name, got, from_libva, num_asked, num_freed);
        failures++;
    }
}

int main(void)
{
    struct wl_display wl = {0};
    int device;
    struct VADriverContext opened_driver = {.drm_state = &device}, failed_driver = {0};
    struct VADisplayContext opened = {.pDriverContext = &opened_driver};
    struct VADisplayContext failed = {.pDriverContext = &failed_driver};

    check("opened", &wl, &opened, 1, &opened, 0);
    check("not opened, libva 2.20", &wl, &failed, 1, NULL, 1);
    check("not opened, libva 2.21", &wl, NULL, 1, NULL, 0);
    check("no Wayland", NULL, &opened, 0, NULL, 0);

    if (failures)
        return 1;
    printf("test_vaapi_wayland_display: ok\n");
    return 0;
}
