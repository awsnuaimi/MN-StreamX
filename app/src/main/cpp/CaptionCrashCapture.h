#pragma once
#include <cstdint>
#include <cerrno>
#include <atomic>
#include <sched.h>
#include <cstddef>
#include <cstring>
#include <csignal>
#include <fcntl.h>
#include <link.h>
#include <sys/types.h>
#include <ucontext.h>
#include <unistd.h>

namespace mnx::crash {
// Fixed, bounded record. No text, model paths, audio, or heap/stack contents.
struct Record {
    char magic[8];
    std::int32_t signal, code, pid, stage;
    std::uint64_t pcOffset, lrOffset;
    char pcModule[64], lrModule[64];
};
static_assert(sizeof(Record) == 168, "Crash record layout changed");
struct Module { std::uintptr_t begin, end, base; char name[64]; };
inline Module modules[128]{};
inline std::size_t moduleCount = 0;
static_assert(std::atomic<int>::is_always_lock_free && std::atomic<unsigned>::is_always_lock_free, "Signal capture requires lock-free atomics");
inline std::atomic<int> descriptor{-1}, currentStage{0};
inline std::atomic<unsigned> generation{0};
inline std::atomic_flag fileAccess = ATOMIC_FLAG_INIT;
inline void lockFile() {
    // Normal worker code may wait; a signal handler always uses try-lock only.
    while (fileAccess.test_and_set(std::memory_order_acquire)) sched_yield();
}
inline bool installed = false;
inline constexpr int signals[] = {SIGABRT, SIGBUS, SIGILL, SIGFPE, SIGSEGV};
inline struct sigaction previous[5]{};

inline int rememberModule(dl_phdr_info* info, std::size_t, void*) {
    const char* name = info->dlpi_name ? info->dlpi_name : "";
    const char* leaf = name;
    for (const char* p = name; *p; ++p) if (*p == '/') leaf = p + 1;
    for (std::size_t i = 0; i < info->dlpi_phnum; ++i) {
        const auto& header = info->dlpi_phdr[i];
        if (header.p_type != PT_LOAD || !(header.p_flags & PF_X)) continue;
        // Keep the translation library even on processes with many mapped modules.
        if (moduleCount == 128 && std::strcmp(leaf, "libmnx-whisper.so") != 0) continue;
        const auto slot = moduleCount < 128 ? moduleCount : 127;
        auto& entry = modules[slot];
        entry.base = info->dlpi_addr;
        entry.begin = entry.base + header.p_vaddr;
        entry.end = entry.begin + header.p_memsz;
        const char* source = *leaf ? leaf : "executable";
        std::size_t n = 0;
        for (; n < 63 && source[n]; ++n) entry.name[n] = source[n];
        entry.name[n] = 0;
        if (moduleCount < 128) ++moduleCount;
    }
    return 0;
}
inline void locate(std::uintptr_t address, std::uint64_t& offset, char (&name)[64]) {
#if defined(__arm__)
    address &= ~std::uintptr_t(1); // Strip the Thumb instruction-set bit.
#endif
    for (std::size_t i = 0; i < moduleCount; ++i) {
        const auto& entry = modules[i];
        if (address >= entry.begin && address < entry.end) {
            offset = address - entry.base;
            for (std::size_t j = 0; j < 64; ++j) name[j] = entry.name[j];
            return;
        }
    }
}
inline unsigned record(int number, siginfo_t* info, void* context) {
    if (fileAccess.test_and_set(std::memory_order_acquire)) return 0;
    const int fd = descriptor.load(std::memory_order_relaxed);
    if (fd < 0) { fileAccess.clear(std::memory_order_release); return 0; }
    const auto ticket = generation.load(std::memory_order_relaxed);
    Record result{};
    const char magic[8] = {'M','N','X','C','R','1',0,0};
    for (std::size_t i = 0; i < 8; ++i) result.magic[i] = magic[i];
    result.signal = number;
    result.code = info ? info->si_code : 0;
    result.pid = getpid();
    result.stage = currentStage.load(std::memory_order_relaxed);
    std::uintptr_t pc = 0, lr = 0;
    if (context) {
        const auto* state = static_cast<const ucontext_t*>(context);
#if defined(__aarch64__)
        pc = state->uc_mcontext.pc;
        lr = state->uc_mcontext.regs[30];
#elif defined(__arm__)
        pc = state->uc_mcontext.arm_pc;
        lr = state->uc_mcontext.arm_lr;
#elif defined(__x86_64__) && defined(REG_RIP)
        pc = state->uc_mcontext.gregs[REG_RIP];
#endif
    }
    locate(pc, result.pcOffset, result.pcModule);
    locate(lr, result.lrOffset, result.lrModule);
    // pwrite is async-signal-safe. Do not allocate, log, unwind, or call JNI here.
    // One bounded write; a short/interrupted write is rejected by the reader.
    const ssize_t written = pwrite(fd, &result, sizeof(result), 0);
    fileAccess.clear(std::memory_order_release);
    return written == static_cast<ssize_t>(sizeof(result)) ? ticket : 0;
}
inline bool clearRecoveredRecord(int fd) {
    if (ftruncate(fd, 0) == 0) return true;
    // If truncation is unavailable, invalidate the magic so a recovered fault
    // cannot be mistaken for a fatal one. This is still a bounded, safe write.
    const char invalidMagic = 0;
    return pwrite(fd, &invalidMagic, sizeof(invalidMagic), 0) == sizeof(invalidMagic);
}
inline void handle(int number, siginfo_t* info, void* context) {
    const int savedErrno = errno;
    std::size_t index = 0;
    while (index < 5 && signals[index] != number) ++index;
    if (index == 5) return;
    const auto old = previous[index];
    if (old.sa_handler == SIG_IGN) return;
    const auto ticket = record(number, info, context);
    errno = savedErrno;
    if (old.sa_handler != SIG_DFL) {
        if (old.sa_flags & SA_RESETHAND) {
            struct sigaction reset{};
            reset.sa_handler = SIG_DFL;
            sigemptyset(&reset.sa_mask);
            sigaction(number, &reset, nullptr);
        }
        errno = savedErrno;
        if (old.sa_flags & SA_SIGINFO) old.sa_sigaction(number, info, context);
        else old.sa_handler(number);
        const int handlerErrno = errno;
        // An existing handler may recover (for example a runtime fault handler).
        // A fatal debuggerd handler restores/re-sends the signal instead.
        struct sigaction action{};
        if (sigaction(number, nullptr, &action) == 0 &&
            (action.sa_flags & SA_SIGINFO) && action.sa_sigaction == handle && ticket != 0 &&
            !fileAccess.test_and_set(std::memory_order_acquire)) {
            const int fd = descriptor.load(std::memory_order_relaxed);
            // Best effort: diagnostic I/O must not interrupt the existing handler.
            if (generation.load(std::memory_order_relaxed) == ticket && fd >= 0)
                (void)clearRecoveredRecord(fd);
            fileAccess.clear(std::memory_order_release);
        }
        errno = handlerErrno;
        return;
    }
    // Keep Android's existing debuggerd/ART handler when present. Otherwise
    // restore the default action and re-raise on this same thread.
    sigaction(number, &old, nullptr);
    errno = savedErrno;
    raise(number);
    errno = savedErrno;
}
inline bool arm(const char* path, int stage) {
    if (!path || stage < 0 || stage > 9) return false;
    const int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) return false;
    if (!installed) {
        moduleCount = 0;
        dl_iterate_phdr(rememberModule, nullptr);
        std::size_t count = 0;
        for (; count < 5; ++count) {
            if (sigaction(signals[count], nullptr, &previous[count]) != 0) break;
            auto action = previous[count];
            action.sa_sigaction = handle;
            action.sa_flags = (action.sa_flags | SA_SIGINFO) & ~SA_RESETHAND;
            if (sigaction(signals[count], &action, nullptr) != 0) break;
        }
        if (count != 5) {
            for (std::size_t i = 0; i < count; ++i) sigaction(signals[i], &previous[i], nullptr);
            close(fd);
            return false;
        }
        installed = true;
    }
    lockFile();
    const int old = descriptor.exchange(fd, std::memory_order_relaxed);
    generation.fetch_add(1, std::memory_order_relaxed);
    currentStage.store(stage, std::memory_order_relaxed);
    if (old >= 0) close(old);
    fileAccess.clear(std::memory_order_release);
    return true;
}
inline void mark(int stage) {
    if (stage < 0 || stage > 9) return;
    currentStage.store(stage, std::memory_order_relaxed);
    // Other threads may still progress while debuggerd processes a fatal fault.
    // Never erase that record here. Only a handler that actually recovered clears it.
}
} // namespace mnx::crash