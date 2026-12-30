/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Isolated QA only. The pinned library must live beside the executable.
 * No guest, argument or environment variable controls the library path. */
static bool qa_turnip_path(const char *exe, char *out, size_t capacity) {
    static const char prefix[] = "/data/app/";
    static const char package[] = "io.github.nyzeep.orchestella.qa.s2r06g1-";
    static const char suffix[] = "/lib/arm64/libuml_vk_host_turnip.so";
    static const char library[] = "/lib/arm64/libvulkan_freedreno.so";
    if (strncmp(exe, prefix, sizeof(prefix) - 1)) return false;
    const char *p = exe + sizeof(prefix) - 1;
    if (!strncmp(p, "~~", 2)) {
        p = strchr(p + 2, '/');
        if (!p) return false;
        ++p;
    }
    if (strncmp(p, package, sizeof(package) - 1)) return false;
    p += sizeof(package) - 1;
    const char *tail = strchr(p, '/');
    if (!tail || tail == p || strcmp(tail, suffix)) return false;
    size_t n = (size_t)(tail - exe);
    if (n + sizeof(library) > capacity) return false;
    memcpy(out, exe, n);
    memcpy(out + n, library, sizeof(library));
    return true;
}

static bool qa_match_turnip(const char *path, const char *pin, const struct stat *identity) {
    char digest[65];
    uint64_t bytes;
    return S_ISREG(identity->st_mode) && identity->st_nlink == 1 &&
           (identity->st_mode & 0022) == 0 && identity->st_size > 0 &&
           identity->st_size <= (256 << 20) && host_sha256_file_hex(path, digest, &bytes) &&
           bytes == (uint64_t)identity->st_size && !strcmp(digest, pin);
}

#ifdef ORCHESTELLA_QA_TURNIP_SHA256
#ifndef __ANDROID__
#error "The standalone Turnip QA loader is Android-only"
#endif
#include <vulkan/vk_icd.h>

static bool qa_origin(void *entry, const struct stat *identity) {
    Dl_info info;
    struct stat origin;
    return entry && dladdr(entry, &info) && info.dli_fname && !stat(info.dli_fname, &origin) &&
           identity->st_dev == origin.st_dev && identity->st_ino == origin.st_ino;
}

static bool qa_load_turnip(void) {
    static const char pin[] = ORCHESTELLA_QA_TURNIP_SHA256;
    _Static_assert(sizeof(pin) == 65, "Missing SHA-256 pin");
    char exe[1024], path[1024];
    struct stat identity;
    ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
    if (n <= 0 || n >= (ssize_t)sizeof(exe) - 1 ||
        getuid() != geteuid() || getuid() < 10000 || getuid() >= 20000) return false;
    exe[n] = 0;
    if (!qa_turnip_path(exe, path, sizeof(path)) || lstat(path, &identity) ||
        identity.st_uid != 1000 || !access(path, W_OK) || !qa_match_turnip(path, pin, &identity))
        return false;
    void *lib = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!lib) return false;
    void *entry = dlsym(lib, "vk_icdGetInstanceProcAddr");
    void *negotiate = dlsym(lib, "vk_icdNegotiateLoaderICDInterfaceVersion");
    uint32_t revision = CURRENT_LOADER_ICD_INTERFACE_VERSION;
    if (!qa_origin(entry, &identity) || !qa_origin(negotiate, &identity) ||
        ((PFN_vk_icdNegotiateLoaderICDInterfaceVersion)negotiate)(&revision) != VK_SUCCESS ||
        revision < 5 || revision > CURRENT_LOADER_ICD_INTERFACE_VERSION) {
        dlclose(lib);
        return false;
    }
    g_vk_lib = lib;
    g_vkGetInstanceProcAddr = (PFN_vkGetInstanceProcAddr)entry;
    fprintf(stderr, "uml_vk_host: isolated_icd=verified interface=%u sha256=%s\n", revision, pin);
    return true;
}
#endif
