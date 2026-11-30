#include "BergamotBinaryRead.h"
#include "BergamotQuantized.h"
#include <array>
#include <cassert>
#include <iostream>

namespace {
struct Header { std::uint64_t nameBytes, type, dimensions, dataBytes; };
static_assert(sizeof(Header) == 32, "The pinned model format requires 32-byte headers");

template<class T> void valueAtEveryOffset(T expected) {
    std::array<unsigned char, sizeof(T) + 32> bytes{};
    for (std::size_t offset = 0; offset < 32; ++offset) {
        std::memcpy(bytes.data() + offset, &expected, sizeof(expected));
        const void* position = bytes.data() + offset;
        const auto actual = mnx::readBinaryValue<T>(position);
        assert(std::memcmp(&actual, &expected, sizeof(T)) == 0);
        assert(position == bytes.data() + offset + sizeof(T));
    }
}

void arraysAtEveryOffset() {
    const std::array<Header, 2> expected{{{3, 4, 2, 256}, {21, 7, 1, 512}}};
    std::array<unsigned char, sizeof(expected) + 32> bytes{};
    for (std::size_t offset = 0; offset < 32; ++offset) {
        std::memcpy(bytes.data() + offset, expected.data(), sizeof(expected));
        const void* position = bytes.data() + offset;
        const auto actual = mnx::readBinaryArray<Header>(position, expected.size());
        assert(actual.size() == expected.size());
        assert(std::memcmp(actual.data(), expected.data(), sizeof(expected)) == 0);
        assert(reinterpret_cast<std::uintptr_t>(actual.data()) % alignof(Header) == 0);
        assert(position == bytes.data() + offset + sizeof(expected));
    }
}

void packedNamesDoNotRequireFormatChanges() {
    // A 3-byte name followed by two int32 dimensions places the uint64 padding at byte 59.
    std::array<unsigned char, 256> bytes{};
    const std::uint64_t padding = 189;
    std::memcpy(bytes.data() + 59, &padding, sizeof(padding));
    const void* position = bytes.data() + 59;
    assert(mnx::readBinaryValue<std::uint64_t>(position) == padding);
    assert(static_cast<const unsigned char*>(position) + padding == bytes.data() + 256);
}

void emptyArrayDoesNotTouchTheCursor() {
    const void* position = nullptr;
    const auto empty = mnx::readBinaryArray<Header>(position, 0);
    assert(empty.empty());
    assert(position == nullptr);
}

template <typename Integer>
void quantizedTensorAtEveryOffset() {
    const std::array<Integer, 5> weights{{-20, 7, 0, 54, -1}};
    const float scale = 3.25f;
    for (std::size_t shift = 0; shift < 16; ++shift) {
        for (std::size_t count = 1; count <= weights.size(); ++count) {
            alignas(16) std::array<char, 48> storage{};
            char* tensor = storage.data() + shift;
            const auto weightBytes = count * sizeof(Integer);
            std::memcpy(tensor, weights.data(), weightBytes);
            std::memcpy(tensor + weightBytes, &scale, sizeof(scale));
            assert(mnx::quantMultiplier<Integer>(tensor, count) == scale);
            for (std::size_t i = 0; i < count; ++i)
                assert(mnx::loadPacked<Integer>(tensor, i * sizeof(Integer)) == weights[i]);

            auto expected = storage;
            const float replacement = 17.5f;
            std::memcpy(expected.data() + shift + weightBytes, &replacement, sizeof(replacement));
            mnx::storeQuantMultiplier<Integer>(tensor, count, replacement);
            assert(storage == expected);
        }
    }
}

void overflowingArrayIsRejectedBeforeAllocation() {
    const void* position = nullptr;
    bool rejected = false;
    try { mnx::readBinaryArray<Header>(position, std::numeric_limits<std::uint64_t>::max()); }
    catch (const std::length_error&) { rejected = true; }
    assert(rejected);
    assert(position == nullptr);
}
}

int main() {
    valueAtEveryOffset<std::uint32_t>(0xfedc1234U);
    valueAtEveryOffset<std::uint64_t>(0xfedcba9876543210ULL);
    valueAtEveryOffset<float>(-1.25f);
    arraysAtEveryOffset();
    packedNamesDoNotRequireFormatChanges();
    quantizedTensorAtEveryOffset<std::int8_t>();
    quantizedTensorAtEveryOffset<std::int16_t>();
    emptyArrayDoesNotTouchTheCursor();
    overflowingArrayIsRejectedBeforeAllocation();
    std::cout << "PASS: unaligned scalars, int8/int16 scales, header arrays, padding, empty input and overflow\n";
}