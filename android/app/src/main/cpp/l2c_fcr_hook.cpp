/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

#include <android/log.h>
#include <cstring>
#include <string>
#include <string_view>
#include <vector>
#include <fcntl.h>
#include <unistd.h>
#include <sys/stat.h>
#include <elf.h>
#include <atomic>
#include <jni.h>

#include "l2c_fcr_hook.h"

extern "C" {
#include "xz.h"
}

#define LOG_TAG "LibrePodsHook"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static HookFunType hook_func = nullptr;

static uint8_t (*original_l2c_fcr_chk_chan_modes)(void *) = nullptr;

static tBTA_STATUS (*original_BTA_DmSetLocalDiRecord)(tSDP_DI_RECORD *, uint32_t *) = nullptr;
static tBTA_STATUS (*original_QTI_DmSetLocalDiRecord)(tSDP_DI_RECORD *, uint32_t *) = nullptr;

// The newer BTA wrapper returns bool and keeps the record handle on its stack.
// Its SDP registration function still returns a 16-bit status and an output handle.
using SdpSetLocalDiRecord = uint16_t (*)(const tSDP_DI_RECORD *, uint32_t *);
static SdpSetLocalDiRecord original_SDP_SetLocalDiRecord = nullptr;
static SdpSetLocalDiRecord original_QTI_SDP_SetLocalDiRecord = nullptr;
static constexpr uint16_t SDP_GENERIC_ERROR = 7;
static constexpr char BTA_DI_RECORD_WITHOUT_HANDLE[] = "_Z22BTA_DmSetLocalDiRecordP15t_sdp_di_record";
static constexpr char SDP_DI_RECORD_WITH_HANDLE[] = "_Z20SDP_SetLocalDiRecordPK15t_sdp_di_recordPj";

// AOSP sdp_db.cc: values are copied synchronously from a big-endian byte stream.
using SdpAddAttribute = bool (*)(uint32_t, uint16_t, uint8_t, uint32_t, uint8_t *);
static SdpAddAttribute sdpAddAttribute = nullptr;
static SdpAddAttribute qtiSdpAddAttribute = nullptr;

static std::atomic<bool> enableSdpHook(false);

uint8_t fake_l2c_fcr_chk_chan_modes(void *p_ccb) {
    LOGI("fake_l2c_fcr_chk_chan_modes called");
    uint8_t orig = 0;
    if (original_l2c_fcr_chk_chan_modes)
        orig = original_l2c_fcr_chk_chan_modes(p_ccb);

    LOGI("fake_l2c_fcr_chk_chan_modes: orig = %d, returning 1", orig);
    return 1;
}

static void advertiseTipiCapability(uint32_t handle, SdpAddAttribute add_attribute) {
    if (!add_attribute) {
        LOGE("TiPi SDP capability unavailable: SDP_AddAttribute was not resolved");
        return;
    }

    // iOS 16 bluetoothd: local DID setup at sub_1003EB5EC, registration at
    // sub_1000CCDB0, and TiPi feature 31 at sub_10038A964. Its OI_UINT64 is
    // {ms32, ls32}; the ls32 low bit becomes the final byte on the wire.
    // Advertise only the implemented TiPi support, not the complete iOS mask.
    uint8_t features[] = {0, 0, 0, 0};
    uint8_t version[] = {0, 1};
    uint8_t extended_features[] = {0, 0, 0, 0, 0, 0, 0, 1};
    constexpr uint8_t unsigned_integer = 1;
    const bool added =
            add_attribute(handle, 0xA000, unsigned_integer, sizeof(features), features) &&
            add_attribute(handle, 0xAFFF, unsigned_integer, sizeof(version), version) &&
            add_attribute(handle, 0xA001, unsigned_integer, sizeof(extended_features), extended_features);
    LOGI("TiPi SDP capability registered=%d handle=0x%x", added, handle);
}

template <typename Record, typename Status>
static Status setLocalDiRecord(Record *p_device_info, uint32_t *p_handle,
                               Status (*original)(Record *, uint32_t *),
                               SdpAddAttribute add_attribute, Status failure) {
    if (!original) {
        LOGE("SDP Device ID registration: original function unavailable");
        return failure;
    }

    const bool spoof_apple = enableSdpHook.load(std::memory_order_relaxed) && p_device_info;
    tSDP_DI_RECORD device_info{};
    if (spoof_apple) {
        // Registration consumes the record synchronously; keep the caller's identity intact.
        device_info = *p_device_info;
        device_info.vendor = 0x004C;
        device_info.vendor_id_source = 0x0001;
        p_device_info = &device_info;
    }

    // Registration has side effects. In particular, logging must not invoke it again.
    const Status status = original(p_device_info, p_handle);
    if (spoof_apple && device_info.primary_record && status == 0 &&
        p_handle && *p_handle) {
        advertiseTipiCapability(*p_handle, add_attribute);
    }
    LOGI("SDP Device ID registration: spoof_apple=%d, status=%d", spoof_apple, status);
    return status;
}

tBTA_STATUS fake_BTA_DmSetLocalDiRecord(tSDP_DI_RECORD *record, uint32_t *handle) {
    return setLocalDiRecord(record, handle, original_BTA_DmSetLocalDiRecord, sdpAddAttribute, BTA_FAILURE);
}

static tBTA_STATUS fake_QTI_DmSetLocalDiRecord(tSDP_DI_RECORD *record, uint32_t *handle) {
    return setLocalDiRecord(record, handle, original_QTI_DmSetLocalDiRecord, qtiSdpAddAttribute, BTA_FAILURE);
}

static uint16_t fake_SDP_SetLocalDiRecord(const tSDP_DI_RECORD *record, uint32_t *handle) {
    return setLocalDiRecord(record, handle, original_SDP_SetLocalDiRecord, sdpAddAttribute, SDP_GENERIC_ERROR);
}

static uint16_t fake_QTI_SDP_SetLocalDiRecord(const tSDP_DI_RECORD *record, uint32_t *handle) {
    return setLocalDiRecord(record, handle, original_QTI_SDP_SetLocalDiRecord, qtiSdpAddAttribute, SDP_GENERIC_ERROR);
}

static bool decompressXZ(const uint8_t *input, size_t input_size, std::vector<uint8_t> &output) {

    LOGI("decompressXZ called with input_size: %zu", input_size);

    xz_crc32_init();
#ifdef XZ_USE_CRC64
    xz_crc64_init();
#endif

    struct xz_dec *dec = xz_dec_init(XZ_DYNALLOC, 64U << 20);
    if (!dec) {
        LOGE("decompressXZ: xz_dec_init failed");
        return false;
    }
    LOGI("decompressXZ: xz_dec_init succeeded");

    struct xz_buf buf{};
    buf.in = input;
    buf.in_pos = 0;
    buf.in_size = input_size;

    output.resize(input_size * 8);

    buf.out = output.data();
    buf.out_pos = 0;
    buf.out_size = output.size();

    LOGI("decompressXZ: entering decompression loop");
    while (true) {
        LOGI("decompressXZ: xz_dec_run iteration, buf.in_pos: %zu, buf.out_pos: %zu", buf.in_pos,
             buf.out_pos);
        enum xz_ret ret = xz_dec_run(dec, &buf);

        LOGI("decompressXZ: xz_dec_run returned %d", ret);

        if (ret == XZ_STREAM_END)
            break;

        if (ret != XZ_OK) {
            LOGE("decompressXZ: xz_dec_run error");
            xz_dec_end(dec);
            return false;
        }

        if (buf.out_pos == buf.out_size) {
            size_t old = output.size();
            LOGI("decompressXZ: resizing output to %zu", old * 2);
            output.resize(old * 2);
            buf.out = output.data();
            buf.out_size = output.size();
        }
    }

    output.resize(buf.out_pos);
    xz_dec_end(dec);
    LOGI("decompressXZ: decompression successful, output size: %zu", output.size());
    return true;
}

static bool getLibraryPath(const char *name, std::string &out) {
    LOGI("getLibraryPath called with name: %s", name);

    FILE *fp = fopen("/proc/self/maps", "r");
    if (!fp) {
        LOGE("getLibraryPath: fopen failed");
        return false;
    }

    char line[1024];

    LOGI("getLibraryPath: scanning /proc/self/maps");
    while (fgets(line, sizeof(line), fp)) {
        if (strstr(line, name)) {
            LOGI("getLibraryPath: found line containing %s", name);
            char *path = strchr(line, '/');
            if (path) {
                out = path;
                out.erase(out.find('\n'));
                LOGI("getLibraryPath: path found: %s", out.c_str());
                fclose(fp);
                return true;
            }
        }
    }

    fclose(fp);
    LOGI("getLibraryPath: failed to find path for %s", name);
    return false;
}

static uintptr_t getModuleBase(const char *name) {
    LOGI("getModuleBase called with name: %s", name);

    FILE *fp = fopen("/proc/self/maps", "r");
    if (!fp) {
        LOGE("getModuleBase: fopen failed");
        return 0;
    }

    char line[1024];
    uintptr_t base = 0;

    LOGI("getModuleBase: scanning /proc/self/maps");
    while (fgets(line, sizeof(line), fp)) {
        if (strstr(line, name)) {
            base = strtoull(line, nullptr, 16);
            LOGI("getModuleBase: found base at 0x%lx", base);
            break;
        }
    }

    fclose(fp);
    LOGI("getModuleBase: failed to find base for %s", name);
    return base;
}

enum class SymbolMatch { Substring, Prefix, Exact };

static bool matchesSymbol(std::string_view name, std::string_view pattern, SymbolMatch match) {
    switch (match) {
        case SymbolMatch::Substring: return name.find(pattern) != std::string_view::npos;
        case SymbolMatch::Prefix: return name.starts_with(pattern);
        case SymbolMatch::Exact: return name == pattern;
    }
    return false;
}

static uint64_t
findSymbolOffsetDynsym(const std::vector<uint8_t> &elf, const char *pattern,
                       SymbolMatch match = SymbolMatch::Substring, std::string *matched_name = nullptr) {

    LOGI("findSymbolOffsetDynsym called with %s", pattern);

    auto *eh = reinterpret_cast<const Elf64_Ehdr *>(elf.data());
    auto *shdr = reinterpret_cast<const Elf64_Shdr *>(
            elf.data() + eh->e_shoff);

    const char *shstr = reinterpret_cast<const char *>(
            elf.data() + shdr[eh->e_shstrndx].sh_offset);

    const Elf64_Shdr *dynsym = nullptr;
    const Elf64_Shdr *dynstr = nullptr;

    for (int i = 0; i < eh->e_shnum; ++i) {
        const char *secname = shstr + shdr[i].sh_name;

        if (!strcmp(secname, ".dynsym"))
            dynsym = &shdr[i];
        if (!strcmp(secname, ".dynstr"))
            dynstr = &shdr[i];
    }

    if (!dynsym || !dynstr) {
        LOGE("findSymbolOffsetDynsym: dynsym or dynstr not found");
        return 0;
    }

    auto *symbols = reinterpret_cast<const Elf64_Sym *>(
            elf.data() + dynsym->sh_offset);

    const char *strings = reinterpret_cast<const char *>(
            elf.data() + dynstr->sh_offset);

    size_t count = dynsym->sh_size / sizeof(Elf64_Sym);

    LOGI("findSymbolOffsetDynsym: scanning %zu symbols", count);

    for (size_t i = 0; i < count; ++i) {
        const char *name = strings + symbols[i].st_name;

        if (symbols[i].st_shndx != SHN_UNDEF && ELF64_ST_TYPE(symbols[i].st_info) == STT_FUNC &&
            matchesSymbol(name, pattern, match)) {

            LOGI("findSymbolOffsetDynsym: matched %s @ 0x%lx", name,
                 (unsigned long) symbols[i].st_value);

            if (matched_name) *matched_name = name;
            return symbols[i].st_value;
        }
    }

    LOGI("findSymbolOffsetDynsym: no match for %s", pattern);
    return 0;
}

static uint64_t findSymbolOffset(const std::vector<uint8_t> &elf, const char *pattern,
                                 SymbolMatch match = SymbolMatch::Substring, std::string *matched_name = nullptr) {

    LOGI("findSymbolOffset called with pattern: %s", pattern);

    auto *eh = reinterpret_cast<const Elf64_Ehdr *>(elf.data());
    auto *shdr = reinterpret_cast<const Elf64_Shdr *>(
            elf.data() + eh->e_shoff);

    const char *shstr = reinterpret_cast<const char *>(
            elf.data() + shdr[eh->e_shstrndx].sh_offset);

    const Elf64_Shdr *symtab = nullptr;
    const Elf64_Shdr *strtab = nullptr;

    LOGI("findSymbolOffset: parsing ELF sections");
    for (int i = 0; i < eh->e_shnum; ++i) {
        const char *secname = shstr + shdr[i].sh_name;
        if (!strcmp(secname, ".symtab"))
            symtab = &shdr[i];
        if (!strcmp(secname, ".strtab"))
            strtab = &shdr[i];
    }

    if (!symtab || !strtab) {
        LOGE("findSymbolOffset: symtab or strtab not found");
        return 0;
    }
    LOGI("findSymbolOffset: found symtab and strtab");

    auto *symbols = reinterpret_cast<const Elf64_Sym *>(
            elf.data() + symtab->sh_offset);

    const char *strings = reinterpret_cast<const char *>(
            elf.data() + strtab->sh_offset);

    size_t count = symtab->sh_size / sizeof(Elf64_Sym);

    LOGI("findSymbolOffset: scanning %zu symbols", count);
    for (size_t i = 0; i < count; ++i) {
        const char *name = strings + symbols[i].st_name;

        if (symbols[i].st_shndx != SHN_UNDEF && ELF64_ST_TYPE(symbols[i].st_info) == STT_FUNC &&
            matchesSymbol(name, pattern, match)) {

            LOGI("findSymbolOffset: matched symbol %s at 0x%lx", name,
                 (unsigned long) symbols[i].st_value);

            if (matched_name) *matched_name = name;
            return symbols[i].st_value;
        }
    }

    LOGI("findSymbolOffset: no match found for %s", pattern);
    return 0;
}

static bool isLegacyTwoArgBtaDiRecordSymbol(const char *name) {
    // The Android 17 one-argument bool ABI cannot use the legacy status/handle hook.
    return name && (!strcmp(name, "_Z22BTA_DmSetLocalDiRecordP15t_sdp_di_recordPj") ||
                    !strcmp(name, "_Z22BTA_DmSetLocalDiRecordPK15t_sdp_di_recordPj") ||
                    !strcmp(name, "_Z22BTA_DmSetLocalDiRecordP14tSDP_DI_RECORDPj") ||
                    !strcmp(name, "_Z22BTA_DmSetLocalDiRecordPK14tSDP_DI_RECORDPj"));
}

template <typename RegisterDiRecord>
static bool installDiRecordHook(const char *libname, const char *api, uintptr_t target,
                                uintptr_t writer, RegisterDiRecord replacement,
                                RegisterDiRecord &original, SdpAddAttribute &add_attribute) {
    if (original) return true;
    add_attribute = reinterpret_cast<SdpAddAttribute>(writer);
    const int result = hook_func(reinterpret_cast<void *>(target),
                                 reinterpret_cast<void *>(replacement),
                                 reinterpret_cast<void **>(&original));
    LOGI("%s hook result=%d tipi_writer=%d stack=%s", api, result,
         add_attribute != nullptr, libname);
    return result == 0 && original;
}

static bool hookLibrary(const char *libname) {
    LOGI("hookLibrary called with libname: %s", libname);

    if (!hook_func) {
        LOGE("hook_func not initialized");
        return false;
    }

    std::string path;
    if (!getLibraryPath(libname, path)) {
        LOGE("Failed to locate %s", libname);
        return false;
    }
    LOGI("hookLibrary: located path: %s", path.c_str());

    int fd = open(path.c_str(), O_RDONLY);
    if (fd < 0) {
        LOGE("hookLibrary: open failed");
        return false;
    }

    struct stat st{};
    if (fstat(fd, &st) != 0) {
        LOGE("hookLibrary: fstat failed");
        close(fd);
        return false;
    }
    LOGI("hookLibrary: opened file, size: %lld", (long long) st.st_size);

    std::vector<uint8_t> file(st.st_size);
    read(fd, file.data(), st.st_size);
    close(fd);

    auto *eh = reinterpret_cast<Elf64_Ehdr *>(file.data());
    auto *shdr = reinterpret_cast<Elf64_Shdr *>(
            file.data() + eh->e_shoff);

    const char *shstr = reinterpret_cast<const char *>(
            file.data() + shdr[eh->e_shstrndx].sh_offset);

    uint64_t chk_offset = 0;
    uint64_t bta_offset = 0;
    std::string bta_symbol;
    uint64_t sdp_registration_offset = 0;
    uint64_t add_attribute_offset = 0;

    for (int i = 0; i < eh->e_shnum; ++i) {
        if (!strcmp(shstr + shdr[i].sh_name, ".gnu_debugdata")) {
            LOGI("hookLibrary: found .gnu_debugdata section");

            std::vector<uint8_t> compressed(file.begin() + shdr[i].sh_offset,
                                            file.begin() + shdr[i].sh_offset + shdr[i].sh_size);

            std::vector<uint8_t> decompressed;

            if (decompressXZ(compressed.data(), compressed.size(), decompressed)) {

                chk_offset = findSymbolOffset(decompressed, "l2c_fcr_chk_chan_modes");

                bta_offset = findSymbolOffset(decompressed, "BTA_DmSetLocalDiRecord",
                                              SymbolMatch::Substring, &bta_symbol);
                sdp_registration_offset = findSymbolOffset(decompressed, SDP_DI_RECORD_WITH_HANDLE,
                                                           SymbolMatch::Exact);
                // The mangled name length excludes SDP_AddAttributeToRecord,
                // whose first argument is a record pointer rather than a handle.
                add_attribute_offset = findSymbolOffset(decompressed, "_Z16SDP_AddAttribute", SymbolMatch::Prefix);
            } else {
                LOGE("debugdata decompress failed");
            }

            break;
        }
    }

    if (!chk_offset) {
        LOGI("fallback dynsym chk");
        chk_offset = findSymbolOffsetDynsym(file, "l2c_fcr_chk_chan_modes");
    }

    if (!bta_offset) {
        bta_offset = findSymbolOffsetDynsym(file, "BTA_DmSetLocalDiRecord",
                                            SymbolMatch::Substring, &bta_symbol);
    }
    if (bta_symbol == BTA_DI_RECORD_WITHOUT_HANDLE && !sdp_registration_offset) {
        sdp_registration_offset = findSymbolOffsetDynsym(file, SDP_DI_RECORD_WITH_HANDLE,
                                                        SymbolMatch::Exact);
    }
    if (!add_attribute_offset) {
        add_attribute_offset = findSymbolOffsetDynsym(file, "_Z16SDP_AddAttribute", SymbolMatch::Prefix);
    }

    uintptr_t base = getModuleBase(libname);
    if (!base) {
        LOGE("hookLibrary: getModuleBase failed");
        return false;
    }

    if (chk_offset) {
        void *target = reinterpret_cast<void *>(base + chk_offset);
        hook_func(target, (void *) fake_l2c_fcr_chk_chan_modes,
                  (void **) &original_l2c_fcr_chk_chan_modes);
        LOGI("hooked chk");
    }

    // JNI and QTI can coexist. Use the registration and writer from the same stack.
    const bool qti = !strcmp(libname, "libbluetooth_qti.so");
    auto &add_attribute = qti ? qtiSdpAddAttribute : sdpAddAttribute;
    const uintptr_t writer = add_attribute_offset ? base + add_attribute_offset : 0;
    bool sdp_hooked = false;
    if (isLegacyTwoArgBtaDiRecordSymbol(bta_symbol.c_str())) {
        sdp_hooked = installDiRecordHook(
                libname, "BTA Device ID", base + bta_offset, writer,
                qti ? fake_QTI_DmSetLocalDiRecord : fake_BTA_DmSetLocalDiRecord,
                qti ? original_QTI_DmSetLocalDiRecord : original_BTA_DmSetLocalDiRecord,
                add_attribute);
    } else if (bta_symbol == BTA_DI_RECORD_WITHOUT_HANDLE && sdp_registration_offset) {
        sdp_hooked = installDiRecordHook(
                libname, "SDP Device ID", base + sdp_registration_offset, writer,
                qti ? fake_QTI_SDP_SetLocalDiRecord : fake_SDP_SetLocalDiRecord,
                qti ? original_QTI_SDP_SetLocalDiRecord : original_SDP_SetLocalDiRecord,
                add_attribute);
    } else if (bta_offset) {
        LOGI("Skipping SDP hook: no supported DI registration ABI for %s in %s",
             bta_symbol.c_str(), libname);
    }

    return chk_offset || sdp_hooked;
}

static void on_library_loaded(const char *name, void *) {
    LOGI("on_library_loaded called with name: %s", name);

    if (strstr(name, "libbluetooth_jni.so")) {
        LOGI("Bluetooth JNI loaded");
        hookLibrary("libbluetooth_jni.so");
    }

    if (strstr(name, "libbluetooth_qti.so")) {
        LOGI("Bluetooth QTI loaded");
        hookLibrary("libbluetooth_qti.so");
    }
}

extern "C" [[gnu::visibility("default")]]
[[gnu::used]]
NativeOnModuleLoaded native_init(const NativeAPIEntries *entries) {
    LOGI("native_init called with entries: %p", entries);
    hook_func = (HookFunType) entries->hook_func;
    LOGI("LibrePodsNativeHook initialized, sdp hook enabled: %d",
         enableSdpHook.load(std::memory_order_relaxed));
    return on_library_loaded;
}

extern "C" JNIEXPORT void JNICALL
Java_me_kavishdevar_librepods_utils_NativeBridge_setSdpHook(JNIEnv *, jobject thiz,
                                                            jboolean enable) {
    LOGI("setSdpHook called with enable: %d", enable);
    enableSdpHook.store(enable, std::memory_order_relaxed);

    LOGI("sdp hook enabled: %d", enable);
}
