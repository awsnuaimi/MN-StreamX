#include <jni.h>
#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <sys/mman.h>
#include <unistd.h>

extern "C" JNIEXPORT jint JNICALL
Java_mnstudio_apps_mnstreamx_data_caption_root_SharedWeightsPaging_evict(
        JNIEnv* env, jobject, jobject buffer, jlong offset, jlong length) {
    auto* address = static_cast<std::uint8_t*>(env->GetDirectBufferAddress(buffer));
    const auto capacity = env->GetDirectBufferCapacity(buffer);
    if (!address || capacity < 0 || offset < 0 || length < 0 || offset > capacity || length > capacity - offset)
        return EINVAL;
    const long page = sysconf(_SC_PAGESIZE);
    if (page <= 0) return EINVAL;
    const auto base = reinterpret_cast<std::uintptr_t>(address);
    if (base % static_cast<std::uintptr_t>(page) != 0) return EINVAL;
    // Round inward: adjacent tensor pages must never be discarded by accident.
    const auto start = ((offset + page - 1) / page) * page;
    const auto end = ((offset + length) / page) * page;
    if (end <= start) return 0;
    return madvise(address + start, static_cast<std::size_t>(end - start), MADV_DONTNEED) == 0 ? 0 : errno;
}