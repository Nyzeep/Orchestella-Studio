#include "order.h"

unsigned discounted(unsigned cents) {
    const unsigned percent = 5;
    return (unsigned)((cents * (100ULL - percent) + 50) / 100);
}
