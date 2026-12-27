#include "order.h"
#include <limits.h>
#include <stdio.h>

int add_order(struct totals *total, const char *line) {
    unsigned units, price;
    char end;
    if (sscanf(line, "%5u,%6u%c", &units, &price, &end) != 3 || end != '\n') return 0;
    if (!units || !price || units > UINT_MAX - total->units ||
        price > (UINT_MAX - total->cents) / units) return 0;
    total->units += units;
    total->cents += units * price;
    return 1;
}
