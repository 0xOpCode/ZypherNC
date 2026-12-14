#include <android/log.h>
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <jni.h>
#include <link.h>
#include <mutex>
#include <pthread.h>
#include <queue>
#include <sstream>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <unordered_set>
#include <vector>

#if defined(__LP64__)
#define Z_ST_TYPE(x) ELF64_ST_TYPE(x)
#else
#define Z_ST_TYPE(x) ELF32_ST_TYPE(x)
#endif

using HookFunType = int (*)(void *func, void *replace, void **backup);
using UnhookFunType = int (*)(void *func);
using NativeOnModuleLoaded = void (*)(const char *name, void *handle);

struct NativeAPIEntries {
    uint32_t version;
    HookFunType hookFunc;
    UnhookFunType unhookFunc;
};

namespace {
constexpr const char *kLogTag = "ZypherNC-Native";
constexpr int kMaxSlots = 16;

struct HookSlot {
    void *orig = nullptr;
    std::string label;
};

struct PendingLog {
    int level;
    std::string msg;
};

HookFunType gHookFunc = nullptr;
JavaVM *gJvm = nullptr;
jobject gCallbackObj = nullptr;
jmethodID gOnNativeLog = nullptr;
std::mutex gJniMutex;

std::mutex gLogMutex;
std::condition_variable gLogCv;
std::queue<PendingLog> gLogQueue;
bool gWorkerStarted = false;

std::mutex gHookMutex;
std::string gNativeLibDir;
std::vector<std::string> gTargetLibNames;
std::unordered_set<uintptr_t> gHookedAddrs;
std::unordered_set<std::string> gScannedLibs;
HookSlot gSlots[kMaxSlots];
int gNextSlot = 0;
std::atomic<bool> gNativeHookEnabled{true};

void enqueueLog(int level, const std::string &msg) {
    __android_log_print(level, kLogTag, "%s", msg.c_str());
    {
        std::lock_guard<std::mutex> lock(gLogMutex);
        if (gLogQueue.size() < 200) {
            gLogQueue.push({level, msg});
        }
    }
    gLogCv.notify_one();
}

void *logWorkerMain(void *) {
    JNIEnv *env = nullptr;
    while (true) {
        std::vector<PendingLog> batch;
        {
            std::unique_lock<std::mutex> lock(gLogMutex);
            gLogCv.wait(lock, [] { return !gLogQueue.empty(); });
            while (!gLogQueue.empty() && batch.size() < 32) {
                batch.push_back(std::move(gLogQueue.front()));
                gLogQueue.pop();
            }
        }

        jobject cb = nullptr;
        jmethodID mid = nullptr;
        JavaVM *jvm = nullptr;
        {
            std::lock_guard<std::mutex> lock(gJniMutex);
            jvm = gJvm;
            cb = gCallbackObj;
            mid = gOnNativeLog;
        }
        if (!jvm || !cb || !mid) continue;

        if (!env) {
            if (jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_EDETACHED) {
                if (jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
                    env = nullptr;
                    continue;
                }
            }
        }
        if (!env) continue;

        for (const auto &item : batch) {
            jstring jmsg = env->NewStringUTF(item.msg.c_str());
            if (jmsg) {
                env->CallVoidMethod(cb, mid, static_cast<jint>(item.level), jmsg);
                env->DeleteLocalRef(jmsg);
            }
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
        }
    }
    return nullptr;
}

void ensureLogWorker() {
    std::lock_guard<std::mutex> lock(gLogMutex);
    if (gWorkerStarted) return;
    gWorkerStarted = true;
    pthread_t tid;
    pthread_create(&tid, nullptr, logWorkerMain, nullptr);
    pthread_detach(tid);
}

template <int Slot>
bool replaceIsValidSlot(uintptr_t a0, uintptr_t a1, uintptr_t a2, uintptr_t a3) {
    if (!gNativeHookEnabled.load(std::memory_order_relaxed) && gSlots[Slot].orig != nullptr) {
        auto origFn = reinterpret_cast<bool (*)(uintptr_t, uintptr_t, uintptr_t, uintptr_t)>(
            gSlots[Slot].orig);
        return origFn(a0, a1, a2, a3);
    }
    enqueueLog(ANDROID_LOG_INFO, "CALL isValid() -> true [" + gSlots[Slot].label + "]");
    return true;
}

using SlotFn = bool (*)(uintptr_t, uintptr_t, uintptr_t, uintptr_t);

constexpr SlotFn kSlotFns[kMaxSlots] = {
    replaceIsValidSlot<0>,  replaceIsValidSlot<1>,  replaceIsValidSlot<2>,  replaceIsValidSlot<3>,
    replaceIsValidSlot<4>,  replaceIsValidSlot<5>,  replaceIsValidSlot<6>,  replaceIsValidSlot<7>,
    replaceIsValidSlot<8>,  replaceIsValidSlot<9>,  replaceIsValidSlot<10>, replaceIsValidSlot<11>,
    replaceIsValidSlot<12>, replaceIsValidSlot<13>, replaceIsValidSlot<14>, replaceIsValidSlot<15>,
};

bool isSystemOrSelfLib(const char *path) {
    if (!path || !*path) return true;
    if (std::strstr(path, "libzypher_native.so") != nullptr) return true;
    if (std::strstr(path, "liblsplant") != nullptr) return true;
    if (std::strstr(path, "libdobby") != nullptr) return true;
    if (std::strstr(path, "dev.zyphernc.module") != nullptr) return true;
    if (std::strncmp(path, "/system/", 8) == 0) return true;
    if (std::strncmp(path, "/apex/", 6) == 0) return true;
    if (std::strncmp(path, "/vendor/", 8) == 0) return true;
    if (std::strncmp(path, "/product/", 9) == 0) return true;
    if (std::strncmp(path, "/odm/", 5) == 0) return true;
    return false;
}

bool matchesScopeLibs(const char *path) {
    if (isSystemOrSelfLib(path)) return false;
    if (!gNativeLibDir.empty() && std::strstr(path, gNativeLibDir.c_str()) != nullptr) {
        return true;
    }
    for (const auto &libName : gTargetLibNames) {
        if (!libName.empty() && std::strstr(path, libName.c_str()) != nullptr) {
            return true;
        }
    }
    return std::strstr(path, "/data/app/") != nullptr ||
           std::strstr(path, "/data/data/") != nullptr;
}

std::string baseFileName(const char *path) {
    if (!path) return "unknown.so";
    const char *slash = std::strrchr(path, '/');
    return slash ? std::string(slash + 1) : std::string(path);
}

bool isTargetSymbolName(const char *name) {
    if (!name || !*name) return false;
    return std::strcmp(name, "isValid") == 0 || std::strstr(name, "isValid") != nullptr;
}

void installHookAt(void *addr, const std::string &libBase, const char *symName) {
    if (!addr || !gHookFunc) return;
    auto raw = reinterpret_cast<uintptr_t>(addr);
    int slot = -1;
    {
        std::lock_guard<std::mutex> lock(gHookMutex);
        if (!gHookedAddrs.insert(raw).second) return;
        if (gNextSlot >= kMaxSlots) {
            enqueueLog(ANDROID_LOG_WARN, "Hook slot limit reached; skipping " + libBase + ":" + symName);
            return;
        }
        slot = gNextSlot++;
        gSlots[slot].label = libBase + ":" + symName;
    }

    int rc = gHookFunc(addr, reinterpret_cast<void *>(kSlotFns[slot]), &gSlots[slot].orig);
    if (rc == 0) {
        enqueueLog(ANDROID_LOG_INFO, "Hooked native " + libBase + "#" + symName + " -> true");
    } else {
        enqueueLog(ANDROID_LOG_ERROR, "Failed native hook " + libBase + "#" + symName + " rc=" + std::to_string(rc));
    }
}

size_t countGnuHashSyms(const uint32_t *gnu) {
    uint32_t nbuckets = gnu[0];
    uint32_t symoffset = gnu[1];
    uint32_t bloomSize = gnu[2];
    const uintptr_t *bloom = reinterpret_cast<const uintptr_t *>(gnu + 4);
    const uint32_t *buckets = reinterpret_cast<const uint32_t *>(bloom + bloomSize);
    const uint32_t *chains = buckets + nbuckets;

    uint32_t maxIdx = 0;
    for (uint32_t i = 0; i < nbuckets; ++i) {
        if (buckets[i] > maxIdx) maxIdx = buckets[i];
    }
    if (maxIdx < symoffset) return symoffset;
    uint32_t idx = maxIdx - symoffset;
    while ((chains[idx] & 1u) == 0u) {
        ++idx;
    }
    return symoffset + idx + 1;
}

void scanLoadedElfDynamic(const struct dl_phdr_info *info, const std::string &libBase) {
    const ElfW(Dyn) *dyn = nullptr;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = reinterpret_cast<const ElfW(Dyn) *>(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return;

    uintptr_t strtabPtr = 0;
    uintptr_t symtabPtr = 0;
    uintptr_t hashPtr = 0;
    uintptr_t gnuHashPtr = 0;
    size_t strsz = 0;
    size_t syment = sizeof(ElfW(Sym));

    auto normalize = [base = info->dlpi_addr](uintptr_t p) -> uintptr_t {
        if (p == 0) return 0;
        return p < base ? base + p : p;
    };

    for (const ElfW(Dyn) *d = dyn; d->d_tag != DT_NULL; ++d) {
        switch (d->d_tag) {
            case DT_STRTAB:
                strtabPtr = normalize(d->d_un.d_ptr);
                break;
            case DT_STRSZ:
                strsz = d->d_un.d_val;
                break;
            case DT_SYMTAB:
                symtabPtr = normalize(d->d_un.d_ptr);
                break;
            case DT_SYMENT:
                syment = d->d_un.d_val;
                break;
            case DT_HASH:
                hashPtr = normalize(d->d_un.d_ptr);
                break;
            case DT_GNU_HASH:
                gnuHashPtr = normalize(d->d_un.d_ptr);
                break;
            default:
                break;
        }
    }
    if (!strtabPtr || !symtabPtr || syment == 0) return;

    size_t symCount = 0;
    if (hashPtr) {
        symCount = reinterpret_cast<const uint32_t *>(hashPtr)[1];
    } else if (gnuHashPtr) {
        symCount = countGnuHashSyms(reinterpret_cast<const uint32_t *>(gnuHashPtr));
    } else if (strtabPtr > symtabPtr) {
        symCount = (strtabPtr - symtabPtr) / syment;
    }

    const char *strtab = reinterpret_cast<const char *>(strtabPtr);
    for (size_t i = 0; i < symCount; ++i) {
        const auto *sym = reinterpret_cast<const ElfW(Sym) *>(symtabPtr + i * syment);
        if (sym->st_shndx == SHN_UNDEF || sym->st_value == 0) continue;
        if (Z_ST_TYPE(sym->st_info) != STT_FUNC) continue;
        if (strsz > 0 && sym->st_name >= strsz) continue;
        const char *name = strtab + sym->st_name;
        if (isTargetSymbolName(name)) {
            void *addr = reinterpret_cast<void *>(info->dlpi_addr + sym->st_value);
            installHookAt(addr, libBase, name);
        }
    }
}

void scanElfOnDiskSymtab(const char *path, ElfW(Addr) loadBias, const std::string &libBase) {
    if (!path || std::strstr(path, "!") != nullptr) return;
    int fd = open(path, O_RDONLY);
    if (fd < 0) return;

    struct stat st{};
    if (fstat(fd, &st) != 0 || st.st_size < static_cast<off_t>(sizeof(ElfW(Ehdr)))) {
        close(fd);
        return;
    }

    void *map = mmap(nullptr, static_cast<size_t>(st.st_size), PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (map == MAP_FAILED) return;

    const auto *base = static_cast<const uint8_t *>(map);
    const auto *ehdr = reinterpret_cast<const ElfW(Ehdr) *>(base);
    if (std::memcmp(ehdr->e_ident, ELFMAG, SELFMAG) == 0 &&
        ehdr->e_shoff > 0 &&
        ehdr->e_shoff + static_cast<size_t>(ehdr->e_shnum) * sizeof(ElfW(Shdr)) <= static_cast<size_t>(st.st_size)) {
        const auto *shdrs = reinterpret_cast<const ElfW(Shdr) *>(base + ehdr->e_shoff);
        for (ElfW(Half) i = 0; i < ehdr->e_shnum; ++i) {
            if (shdrs[i].sh_type != SHT_SYMTAB) continue;
            if (shdrs[i].sh_link >= ehdr->e_shnum || shdrs[i].sh_entsize == 0) continue;
            const auto &strSh = shdrs[shdrs[i].sh_link];
            if (shdrs[i].sh_offset + shdrs[i].sh_size > static_cast<size_t>(st.st_size)) continue;
            if (strSh.sh_offset + strSh.sh_size > static_cast<size_t>(st.st_size)) continue;

            const char *strtab = reinterpret_cast<const char *>(base + strSh.sh_offset);
            size_t count = shdrs[i].sh_size / shdrs[i].sh_entsize;
            for (size_t j = 0; j < count; ++j) {
                const auto *sym = reinterpret_cast<const ElfW(Sym) *>(
                    base + shdrs[i].sh_offset + j * shdrs[i].sh_entsize);
                if (sym->st_shndx == SHN_UNDEF || sym->st_value == 0) continue;
                if (Z_ST_TYPE(sym->st_info) != STT_FUNC) continue;
                if (sym->st_name >= strSh.sh_size) continue;
                const char *name = strtab + sym->st_name;
                if (isTargetSymbolName(name)) {
                    void *addr = reinterpret_cast<void *>(loadBias + sym->st_value);
                    installHookAt(addr, libBase, name);
                }
            }
        }
    }
    munmap(map, static_cast<size_t>(st.st_size));
}

int phdrScanCallback(struct dl_phdr_info *info, size_t, void *data) {
    const char *filterPath = static_cast<const char *>(data);
    if (!info->dlpi_name || !*info->dlpi_name) return 0;
    if (filterPath) {
        if (std::strstr(info->dlpi_name, filterPath) == nullptr &&
            std::strstr(filterPath, info->dlpi_name) == nullptr) {
            return 0;
        }
    } else if (!matchesScopeLibs(info->dlpi_name)) {
        return 0;
    }

    {
        std::lock_guard<std::mutex> lock(gHookMutex);
        if (!gScannedLibs.insert(info->dlpi_name).second) return 0;
    }

    std::string libBase = baseFileName(info->dlpi_name);
    enqueueLog(ANDROID_LOG_INFO, "Scanning ELF: " + libBase);
    scanLoadedElfDynamic(info, libBase);
    scanElfOnDiskSymtab(info->dlpi_name, info->dlpi_addr, libBase);
    return 0;
}

void onLibraryLoaded(const char *name, void *handle) {
    if (!name || !matchesScopeLibs(name)) return;
    std::string libBase = baseFileName(name);
    if (handle) {
        void *direct = dlsym(handle, "isValid");
        if (direct) {
            installHookAt(direct, libBase, "isValid");
        }
    }
    dl_iterate_phdr(phdrScanCallback, const_cast<char *>(name));
}

void parseCsv(const std::string &csv, std::vector<std::string> &out) {
    out.clear();
    std::stringstream ss(csv);
    std::string item;
    while (std::getline(ss, item, ',')) {
        if (!item.empty()) out.push_back(item);
    }
}
}  // namespace

extern "C" [[gnu::visibility("default")]] [[gnu::used]]
NativeOnModuleLoaded native_init(const NativeAPIEntries *entries) {
    if (entries) {
        gHookFunc = entries->hookFunc;
    }
    enqueueLog(ANDROID_LOG_INFO, "native_init attached (hookFunc ready)");
    return onLibraryLoaded;
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    {
        std::lock_guard<std::mutex> lock(gJniMutex);
        gJvm = vm;
    }
    ensureLogWorker();
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_zyphernc_module_ModuleEntry_nativeIsReady(JNIEnv *, jobject) {
    return gHookFunc != nullptr ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_zyphernc_module_ModuleEntry_nativeSetEnabled(JNIEnv *, jobject, jboolean enabled) {
    gNativeHookEnabled.store(enabled == JNI_TRUE, std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_zyphernc_module_ModuleEntry_nativeConfigure(
    JNIEnv *env,
    jobject thiz,
    jstring jNativeDir,
    jstring jLibNamesCsv
) {
    {
        std::lock_guard<std::mutex> lock(gJniMutex);
        if (gCallbackObj) {
            env->DeleteGlobalRef(gCallbackObj);
            gCallbackObj = nullptr;
        }
        jclass cls = env->GetObjectClass(thiz);
        gOnNativeLog = env->GetMethodID(cls, "onNativeLog", "(ILjava/lang/String;)V");
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (gOnNativeLog) {
            gCallbackObj = env->NewGlobalRef(thiz);
        }
    }

    const char *dirChars = jNativeDir ? env->GetStringUTFChars(jNativeDir, nullptr) : nullptr;
    const char *csvChars = jLibNamesCsv ? env->GetStringUTFChars(jLibNamesCsv, nullptr) : nullptr;
    {
        std::lock_guard<std::mutex> lock(gHookMutex);
        gNativeLibDir = dirChars ? dirChars : "";
        parseCsv(csvChars ? csvChars : "", gTargetLibNames);
    }
    if (dirChars) env->ReleaseStringUTFChars(jNativeDir, dirChars);
    if (csvChars) env->ReleaseStringUTFChars(jLibNamesCsv, csvChars);

    ensureLogWorker();
    dl_iterate_phdr(phdrScanCallback, nullptr);
}
