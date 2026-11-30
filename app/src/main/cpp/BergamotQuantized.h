#pragma once

#include <cstddef>
#include <cstring>

namespace mnx {
// The model stores each float scale directly after its integer weights.
// Neither the payload nor its trailer is guaranteed to be naturally aligned.
template <typename T>
inline T loadPacked(const void* bytes, std::size_t byteOffset) {
    T value;
    std::memcpy(&value, static_cast<const char*>(bytes) + byteOffset, sizeof(value));
    return value;
}

template <typename Integer>
inline float quantMultiplier(const void* weights, std::size_t elements) {
    return loadPacked<float>(weights, elements * sizeof(Integer));
}

template <typename Integer>
inline void storeQuantMultiplier(void* weights, std::size_t elements, float value) {
    std::memcpy(static_cast<char*>(weights) + elements * sizeof(Integer), &value, sizeof(value));
}
}  // namespace mnx