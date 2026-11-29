#pragma once
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <limits>
#include <stdexcept>
#include <type_traits>
#include <vector>

namespace mnx {
// The binary format packs names without padding. Subsequent scalars may be unaligned.
// memcpy preserves the format without asserting alignment that the source does not have.
template<class T> T readBinaryValue(const void*& current) {
    static_assert(std::is_trivially_copyable<T>::value, "Binary values must be trivially copyable");
    T value;
    std::memcpy(&value, current, sizeof(T));
    current = static_cast<const char*>(current) + sizeof(T);
    return value;
}

template<class T> std::vector<T> readBinaryArray(const void*& current, std::uint64_t count) {
    static_assert(std::is_trivially_copyable<T>::value, "Binary values must be trivially copyable");
    if (count > std::numeric_limits<std::size_t>::max() / sizeof(T))
        throw std::length_error("Binary array size overflow");
    std::vector<T> values(static_cast<std::size_t>(count));
    if (!values.empty()) {
        const auto bytes = values.size() * sizeof(T);
        std::memcpy(values.data(), current, bytes);
        current = static_cast<const char*>(current) + bytes;
    }
    return values;
}
}