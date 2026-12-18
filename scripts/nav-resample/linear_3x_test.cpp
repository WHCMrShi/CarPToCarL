#include "linear_3x.h"

#include <algorithm>
#include <cassert>

int main() {
    Linear3x converter;
    int16_t output[12] = {};
    const int16_t input[] = {-1, -3, 2, -2};
    const int16_t expected[] = {-1, -1, -2, -3, -1, 0, 2, 0, 0, -2};
    // Every split, including an empty block, must produce the same 3N - 2 samples.
    for (int split = 0; split <= 4; ++split) {
        converter.reset();
        std::fill_n(output, 12, 1234);
        const int first = converter.process(input, split, output);
        assert(first == (split == 0 ? 0 : 3 * split - 2));
        assert(converter.process(nullptr, 0, nullptr) == 0);
        const int second = converter.process(input + split, 4 - split, output + first);
        assert(first + second == 10);
        assert(std::equal(expected, expected + 10, output));
        assert(output[10] == 1234 && output[11] == 1234);
    }

    // Reset must discard the previous endpoint, and the weighted sum must fit both rails.
    converter.reset();
    const int16_t rails[] = {INT16_MIN, INT16_MIN, INT16_MAX, INT16_MAX};
    const int16_t rising[] = {INT16_MIN, INT16_MIN, INT16_MIN, INT16_MIN, -10923,
                              10922, INT16_MAX, INT16_MAX, INT16_MAX, INT16_MAX};
    int written = 0;
    for (const int16_t sample : rails) {
        written += converter.process(&sample, 1, output + written);
    }
    assert(written == 10);
    assert(std::equal(rising, rising + 10, output));
}
