#include "order.h"
#include <stdio.h>

int main(void) {
    struct totals total = {0};
    char line[64];
    while (fgets(line, sizeof line, stdin)) {
        if (!add_order(&total, line)) return 2;
    }
    if (ferror(stdin) || total.units == 0) return 1;
    print_report(&total);
    return 0;
}
