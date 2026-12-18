#pragma once

#include <stdint.h>

// Mono PCM16, 16 kHz -> 48 kHz. Supply room for 3 * count output samples.
struct Linear3x {
    int process(const int16_t* input, int count, int16_t* output) {
        int written = 0;
        for (int i = 0; i < count; ++i) {
            const int32_t next = input[i];
            if (hasPrevious) {
                // Divide the weighted sum once so negative fractions truncate toward zero.
                output[written++] = static_cast<int16_t>((2 * previous + next) / 3);
                output[written++] = static_cast<int16_t>((previous + 2 * next) / 3);
            }
            output[written++] = static_cast<int16_t>(next);
            previous = next;
            hasPrevious = true;
        }
        return written;
    }

    void reset() { hasPrevious = false; }

private:
    int32_t previous = 0;
    bool hasPrevious = false;
};
