#pragma once
#include <algorithm>
#include <cstdint>

namespace fp {
struct RestartBackoff {
    unsigned failures = 0;
    uint64_t next = 0;
    bool ready(uint64_t now) const { return now >= next; }
    void attempt(uint64_t now) {
        next = now + std::min<uint64_t>(60000, 1000ULL << std::min(failures, 6U));
        failures = std::min(failures + 1, 7U);
    }
    void reset() { failures = 0; next = 0; }
};
}
