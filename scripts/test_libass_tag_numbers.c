// An override argument can end at another tag. Saturating a color, alpha
// or time must consume all its digits without swallowing the next tag.
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include "libass/ass_utils.h"

static int check(char *text, int base)
{
    char *end, *p = text;
    long long value = strtoll(text, &end, base);
    int32_t expected = value > INT32_MAX ? INT32_MAX :
                       value < INT32_MIN ? INT32_MIN : (int32_t) value;
    int32_t result;
    int ok = mystrtoi32(&p, base, &result);
    if (ok == (end != text) && p == end && result == expected)
        return 0;
    fprintf(stderr, "FAIL: base %d '%s': %d at %td, expected %d at %td\n",
            base, text, (int) result, p - text, (int) expected, end - text);
    return 1;
}

int main(void)
{
    char *cases[] = {
        "", "  -", "\t+0", " \v\r\n\f-123.4", " \2409", "0x", "0xg", "-0XfF&",
        "2147483646", "2147483647", "2147483648", "2147483649", "2147483650",
        "-2147483647", "-2147483648", "-2147483649", "+00000000000000123\\bord2",
        "7fffffff&", "80000000&", "ffffffff&", "-0x80000000&", "-80000001&",
        "-9223372036854775808,", "9223372036854775808", "-8000000000000000",
        "9999999999999999999999999999999999999\\p1", "-ffffffffffffffffffffff&",
    };
    for (size_t i = 0; i < sizeof(cases) / sizeof(*cases); i++)
        if (check(cases[i], 10) || check(cases[i], 16))
            return 1;
    puts("PASS: libass override integers match clamped strtoll and its end pointer");
    return 0;
}
