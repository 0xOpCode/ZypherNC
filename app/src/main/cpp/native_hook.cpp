#include "obf.hpp"

#include <atomic>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <jni.h>
#include <link.h>
#include <mutex>
#include <pthread.h>
#include <queue>
#include <string>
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
using DlopenFn = void *(*)(const char *filename, int flag);
using DlerrorFn = const char *(*)();
using LogPrintFn = int (*)(int prio, const char *tag, const char *fmt, ...);

struct NativeAPIEntries {
    uint32_t version;
    HookFunType hookFunc;
    UnhookFunType unhookFunc;
};

namespace {
constexpr int kLogInfo = 4;
constexpr int kLogWarn = 5;
constexpr int kLogError = 6;
constexpr int kMaxSlots = 16;

constexpr uintptr_t kOffDataX = 0x28ed10;
constexpr uintptr_t kOffDataS = 0x28ed08;
constexpr uintptr_t kOffSharedMmapPtr = 0x2a1748;
constexpr size_t kSharedPlayerStart = 0x78;
constexpr size_t kSharedPlayerStride = 0xac;
constexpr int kSharedMaxPlayers = 100;
constexpr uintptr_t kCallSiteMin = 0xbc4a0;
constexpr uintptr_t kCallSiteMax = 0xbc4d0;
constexpr float kGravity = 0.0f;
constexpr float kDragCoeff = 0.0025f;
constexpr useconds_t kLoaderSleepUs = 0x3e80;
constexpr useconds_t kClampedSleepUs = 8000;
constexpr uintptr_t kLoaderCodeSpan = 0x300000;

inline const float *readGotFloatPtr(uintptr_t base, uintptr_t gotOff) {
    const auto *slot = reinterpret_cast<const uintptr_t *>(base + gotOff);
    uintptr_t ptr = *slot;
    return ptr ? reinterpret_cast<const float *>(ptr) : nullptr;
}

struct Vec3 {
    float x;
    float y;
    float z;
};

using ReadVec3Fn = Vec3 (*)(uintptr_t);
using ToRotatorFn = Vec3 (*)(Vec3);
using DrawEspFromSharedBufferFn = void *(*)(void *, float, float);
using PopulateSharedEspFn = void (*)(uintptr_t);
using UsleepFn = int (*)(useconds_t);

struct HookSlot {
    void *orig = nullptr;
    std::string label;
};

struct PendingLog {
    int level;
    std::string msg;
};

struct HashLookupCtx {
    const char *libSuffix;
    uint32_t gnuTarget;
    uint32_t sysvTarget;
    void *result = nullptr;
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
LogPrintFn gLogPrint = nullptr;

std::mutex gHookMutex;
std::string gNativeLibDir;
std::vector<std::string> gTargetLibNames;
std::unordered_set<uintptr_t> gHookedAddrs;
std::unordered_set<std::string> gScannedLibs;
std::unordered_set<std::string> gLoadedCustomKeys;
HookSlot gSlots[kMaxSlots];
int gNextSlot = 0;
std::atomic<bool> gNativeHookEnabled{true};
std::atomic<uintptr_t> gLibBase{0};

ReadVec3Fn gOrigReadVec3 = nullptr;
ToRotatorFn gOrigToRotator = nullptr;
DrawEspFromSharedBufferFn gOrigDrawEsp = nullptr;
PopulateSharedEspFn gOrigPopulateEsp = nullptr;
UsleepFn gOrigUsleep = nullptr;

std::mutex gDumpMutex;
std::string gDumpDir;
std::atomic<bool> gStaticDumpStarted{false};
std::unordered_set<int32_t> gSeenWeaponIds;

thread_local bool tl_flag = false;
thread_local float tl_bufA[3] = {0.0f, 0.0f, 0.0f};
thread_local float tl_bufB[3] = {0.0f, 0.0f, 0.0f};
thread_local bool tl_inDrawEsp = false;
thread_local int tl_drawSlotIdx = 0;

DlopenFn gDlopen = nullptr;
DlerrorFn gDlerror = nullptr;

bool endsWith(const char *str, const char *suffix) {
    if (!str || !suffix) return false;
    size_t slen = std::strlen(str);
    size_t suflen = std::strlen(suffix);
    return slen >= suflen && std::strcmp(str + (slen - suflen), suffix) == 0;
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

struct ElfDynTables {
    const char *strtab = nullptr;
    uintptr_t symtabPtr = 0;
    size_t strsz = 0;
    size_t syment = sizeof(ElfW(Sym));
    size_t symCount = 0;
    bool valid = false;
};

ElfDynTables parseElfDynamicTables(const struct dl_phdr_info *info) {
    ElfDynTables out{};
    const ElfW(Dyn) *dyn = nullptr;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = reinterpret_cast<const ElfW(Dyn) *>(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return out;

    uintptr_t strtabPtr = 0;
    uintptr_t hashPtr = 0;
    uintptr_t gnuHashPtr = 0;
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
                out.strsz = d->d_un.d_val;
                break;
            case DT_SYMTAB:
                out.symtabPtr = normalize(d->d_un.d_ptr);
                break;
            case DT_SYMENT:
                out.syment = d->d_un.d_val;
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
    if (!strtabPtr || !out.symtabPtr || out.syment == 0) return out;

    if (hashPtr) {
        out.symCount = reinterpret_cast<const uint32_t *>(hashPtr)[1];
    } else if (gnuHashPtr) {
        out.symCount = countGnuHashSyms(reinterpret_cast<const uint32_t *>(gnuHashPtr));
    } else if (strtabPtr > out.symtabPtr) {
        out.symCount = (strtabPtr - out.symtabPtr) / out.syment;
    }

    out.strtab = reinterpret_cast<const char *>(strtabPtr);
    out.valid = true;
    return out;
}

int hashSearchCallback(struct dl_phdr_info *info, size_t, void *data) {
    auto *ctx = static_cast<HashLookupCtx *>(data);
    if (!info->dlpi_name || !endsWith(info->dlpi_name, ctx->libSuffix)) {
        return 0;
    }
    ElfDynTables tbl = parseElfDynamicTables(info);
    if (!tbl.valid) return 0;

    for (size_t i = 0; i < tbl.symCount; ++i) {
        const auto *sym = reinterpret_cast<const ElfW(Sym) *>(tbl.symtabPtr + i * tbl.syment);
        if (sym->st_shndx == SHN_UNDEF || sym->st_value == 0) continue;
        if (Z_ST_TYPE(sym->st_info) != STT_FUNC) continue;
        if (tbl.strsz > 0 && sym->st_name >= tbl.strsz) continue;
        const char *name = tbl.strtab + sym->st_name;
        if (obf::gnuHash(name) == ctx->gnuTarget && obf::sysvHash(name) == ctx->sysvTarget) {
            ctx->result = reinterpret_cast<void *>(info->dlpi_addr + sym->st_value);
            return 1;
        }
    }
    return 0;
}

void *resolveSymbolByHash(const char *libSuffix, uint32_t gnuTarget, uint32_t sysvTarget) {
    HashLookupCtx ctx{libSuffix, gnuTarget, sysvTarget, nullptr};
    dl_iterate_phdr(hashSearchCallback, &ctx);
    return ctx.result;
}

void ensureHiddenApis() {
    if (!gDlopen) {
        auto libdl = Z_STR("libdl.so");
        gDlopen = reinterpret_cast<DlopenFn>(
            resolveSymbolByHash(libdl.c_str(), obf::gnuHashCt("dlopen"), obf::sysvHashCt("dlopen"))
        );
    }
    if (!gDlerror) {
        auto libdl = Z_STR("libdl.so");
        gDlerror = reinterpret_cast<DlerrorFn>(
            resolveSymbolByHash(libdl.c_str(), obf::gnuHashCt("dlerror"), obf::sysvHashCt("dlerror"))
        );
    }
    if (!gLogPrint) {
        auto liblog = Z_STR("liblog.so");
        gLogPrint = reinterpret_cast<LogPrintFn>(
            resolveSymbolByHash(
                liblog.c_str(),
                obf::gnuHashCt("__android_log_print"),
                obf::sysvHashCt("__android_log_print")
            )
        );
    }
}

void enqueueLog(int level, const std::string &msg) {
    if (gLogPrint) {
        auto tag = Z_STR("ZypherNC-Native");
        auto fmt = Z_STR("%s");
        gLogPrint(level, tag.c_str(), fmt.c_str(), msg.c_str());
    }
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
            gSlots[Slot].orig
        );
        return origFn(a0, a1, a2, a3);
    }
    auto pfx = Z_STR("CALL isValid() -> true [");
    enqueueLog(kLogInfo, std::string(pfx.c_str()) + gSlots[Slot].label + "]");
    return true;
}

using SlotFn = bool (*)(uintptr_t, uintptr_t, uintptr_t, uintptr_t);

constexpr SlotFn kSlotFns[kMaxSlots] = {
    replaceIsValidSlot<0>,  replaceIsValidSlot<1>,  replaceIsValidSlot<2>,  replaceIsValidSlot<3>,
    replaceIsValidSlot<4>,  replaceIsValidSlot<5>,  replaceIsValidSlot<6>,  replaceIsValidSlot<7>,
    replaceIsValidSlot<8>,  replaceIsValidSlot<9>,  replaceIsValidSlot<10>, replaceIsValidSlot<11>,
    replaceIsValidSlot<12>, replaceIsValidSlot<13>, replaceIsValidSlot<14>, replaceIsValidSlot<15>,
};

Vec3 hookReadVec3(uintptr_t arg) {
    if (!gOrigReadVec3) return Vec3{};
    Vec3 ret = gOrigReadVec3(arg);
    uintptr_t base = gLibBase.load(std::memory_order_relaxed);
    if (base == 0) return ret;

    uintptr_t ra = reinterpret_cast<uintptr_t>(__builtin_return_address(0));
    uintptr_t off = ra - base;
    if (off < kCallSiteMin || off > kCallSiteMax) {
        return ret;
    }

    const float *dataX = readGotFloatPtr(base, kOffDataX);
    if (!dataX) return ret;
    tl_bufA[0] = dataX[0];
    tl_bufA[1] = dataX[1];
    tl_bufA[2] = dataX[2];
    tl_bufB[0] = ret.x;
    tl_bufB[1] = ret.y;
    tl_bufB[2] = ret.z;
    tl_flag = true;
    return ret;
}

Vec3 hookToRotator(Vec3 v) {
    if (!tl_flag || !gOrigToRotator) {
        return gOrigToRotator ? gOrigToRotator(v) : v;
    }
    tl_flag = false;

    uintptr_t base = gLibBase.load(std::memory_order_relaxed);
    if (base == 0) {
        return gOrigToRotator(v);
    }

    const float *predPos = readGotFloatPtr(base, kOffDataX);
    const float *speedPtr = readGotFloatPtr(base, kOffDataS);
    if (!predPos || !speedPtr) {
        return gOrigToRotator(v);
    }

    float rawS = *speedPtr;
    if (rawS <= 0.0f) {
        return gOrigToRotator(v);
    }
    float speedCmPerSec = (rawS < 5000.0f) ? (rawS * 100.0f) : rawS;

    float camX = predPos[0] - v.x;
    float camY = predPos[1] - v.y;
    float camZ = predPos[2] - v.z;

    float A[3] = {tl_bufA[0], tl_bufA[1], tl_bufA[2]};
    float B[3] = {tl_bufB[0], tl_bufB[1], tl_bufB[2]};

    float dx = A[0] - camX;
    float dy = A[1] - camY;
    float dz = A[2] - camZ;
    float t = std::sqrtf(dx * dx + dy * dy + dz * dz) / speedCmPerSec;

    for (int i = 0; i < 3; ++i) {
        float speed = speedCmPerSec * std::expf(-kDragCoeff * t);
        if (speed <= 0.0f) break;
        float px = A[0] + B[0] * t - camX;
        float py = A[1] + B[1] * t - camY;
        float pz = A[2] + B[2] * t + 0.5f * kGravity * t * t - camZ;
        float dist = std::sqrtf(px * px + py * py + pz * pz);
        t = dist / speed;
    }

    Vec3 dir{
        (A[0] + B[0] * t) - camX,
        (A[1] + B[1] * t) - camY,
        v.z
    };
    return gOrigToRotator(dir);
}

void *hookDrawEspFromSharedBuffer(void *esp, float w, float h) {
    tl_drawSlotIdx = 0;
    tl_inDrawEsp = true;
    void *ret = gOrigDrawEsp ? gOrigDrawEsp(esp, w, h) : nullptr;
    tl_inDrawEsp = false;
    return ret;
}

bool isValidUserPtr(uintptr_t p) {
    return p >= 0x10000000ULL && p <= 0x7FFFFFFFFFFFULL && (p & 3ULL) == 0;
}

uintptr_t readLoaderGotVal(uintptr_t base, uintptr_t gotOff) {
    uintptr_t slot = *reinterpret_cast<const uintptr_t *>(base + gotOff);
    return slot ? *reinterpret_cast<const uintptr_t *>(slot) : 0;
}

void writeMapsDump(const std::string &dir) {
    FILE *in = std::fopen("/proc/self/maps", "r");
    FILE *out = std::fopen((dir + "/maps.txt").c_str(), "w");
    if (in && out) {
        char buf[1024];
        while (std::fgets(buf, sizeof(buf), in)) {
            std::fputs(buf, out);
        }
    }
    if (in) std::fclose(in);
    if (out) std::fclose(out);
}

void writeOffsetsDump(const std::string &dir, uintptr_t base) {
    FILE *out = std::fopen((dir + "/loader_offsets.txt").c_str(), "w");
    if (!out) return;
    struct GotEntry { const char *name; uintptr_t off; };
    static constexpr GotEntry kEntries[] = {
        {"UE4", 0x28ec58},
        {"GWorld", 0x28eb48},
        {"GNames", 0x28eb50},
        {"Mesh", 0x28eb58},
        {"ComponentToWorld", 0x28eb60},
        {"StaticMesh", 0x28eb68},
        {"RootComponent", 0x28eb70},
        {"CameraCache", 0x28eb78},
        {"bHidden", 0x28eb80},
        {"bDead", 0x28eb88},
        {"TeamID", 0x28eb90},
        {"Role", 0x28eb98},
        {"Health", 0x28eba0},
        {"bEnsure", 0x28eba8},
        {"PlayerName", 0x28ebb0},
        {"Children", 0x28ebb8},
        {"AttachmentReplication", 0x28ebc0},
        {"AttachSocket", 0x28ebc8},
        {"WeaponId", 0x28ebd0},
        {"CurBulletInClip", 0x28ebd8},
        {"CurMaxBulletNumInOneClip", 0x28ebe0},
        {"AcknowledgedPawn", 0x28ebe8},
        {"LineOfSightTo", 0x28ebf0},
        {"WeaponManagerComponent", 0x28ebf8},
        {"CurrentWeaponReplicated", 0x28ec00},
        {"ShootWeaponEntityComp", 0x28ec08},
        {"ThirdPersonCameraComponent", 0x28ec10},
        {"FieldOfView", 0x28ec18},
        {"Controller", 0x28ec20},
        {"ControlRotation", 0x28ec28},
        {"AimControlRotationAdditive", 0x28ec30},
        {"bIsWeaponFiring", 0x28ec38},
        {"BulletFireSpeed", 0x28ec40},
        {"CharacterMovement", 0x28ec48},
        {"Velocity", 0x28ec50},
    };
    std::fprintf(out, "libGame-Loader.so = 0x%lx\n", static_cast<unsigned long>(base));
    for (const auto &e : kEntries) {
        std::fprintf(out, "%s = 0x%lx\n", e.name, static_cast<unsigned long>(readLoaderGotVal(base, e.off)));
    }
    std::fclose(out);
}

void writeGNamesDump(const std::string &dir, uintptr_t base) {
    uintptr_t chunks = 0;
    for (int attempt = 0; attempt < 120; ++attempt) {
        uintptr_t ue4 = readLoaderGotVal(base, 0x28ec58);
        uintptr_t offGNames = readLoaderGotVal(base, 0x28eb50);
        if (isValidUserPtr(ue4) && offGNames != 0) {
            uintptr_t gnamesPtr = *reinterpret_cast<const uintptr_t *>(ue4 + offGNames);
            if (isValidUserPtr(gnamesPtr)) {
                uintptr_t cand = *reinterpret_cast<const uintptr_t *>(gnamesPtr + 0x110);
                if (isValidUserPtr(cand)) {
                    chunks = cand;
                    break;
                }
            }
        }
        usleep(250000);
    }
    if (!isValidUserPtr(chunks)) {
        enqueueLog(kLogWarn, "GNames dump skipped: chunks not ready after 30s");
        return;
    }

    FILE *out = std::fopen((dir + "/gnames.txt").c_str(), "w");
    if (!out) return;

    uint32_t written = 0;
    for (uint32_t id = 0; id < 200000; ++id) {
        uint32_t chunkIdx = id >> 14;
        uint32_t within = id & 0x3fffU;
        uintptr_t chunk = *reinterpret_cast<const uintptr_t *>(chunks + static_cast<size_t>(chunkIdx) * 8);
        if (!isValidUserPtr(chunk)) continue;
        uintptr_t entry = *reinterpret_cast<const uintptr_t *>(chunk + static_cast<size_t>(within) * 8);
        if (!isValidUserPtr(entry)) continue;
        const char *str = reinterpret_cast<const char *>(entry + 0xc);
        char clean[48]{};
        size_t len = 0;
        while (len < 40 && str[len] >= 0x20 && str[len] <= 0x7e) {
            clean[len] = str[len];
            ++len;
        }
        if (len > 0 && str[len] == '\0') {
            std::fprintf(out, "%u\t%s\n", id, clean);
            ++written;
        }
    }
    std::fclose(out);
    enqueueLog(kLogInfo, std::string("GNames dumped: ") + std::to_string(written) + " entries");
}

void *dumpWorkerMain(void *) {
    std::string dir;
    {
        std::lock_guard<std::mutex> lock(gDumpMutex);
        dir = gDumpDir;
    }
    uintptr_t base = gLibBase.load(std::memory_order_relaxed);
    if (dir.empty() || base == 0) return nullptr;

    writeMapsDump(dir);
    writeOffsetsDump(dir, base);
    writeGNamesDump(dir, base);
    enqueueLog(kLogInfo, std::string("UE4 dump written to: ") + dir);
    return nullptr;
}

void hookPopulateSharedEspBuffer(uintptr_t sharedBuf) {
    if (gOrigPopulateEsp) {
        gOrigPopulateEsp(sharedBuf);
    }
    uintptr_t base = gLibBase.load(std::memory_order_relaxed);
    if (base == 0) return;

    std::string dir;
    {
        std::lock_guard<std::mutex> lock(gDumpMutex);
        dir = gDumpDir;
    }
    if (dir.empty()) return;

    if (!gStaticDumpStarted.exchange(true, std::memory_order_relaxed)) {
        pthread_t tid;
        if (pthread_create(&tid, nullptr, dumpWorkerMain, nullptr) == 0) {
            pthread_detach(tid);
        }
    }

    uintptr_t pawn = readLoaderGotVal(base, 0x28ecf8);
    uintptr_t offWepMgr = readLoaderGotVal(base, 0x28ebf8);
    uintptr_t offCurWep = readLoaderGotVal(base, 0x28ec00);
    uintptr_t offWepId = readLoaderGotVal(base, 0x28ebd0);
    if (isValidUserPtr(pawn) && offWepMgr && offCurWep && offWepId) {
        uintptr_t mgr = *reinterpret_cast<const uintptr_t *>(pawn + offWepMgr);
        if (isValidUserPtr(mgr)) {
            uintptr_t wep = *reinterpret_cast<const uintptr_t *>(mgr + offCurWep);
            if (isValidUserPtr(wep)) {
                int32_t wepId = *reinterpret_cast<const int32_t *>(wep + offWepId);
                if (wepId >= 100000 && wepId <= 999999) {
                    std::lock_guard<std::mutex> lock(gDumpMutex);
                    if (gSeenWeaponIds.insert(wepId).second) {
                        FILE *out = std::fopen((dir + "/weapons_seen.txt").c_str(), "a");
                        if (out) {
                            std::fprintf(out, "%d\n", wepId);
                            std::fclose(out);
                        }
                    }
                }
            }
        }
    }
}

int hookUsleep(useconds_t usec) {
    if (usec == kLoaderSleepUs) {
        uintptr_t base = gLibBase.load(std::memory_order_relaxed);
        if (base != 0) {
            uintptr_t ra = reinterpret_cast<uintptr_t>(__builtin_return_address(0));
            if (ra >= base && (ra - base) < kLoaderCodeSpan) {
                usec = kClampedSleepUs;
            }
        }
    }
    return gOrigUsleep ? gOrigUsleep(usec) : 0;
}

bool isSystemOrSelfLib(const char *path) {
    if (!path || !*path) return true;
    if (std::strstr(path, Z_STR("libzypher_native.so").c_str()) != nullptr) return true;
    if (std::strstr(path, Z_STR("liblsplant").c_str()) != nullptr) return true;
    if (std::strstr(path, Z_STR("libdobby").c_str()) != nullptr) return true;
    if (std::strstr(path, Z_STR("dev.zyphernc.module").c_str()) != nullptr) return true;
    if (std::strstr(path, Z_STR("memfd:").c_str()) != nullptr) return true;
    if (std::strstr(path, Z_STR(".gl_shader_").c_str()) != nullptr) return true;
    if (std::strncmp(path, Z_STR("/system/").c_str(), 8) == 0) return true;
    if (std::strncmp(path, Z_STR("/apex/").c_str(), 6) == 0) return true;
    if (std::strncmp(path, Z_STR("/vendor/").c_str(), 8) == 0) return true;
    if (std::strncmp(path, Z_STR("/product/").c_str(), 9) == 0) return true;
    if (std::strncmp(path, Z_STR("/odm/").c_str(), 5) == 0) return true;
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
    return std::strstr(path, Z_STR("/data/app/").c_str()) != nullptr ||
           std::strstr(path, Z_STR("/data/data/").c_str()) != nullptr;
}

std::string baseFileName(const char *path) {
    if (!path) return Z_STR("unknown.so").c_str();
    const char *slash = std::strrchr(path, '/');
    return slash ? std::string(slash + 1) : std::string(path);
}

bool isTargetSymbolName(const char *name) {
    if (!name || !*name) return false;
    auto needle = Z_STR("isValid");
    return std::strstr(name, needle.c_str()) != nullptr;
}

void installHookAt(void *addr, const std::string &libBase, const char *symName) {
    if (!addr || !gHookFunc) return;
    auto raw = reinterpret_cast<uintptr_t>(addr);
    int slot = -1;
    {
        std::lock_guard<std::mutex> lock(gHookMutex);
        if (!gHookedAddrs.insert(raw).second) return;
        if (gNextSlot >= kMaxSlots) {
            enqueueLog(kLogWarn, std::string(Z_STR("Hook slot limit reached: ").c_str()) + libBase);
            return;
        }
        slot = gNextSlot++;
        gSlots[slot].label = libBase + ":" + symName;
    }

    int rc = gHookFunc(addr, reinterpret_cast<void *>(kSlotFns[slot]), &gSlots[slot].orig);
    if (rc == 0) {
        enqueueLog(kLogInfo, std::string(Z_STR("Hooked native ").c_str()) + libBase + "#" + symName + " -> true");
    } else {
        enqueueLog(kLogError, std::string(Z_STR("Failed native hook ").c_str()) + libBase + "#" + symName + " rc=" + std::to_string(rc));
    }
}

void installDirectHook(void *addr, void *replace, void **origOut, const std::string &libBase, const char *symName) {
    if (!addr || !gHookFunc) return;
    auto raw = reinterpret_cast<uintptr_t>(addr);
    {
        std::lock_guard<std::mutex> lock(gHookMutex);
        if (!gHookedAddrs.insert(raw).second) return;
    }
    int rc = gHookFunc(addr, replace, origOut);
    if (rc == 0) {
        enqueueLog(kLogInfo, std::string(Z_STR("Hooked native ").c_str()) + libBase + "#" + symName);
    } else {
        enqueueLog(kLogError, std::string(Z_STR("Failed native hook ").c_str()) + libBase + "#" + symName + " rc=" + std::to_string(rc));
    }
}

void maybeInstallTargetSymbol(void *addr, const std::string &libBase, const char *name) {
    if (!name || !*name) return;
    if (isTargetSymbolName(name)) {
        installHookAt(addr, libBase, name);
        return;
    }
    if (std::strcmp(name, Z_STR("_Z4ReadI7Vector3ET_m").c_str()) == 0) {
        installDirectHook(
            addr,
            reinterpret_cast<void *>(hookReadVec3),
            reinterpret_cast<void **>(&gOrigReadVec3),
            libBase,
            name
        );
        return;
    }
    if (std::strcmp(name, Z_STR("_Z9ToRotator7Vector3").c_str()) == 0) {
        installDirectHook(
            addr,
            reinterpret_cast<void *>(hookToRotator),
            reinterpret_cast<void **>(&gOrigToRotator),
            libBase,
            name
        );
        return;
    }
    if (std::strcmp(name, Z_STR("_Z23DrawEspFromSharedBuffer3Espff").c_str()) == 0) {
        installDirectHook(
            addr,
            reinterpret_cast<void *>(hookDrawEspFromSharedBuffer),
            reinterpret_cast<void **>(&gOrigDrawEsp),
            libBase,
            name
        );
        return;
    }
    if (std::strcmp(name, Z_STR("_Z23populateSharedEspBufferP15SharedEspBuffer").c_str()) == 0) {
        installDirectHook(
            addr,
            reinterpret_cast<void *>(hookPopulateSharedEspBuffer),
            reinterpret_cast<void **>(&gOrigPopulateEsp),
            libBase,
            name
        );
    }
}

void scanLoadedElfDynamic(const struct dl_phdr_info *info, const std::string &libBase) {
    ElfDynTables tbl = parseElfDynamicTables(info);
    if (!tbl.valid) return;

    for (size_t i = 0; i < tbl.symCount; ++i) {
        const auto *sym = reinterpret_cast<const ElfW(Sym) *>(tbl.symtabPtr + i * tbl.syment);
        if (sym->st_shndx == SHN_UNDEF || sym->st_value == 0) continue;
        if (Z_ST_TYPE(sym->st_info) != STT_FUNC) continue;
        if (tbl.strsz > 0 && sym->st_name >= tbl.strsz) continue;
        const char *name = tbl.strtab + sym->st_name;
        void *addr = reinterpret_cast<void *>(info->dlpi_addr + sym->st_value);
        maybeInstallTargetSymbol(addr, libBase, name);
    }
}

void scanElfOnDiskSymtab(const char *path, ElfW(Addr) loadBias, const std::string &libBase) {
    if (!path || std::strstr(path, "!") != nullptr) return;
    int fd = obf::sysOpenAt(AT_FDCWD, path, O_RDONLY, 0);
    if (fd < 0) return;

    off_t size = obf::sysLseek(fd, 0, SEEK_END);
    if (size < static_cast<off_t>(sizeof(ElfW(Ehdr)))) {
        obf::sysClose(fd);
        return;
    }
    obf::sysLseek(fd, 0, SEEK_SET);

    void *map = obf::sysMmapReadOnly(fd, static_cast<size_t>(size));
    obf::sysClose(fd);
    if (map == reinterpret_cast<void *>(-1L) || map == nullptr) return;

    const auto *base = static_cast<const uint8_t *>(map);
    const auto *ehdr = reinterpret_cast<const ElfW(Ehdr) *>(base);
    if (std::memcmp(ehdr->e_ident, ELFMAG, SELFMAG) == 0 &&
        ehdr->e_shoff > 0 &&
        ehdr->e_shoff + static_cast<size_t>(ehdr->e_shnum) * sizeof(ElfW(Shdr)) <= static_cast<size_t>(size)) {
        const auto *shdrs = reinterpret_cast<const ElfW(Shdr) *>(base + ehdr->e_shoff);
        for (ElfW(Half) i = 0; i < ehdr->e_shnum; ++i) {
            if (shdrs[i].sh_type != SHT_SYMTAB) continue;
            if (shdrs[i].sh_link >= ehdr->e_shnum || shdrs[i].sh_entsize == 0) continue;
            const auto &strSh = shdrs[shdrs[i].sh_link];
            if (shdrs[i].sh_offset + shdrs[i].sh_size > static_cast<size_t>(size)) continue;
            if (strSh.sh_offset + strSh.sh_size > static_cast<size_t>(size)) continue;

            const char *strtab = reinterpret_cast<const char *>(base + strSh.sh_offset);
            size_t count = shdrs[i].sh_size / shdrs[i].sh_entsize;
            for (size_t j = 0; j < count; ++j) {
                const auto *sym = reinterpret_cast<const ElfW(Sym) *>(
                    base + shdrs[i].sh_offset + j * shdrs[i].sh_entsize
                );
                if (sym->st_shndx == SHN_UNDEF || sym->st_value == 0) continue;
                if (Z_ST_TYPE(sym->st_info) != STT_FUNC) continue;
                if (sym->st_name >= strSh.sh_size) continue;
                const char *name = strtab + sym->st_name;
                void *addr = reinterpret_cast<void *>(loadBias + sym->st_value);
                maybeInstallTargetSymbol(addr, libBase, name);
            }
        }
    }
    obf::sysMunmap(map, static_cast<size_t>(size));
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
    enqueueLog(kLogInfo, std::string(Z_STR("Scanning ELF: ").c_str()) + libBase);
    scanLoadedElfDynamic(info, libBase);
    scanElfOnDiskSymtab(info->dlpi_name, info->dlpi_addr, libBase);
    if (gOrigReadVec3 != nullptr || gOrigToRotator != nullptr ||
        gOrigDrawEsp != nullptr || gOrigPopulateEsp != nullptr) {
        uintptr_t expectedBase = 0;
        if (gLibBase.compare_exchange_strong(
                expectedBase,
                static_cast<uintptr_t>(info->dlpi_addr),
                std::memory_order_acq_rel
            )) {
            auto libC = Z_STR("libc.so");
            void *usleepAddr = resolveSymbolByHash(
                libC.c_str(),
                obf::gnuHashCt("usleep"),
                obf::sysvHashCt("usleep")
            );
            if (usleepAddr) {
                installDirectHook(
                    usleepAddr,
                    reinterpret_cast<void *>(hookUsleep),
                    reinterpret_cast<void **>(&gOrigUsleep),
                    libC.c_str(),
                    Z_STR("usleep").c_str()
                );
            }
        }
    }
    return 0;
}

void onLibraryLoaded(const char *name, void *handle) {
    if (!name || !matchesScopeLibs(name)) return;
    std::string libBase = baseFileName(name);
    if (handle) {
        dl_iterate_phdr(phdrScanCallback, const_cast<char *>(name));
        return;
    }
    dl_iterate_phdr(phdrScanCallback, const_cast<char *>(name));
}

void parseCsv(const char *csv, std::vector<std::string> &out) {
    out.clear();
    if (!csv || !*csv) return;
    const char *start = csv;
    while (*start) {
        const char *comma = std::strchr(start, ',');
        size_t len = comma ? static_cast<size_t>(comma - start) : std::strlen(start);
        if (len > 0) {
            out.emplace_back(start, len);
        }
        if (!comma) break;
        start = comma + 1;
    }
}

bool copyFdToFd(int srcFd, int dstFd, bool checkElfHeader) {
    uint8_t buf[16384];
    bool checked = !checkElfHeader;
    size_t total = 0;
    while (true) {
        ssize_t n = obf::sysRead(srcFd, buf, sizeof(buf));
        if (n < 0) {
            obf::secureZero(buf, sizeof(buf));
            return false;
        }
        if (n == 0) break;
        if (!checked) {
            if (n < 4 || std::memcmp(buf, ELFMAG, SELFMAG) != 0) {
                obf::secureZero(buf, sizeof(buf));
                return false;
            }
            checked = true;
        }
        size_t off = 0;
        while (off < static_cast<size_t>(n)) {
            ssize_t w = obf::sysWrite(dstFd, buf + off, static_cast<size_t>(n) - off);
            if (w <= 0) {
                obf::secureZero(buf, sizeof(buf));
                return false;
            }
            off += static_cast<size_t>(w);
        }
        total += static_cast<size_t>(n);
    }
    obf::secureZero(buf, sizeof(buf));
    return total >= sizeof(ElfW(Ehdr));
}

std::string stealthLoadFromFd(int srcFd, const char *cacheDir) {
    ensureHiddenApis();
    if (!gDlopen) return Z_STR("err:no_dlopen").c_str();

    obf::sysLseek(srcFd, 0, SEEK_SET);
    int mfd = obf::sysMemfdCreate(Z_STR("jit-cache").c_str(), 1u /* MFD_CLOEXEC */);
    if (mfd >= 0) {
        if (!copyFdToFd(srcFd, mfd, true)) {
            obf::sysClose(mfd);
            return Z_STR("err:bad_elf").c_str();
        }
        char fdPath[64]{};
        auto pfx = Z_STR("/proc/self/fd/");
        std::snprintf(fdPath, sizeof(fdPath), "%s%d", pfx.c_str(), mfd);
        void *handle = gDlopen(fdPath, RTLD_NOW | RTLD_LOCAL);
        obf::secureZero(fdPath, sizeof(fdPath));
        obf::sysClose(mfd);
        if (handle) {
            return Z_STR("ok:memfd").c_str();
        }
    }

    if (cacheDir && *cacheDir) {
        obf::sysLseek(srcFd, 0, SEEK_SET);
        char tmpPath[512]{};
        auto dot = Z_STR(".gl_shader_");
        auto ext = Z_STR(".bin");
        uint32_t rnd = static_cast<uint32_t>(reinterpret_cast<uintptr_t>(&tmpPath) ^ getpid());
        std::snprintf(tmpPath, sizeof(tmpPath), "%s/%s%08x%s", cacheDir, dot.c_str(), rnd, ext.c_str());

        int tfd = obf::sysOpenAt(AT_FDCWD, tmpPath, O_WRONLY | O_CREAT | O_TRUNC, 0700);
        if (tfd >= 0) {
            bool copied = copyFdToFd(srcFd, tfd, true);
            obf::sysClose(tfd);
            void *handle = copied ? gDlopen(tmpPath, RTLD_NOW | RTLD_LOCAL) : nullptr;
            obf::sysUnlinkAt(AT_FDCWD, tmpPath, 0);
            obf::secureZero(tmpPath, sizeof(tmpPath));
            if (handle) {
                return Z_STR("ok:cache_unlinked").c_str();
            }
        }
    }

    const char *err = gDlerror ? gDlerror() : nullptr;
    return std::string(Z_STR("err:").c_str()) + (err ? err : "dlopen_failed");
}

jboolean JNICALL jniNativeIsReady(JNIEnv *, jobject) {
    return gHookFunc != nullptr ? JNI_TRUE : JNI_FALSE;
}

void JNICALL jniNativeSetEnabled(JNIEnv *, jobject, jboolean enabled) {
    gNativeHookEnabled.store(enabled == JNI_TRUE, std::memory_order_relaxed);
}

void JNICALL jniNativeConfigure(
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
        auto mName = Z_STR("onNativeLog");
        auto mSig = Z_STR("(ILjava/lang/String;)V");
        gOnNativeLog = env->GetMethodID(cls, mName.c_str(), mSig.c_str());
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
        parseCsv(csvChars, gTargetLibNames);
    }
    if (dirChars) env->ReleaseStringUTFChars(jNativeDir, dirChars);
    if (csvChars) env->ReleaseStringUTFChars(jLibNamesCsv, csvChars);

    ensureHiddenApis();
    ensureLogWorker();
    dl_iterate_phdr(phdrScanCallback, nullptr);
}

jstring JNICALL jniNativeLoadCustomLib(
    JNIEnv *env,
    jobject,
    jstring jKey,
    jint srcFd,
    jstring jDiskPath,
    jstring jCacheDir
) {
    const char *keyChars = jKey ? env->GetStringUTFChars(jKey, nullptr) : nullptr;
    std::string key = keyChars ? keyChars : "";
    if (keyChars) env->ReleaseStringUTFChars(jKey, keyChars);

    {
        std::lock_guard<std::mutex> lock(gHookMutex);
        if (!key.empty() && gLoadedCustomKeys.count(key) > 0) {
            return env->NewStringUTF(Z_STR("skip:already").c_str());
        }
    }

    const char *pathChars = jDiskPath ? env->GetStringUTFChars(jDiskPath, nullptr) : nullptr;
    const char *cacheChars = jCacheDir ? env->GetStringUTFChars(jCacheDir, nullptr) : nullptr;

    std::string status;
    if (srcFd >= 0) {
        status = stealthLoadFromFd(static_cast<int>(srcFd), cacheChars);
    } else if (pathChars && *pathChars) {
        int diskFd = obf::sysOpenAt(AT_FDCWD, pathChars, O_RDONLY, 0);
        if (diskFd >= 0) {
            status = stealthLoadFromFd(diskFd, cacheChars);
            obf::sysClose(diskFd);
        }
        if (status.rfind(Z_STR("ok:").c_str(), 0) != 0) {
            ensureHiddenApis();
            void *h = gDlopen ? gDlopen(pathChars, RTLD_NOW | RTLD_LOCAL) : nullptr;
            if (h) {
                status = Z_STR("ok:direct").c_str();
            } else {
                const char *err = gDlerror ? gDlerror() : nullptr;
                status = std::string(Z_STR("err:").c_str()) + (err ? err : "open_failed");
            }
        }
    } else {
        status = Z_STR("err:no_source").c_str();
    }

    if (pathChars) env->ReleaseStringUTFChars(jDiskPath, pathChars);
    if (cacheChars) env->ReleaseStringUTFChars(jCacheDir, cacheChars);

    if (status.rfind(Z_STR("ok:").c_str(), 0) == 0 && !key.empty()) {
        std::lock_guard<std::mutex> lock(gHookMutex);
        gLoadedCustomKeys.insert(key);
    }
    return env->NewStringUTF(status.c_str());
}

jint JNICALL jniNativeGetNextLineState(JNIEnv *, jobject) {
    if (!tl_inDrawEsp) return 0;
    uintptr_t base = gLibBase.load(std::memory_order_relaxed);
    if (base == 0) return 0;
    const auto *buf = *reinterpret_cast<const uint8_t * const *>(base + kOffSharedMmapPtr);
    if (!buf || reinterpret_cast<uintptr_t>(buf) == static_cast<uintptr_t>(-1)) {
        return 0;
    }
    while (tl_drawSlotIdx < kSharedMaxPlayers) {
        const uint8_t *slot = buf + kSharedPlayerStart +
                              static_cast<size_t>(tl_drawSlotIdx) * kSharedPlayerStride;
        ++tl_drawSlotIdx;
        if (slot[0] != 0) {
            if (slot[1] != 0) return 2;
            return slot[2] != 0 ? 1 : 0;
        }
    }
    return 0;
}

void JNICALL jniNativeSetDumpDir(JNIEnv *env, jobject, jstring jDir) {
    const char *chars = jDir ? env->GetStringUTFChars(jDir, nullptr) : nullptr;
    {
        std::lock_guard<std::mutex> lock(gDumpMutex);
        gDumpDir = chars ? chars : "";
    }
    if (chars) env->ReleaseStringUTFChars(jDir, chars);
}

bool registerModuleNatives(JNIEnv *env) {
    auto clsName = Z_STR("dev/zyphernc/module/ModuleEntry");
    jclass cls = env->FindClass(clsName.c_str());
    if (!cls) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }

    auto nReady = Z_STR("nativeIsReady");
    auto sReady = Z_STR("()Z");
    auto nEnable = Z_STR("nativeSetEnabled");
    auto sEnable = Z_STR("(Z)V");
    auto nConf = Z_STR("nativeConfigure");
    auto sConf = Z_STR("(Ljava/lang/String;Ljava/lang/String;)V");
    auto nLoad = Z_STR("nativeLoadCustomLib");
    auto sLoad = Z_STR("(Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;)Ljava/lang/String;");
    auto nState = Z_STR("nativeGetNextLineState");
    auto sState = Z_STR("()I");
    auto nDump = Z_STR("nativeSetDumpDir");
    auto sDump = Z_STR("(Ljava/lang/String;)V");

    JNINativeMethod methods[] = {
        {const_cast<char *>(nReady.c_str()), const_cast<char *>(sReady.c_str()), reinterpret_cast<void *>(jniNativeIsReady)},
        {const_cast<char *>(nEnable.c_str()), const_cast<char *>(sEnable.c_str()), reinterpret_cast<void *>(jniNativeSetEnabled)},
        {const_cast<char *>(nConf.c_str()), const_cast<char *>(sConf.c_str()), reinterpret_cast<void *>(jniNativeConfigure)},
        {const_cast<char *>(nLoad.c_str()), const_cast<char *>(sLoad.c_str()), reinterpret_cast<void *>(jniNativeLoadCustomLib)},
        {const_cast<char *>(nState.c_str()), const_cast<char *>(sState.c_str()), reinterpret_cast<void *>(jniNativeGetNextLineState)},
        {const_cast<char *>(nDump.c_str()), const_cast<char *>(sDump.c_str()), reinterpret_cast<void *>(jniNativeSetDumpDir)},
    };
    jint rc = env->RegisterNatives(cls, methods, static_cast<jint>(sizeof(methods) / sizeof(methods[0])));
    env->DeleteLocalRef(cls);
    if (env->ExceptionCheck()) env->ExceptionClear();
    return rc == JNI_OK;
}
}  // namespace

extern "C" [[gnu::visibility("default")]] [[gnu::used]]
NativeOnModuleLoaded native_init(const NativeAPIEntries *entries) {
    if (entries) {
        gHookFunc = entries->hookFunc;
    }
    ensureHiddenApis();
    enqueueLog(kLogInfo, Z_STR("native_init attached (hookFunc ready)").c_str());
    return onLibraryLoaded;
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    {
        std::lock_guard<std::mutex> lock(gJniMutex);
        gJvm = vm;
    }
    ensureHiddenApis();
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_OK && env) {
        registerModuleNatives(env);
    }
    ensureLogWorker();
    return JNI_VERSION_1_6;
}
