#include "order.h"
#include <stdio.h>

void print_report(const struct totals *total) {
    printf("%u,%u,%u\n", total->units, total->cents, discounted(total->cents));
}
