#ifndef DAILY_ORDER_H
#define DAILY_ORDER_H

struct totals {
    unsigned units;
    unsigned cents;
};

int add_order(struct totals *total, const char *line);
unsigned discounted(unsigned cents);
void print_report(const struct totals *total);

#endif
