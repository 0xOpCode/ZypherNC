#pragma once

#include <cstddef>
#include <cstdint>
#include <sys/syscall.h>
#include <unistd.h>

#if defined(__aarch64__) && !defined(__NR_memfd_create)
#define __NR_memfd_create 279
#elif defined(__x86_64__) && !defined(__NR_memfd_create)
#define __NR_memfd_create 319
#elif defined(__arm__) && !defined(__NR_memfd_create)
#define __NR_memfd_create 385
#endif

namespace obf {

inline void secureZero(void *ptr, size_t len) {
    if (!ptr) return;
    volatile auto *p = static_cast<volatile uint8_t *>(ptr);
    while (len--) {
        *p++ = 0;
    }
}

constexpr uint32_t fnv1aHash(const char *s, size_t n) {
    uint32_t h = 2166136261u;
    for (size_t i = 0; i < n; ++i) {
        h ^= static_cast<uint8_t>(s[i]);
        h *= 16777619u;
    }
    return h;
}

constexpr uint32_t gnuHash(const char *s) {
    uint32_t h = 5381u;
    for (size_t i = 0; s[i] != '\0'; ++i) {
        h = (h << 5u) + h + static_cast<uint8_t>(s[i]);
    }
    return h;
}

consteval uint32_t gnuHashCt(const char *s) {
    return gnuHash(s);
}

constexpr uint32_t sysvHash(const char *s) {
    uint32_t h = 0u;
    for (size_t i = 0; s[i] != '\0'; ++i) {
        h = (h << 4u) + static_cast<uint8_t>(s[i]);
        uint32_t g = h & 0xF0000000u;
        if (g != 0u) {
            h ^= (g >> 24u);
        }
        h &= ~g;
    }
    return h;
}

consteval uint32_t sysvHashCt(const char *s) {
    return sysvHash(s);
}

template <size_t N, uint32_t Seed>
struct ObfString {
    uint8_t enc[N]{};

    consteval explicit ObfString(const char (&str)[N]) {
        for (size_t i = 0; i < N; ++i) {
            uint8_t k = static_cast<uint8_t>((Seed >> ((i & 3u) * 8u)) ^ (i * 0x5Du + 0xA3u));
            enc[i] = static_cast<uint8_t>(str[i]) ^ k;
        }
    }

    template <size_t M>
    struct Decrypted {
        char buf[M]{};

        Decrypted() = default;
        Decrypted(const Decrypted &) = delete;
        Decrypted &operator=(const Decrypted &) = delete;
        Decrypted(Decrypted &&) = default;

        ~Decrypted() { secureZero(buf, M); }

        const char *c_str() const { return buf; }
        operator const char *() const { return buf; }
    };

    __attribute__((noinline)) Decrypted<N> decrypt() const {
        Decrypted<N> out{};
        volatile const uint8_t *vp = enc;
        for (size_t i = 0; i < N; ++i) {
            uint8_t b = vp[i];
            uint8_t k = static_cast<uint8_t>((Seed >> ((i & 3u) * 8u)) ^ (i * 0x5Du + 0xA3u));
            out.buf[i] = static_cast<char>(b ^ k);
        }
        return out;
    }
};

#define Z_STR(lit)                                                                               \
    ([]() {                                                                                      \
        constexpr uint32_t kSeed = obf::fnv1aHash(lit, sizeof(lit)) ^ (__LINE__ * 0x9E3779B1u); \
        static constexpr obf::ObfString<sizeof(lit), kSeed> kEnc(lit);                           \
        return kEnc.decrypt();                                                                   \
    }())

#if defined(__aarch64__)
__attribute__((always_inline)) inline long rawSyscall(
    long num, long a0 = 0, long a1 = 0, long a2 = 0, long a3 = 0, long a4 = 0, long a5 = 0
) {
    register long x8 asm("x8") = num;
    register long x0 asm("x0") = a0;
    register long x1 asm("x1") = a1;
    register long x2 asm("x2") = a2;
    register long x3 asm("x3") = a3;
    register long x4 asm("x4") = a4;
    register long x5 asm("x5") = a5;
    asm volatile("svc #0"
                 : "+r"(x0)
                 : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                 : "memory");
    return x0;
}
#else
inline long rawSyscall(
    long num, long a0 = 0, long a1 = 0, long a2 = 0, long a3 = 0, long a4 = 0, long a5 = 0
) {
    return ::syscall(num, a0, a1, a2, a3, a4, a5);
}
#endif

inline int sysOpenAt(int dirfd, const char *path, int flags, int mode = 0) {
    long r = rawSyscall(__NR_openat, dirfd, reinterpret_cast<long>(path), flags, mode);
    return r < 0 ? -1 : static_cast<int>(r);
}

inline int sysClose(int fd) {
    if (fd < 0) return 0;
    return static_cast<int>(rawSyscall(__NR_close, fd));
}

inline ssize_t sysRead(int fd, void *buf, size_t count) {
    return static_cast<ssize_t>(
        rawSyscall(__NR_read, fd, reinterpret_cast<long>(buf), static_cast<long>(count))
    );
}

inline ssize_t sysWrite(int fd, const void *buf, size_t count) {
    return static_cast<ssize_t>(
        rawSyscall(__NR_write, fd, reinterpret_cast<long>(buf), static_cast<long>(count))
    );
}

inline off_t sysLseek(int fd, off_t offset, int whence) {
    return static_cast<off_t>(rawSyscall(__NR_lseek, fd, offset, whence));
}

inline int sysMemfdCreate(const char *name, unsigned int flags) {
    long r = rawSyscall(__NR_memfd_create, reinterpret_cast<long>(name), static_cast<long>(flags));
    return r < 0 ? -1 : static_cast<int>(r);
}

inline int sysUnlinkAt(int dirfd, const char *path, int flags = 0) {
    return static_cast<int>(
        rawSyscall(__NR_unlinkat, dirfd, reinterpret_cast<long>(path), flags)
    );
}

inline void *sysMmapReadOnly(int fd, size_t len) {
#if defined(__LP64__)
    long r = rawSyscall(
        __NR_mmap,
        0,
        static_cast<long>(len),
        1 /* PROT_READ */,
        2 /* MAP_PRIVATE */,
        fd,
        0
    );
    return r < 0 && r >= -4095 ? reinterpret_cast<void *>(-1L) : reinterpret_cast<void *>(r);
#else
    long r = rawSyscall(
        __NR_mmap2,
        0,
        static_cast<long>(len),
        1 /* PROT_READ */,
        2 /* MAP_PRIVATE */,
        fd,
        0
    );
    return r < 0 && r >= -4095 ? reinterpret_cast<void *>(-1L) : reinterpret_cast<void *>(r);
#endif
}

inline void sysMunmap(void *addr, size_t len) {
    rawSyscall(__NR_munmap, reinterpret_cast<long>(addr), static_cast<long>(len));
}

}  // namespace obf
