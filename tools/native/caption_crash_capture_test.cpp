#include "CaptionCrashCapture.h"
#include <cassert>
#include <fstream>
#include <iostream>
#include <sys/wait.h>
#include <sys/resource.h>
#include <sys/mman.h>
#include <string>

void chained(int, siginfo_t*, void*) { _exit(77); }
void ignored(int) { assert(errno == EDOM); }
mnx::crash::Record read(const std::string& path) {
    mnx::crash::Record result{};
    std::ifstream input(path, std::ios::binary);
    input.read(reinterpret_cast<char*>(&result), sizeof(result));
    assert(input.gcount() == sizeof(result));
    assert(std::string(result.magic, 6) == "MNXCR1");
    return result;
}
int main(int argc, char** argv) {
    assert(argc == 2);
    const std::string root = argv[1];
    rlimit core{0, 0}; setrlimit(RLIMIT_CORE, &core);
    for (int signal : mnx::crash::signals) {
        const std::string path = root + "/default-" + std::to_string(signal);
        auto pid = fork(); assert(pid >= 0);
        if (pid == 0) {
            assert(mnx::crash::arm(path.c_str(), 8));
            raise(signal); _exit(99);
        }
        int status = 0; assert(waitpid(pid, &status, 0) == pid);
        assert(WIFSIGNALED(status) && WTERMSIG(status) == signal);
        const auto result = read(path);
        assert(result.signal == signal && result.pid == pid && result.stage == 8);
        assert(result.pcModule[0] != 0); // Real instruction context, not a fabricated PC.
    }
    {
        const std::string path = root + "/mapped-bus";
        auto pid = fork(); assert(pid >= 0);
        if (pid == 0) {
            assert(mnx::crash::arm(path.c_str(), 8));
            const std::string model = root + "/empty-model";
            int fd = open(model.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0600); assert(fd >= 0);
            void* memory = mmap(nullptr, 4096, PROT_READ, MAP_SHARED, fd, 0);
            assert(memory != MAP_FAILED); close(fd);
            (void)*static_cast<volatile char*>(memory); // Real kernel SIGBUS, not raise().
            _exit(99);
        }
        int status = 0; assert(waitpid(pid, &status, 0) == pid);
        assert(WIFSIGNALED(status) && WTERMSIG(status) == SIGBUS);
        const auto result = read(path);
        assert(result.signal == SIGBUS && result.code == BUS_ADRERR);
        assert(std::string(result.pcModule) == "executable");
    }
    {
        const std::string path = root + "/chained";
        auto pid = fork(); assert(pid >= 0);
        if (pid == 0) {
            struct sigaction old{};
            old.sa_sigaction = chained;
            old.sa_flags = SA_SIGINFO | SA_ONSTACK;
            sigemptyset(&old.sa_mask); sigaddset(&old.sa_mask, SIGUSR1);
            assert(sigaction(SIGBUS, &old, nullptr) == 0);
            assert(mnx::crash::arm(path.c_str(), 7));
            struct sigaction action{}; assert(sigaction(SIGBUS, nullptr, &action) == 0);
            assert(action.sa_flags & SA_ONSTACK);
            assert(sigismember(&action.sa_mask, SIGUSR1));
            raise(SIGBUS); _exit(99);
        }
        int status = 0; assert(waitpid(pid, &status, 0) == pid);
        assert(WIFEXITED(status) && WEXITSTATUS(status) == 77);
        assert(read(path).stage == 7);
    }
    {
        const std::string path = root + "/reuse";
        assert(mnx::crash::arm(path.c_str(), 8));
        mnx::crash::record(SIGBUS, nullptr, nullptr);
        assert(read(path).signal == SIGBUS);
        mnx::crash::mark(9);
        // Another thread's progress must not erase an already captured fatal signal.
        assert(read(path).stage == 8);
        const std::string next = root + "/next";
        assert(mnx::crash::arm(next.c_str(), 7));
        mnx::crash::record(SIGILL, nullptr, nullptr);
        assert(read(next).signal == SIGILL);
        assert(!mnx::crash::arm("/missing-parent-mnx/record", 7));
        mnx::crash::mark(8); // An open failure leaves the existing descriptor usable.
        mnx::crash::record(SIGSEGV, nullptr, nullptr);
        assert(read(next).stage == 8);
    }
    {
        const std::string path = root + "/recovered";
        auto pid = fork(); assert(pid >= 0);
        if (pid == 0) {
            struct sigaction old{}; old.sa_handler = ignored;
            sigemptyset(&old.sa_mask); assert(sigaction(SIGBUS, &old, nullptr) == 0);
            // Install afresh in this child (parent's earlier handlers were inherited).
            mnx::crash::installed = false;
            for (std::size_t i = 0; i < 5; ++i) if (mnx::crash::signals[i] != SIGBUS) {
                struct sigaction reset{}; reset.sa_handler = SIG_DFL;
                sigemptyset(&reset.sa_mask); sigaction(mnx::crash::signals[i], &reset, nullptr);
            }
            assert(mnx::crash::arm(path.c_str(), 8));
            errno = EDOM;
            raise(SIGBUS);
            assert(errno == EDOM);
            std::ifstream input(path, std::ios::ate | std::ios::binary);
            assert(input.tellg() == 0);
            // Interrupting a descriptor swap must never deadlock the handler.
            alarm(3);
            assert(!mnx::crash::fileAccess.test_and_set());
            raise(SIGBUS);
            mnx::crash::fileAccess.clear();
            int readonly = open(path.c_str(), O_RDONLY); assert(readonly >= 0);
            int writable = mnx::crash::descriptor.exchange(readonly);
            errno = EDOM;
            raise(SIGBUS); // A failed pwrite must not clobber the interrupted errno.
            assert(errno == EDOM);
            close(readonly); close(writable);
            alarm(0); _exit(0);
        }
        int status = 0; assert(waitpid(pid, &status, 0) == pid);
        assert(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    }
    {
        mnx::crash::moduleCount = 128;
        ElfW(Phdr) segment{};
        segment.p_type = PT_LOAD; segment.p_flags = PF_X;
        segment.p_vaddr = 0x100; segment.p_memsz = 0x100;
        dl_phdr_info module{};
        module.dlpi_name = "libmnx-whisper.so"; module.dlpi_addr = 0x12340000;
        module.dlpi_phnum = 1; module.dlpi_phdr = &segment;
        mnx::crash::rememberModule(&module, sizeof(module), nullptr);
        assert(mnx::crash::moduleCount == 128);
        char name[64]{}; std::uint64_t offset = 0;
        mnx::crash::locate(0x12340104, offset, name);
        assert(offset == 0x104 && std::string(name) == "libmnx-whisper.so");
    }
    {
        // A sealed file still permits writes but rejects shrinking. Verify that
        // a recovered signal is invalidated when ftruncate cannot clear it.
        int fd = memfd_create("mnx-capture-test", MFD_ALLOW_SEALING | MFD_CLOEXEC);
        assert(fd >= 0);
        mnx::crash::Record result{};
        result.magic[0] = 'M';
        assert(pwrite(fd, &result, sizeof(result), 0) == sizeof(result));
        assert(fcntl(fd, F_ADD_SEALS, F_SEAL_SHRINK) == 0);
        assert(mnx::crash::clearRecoveredRecord(fd));
        char first = 'M';
        assert(pread(fd, &first, 1, 0) == 1 && first == 0);
        assert(lseek(fd, 0, SEEK_END) == sizeof(result));
        close(fd);
        assert(!mnx::crash::clearRecoveredRecord(-1));
    }
    std::cout << "PASS: fatal signal delivery, previous handler, stage, reset, reopen, instruction PC\n";
}