// Custom Vulkan driver loader via libadrenotools (BSD-2-Clause) + safe dlopen fallback.
// Supports:
//   TM_VK_DRIVER=auto    -> Auto-enables bundled Turnip only on Qualcomm Adreno 6xx
//                           (older proprietary Vulkan drivers), keeping Adreno 7xx/8xx
//                           and Mali/other GPUs on the System Vulkan driver.
//   TM_VK_DRIVER=turnip  -> Forces bundled Mesa Turnip (libvulkan_turnip.so) if present.
//   TM_VK_DRIVER=system  -> Forces Android System Vulkan driver.
//   TM_VK_DRIVER=custom  -> Loads user-imported driver from TM_VK_DRIVER_DIR + TM_VK_DRIVER_LIB
//                           (display name in TM_VK_DRIVER_NAME).
// Any load or adapter-probe failure falls back safely to System Vulkan without crashing.
#include <android/log.h>
#include <dlfcn.h>
#include <unistd.h>
#include <cctype>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#ifdef TM_ADRENOTOOLS
#include <adrenotools/driver.h>
#include <vulkan/vulkan.h>
#endif

extern "C" void dxvkAndroidSetInstanceProcAddr(void* entry);

static char g_vk_summary[384] = "Vulkan driver: System (default)";
extern "C" const char* tmGetVulkanDriverSummary(void) { return g_vk_summary; }

static void setSummary(const char* fmt, const char* a, const char* b = "", const char* c = "") {
    std::snprintf(g_vk_summary, sizeof(g_vk_summary), fmt, a ? a : "", b ? b : "", c ? c : "");
    __android_log_print(ANDROID_LOG_INFO, "TMRecomp", "%s", g_vk_summary);
}

#ifdef TM_ADRENOTOOLS
static bool probeVulkanDriverHasAdapter(void* gipaRaw, std::string* outName = nullptr) {
    auto gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(gipaRaw);
    if (!gipa) return false;
    auto createInst = reinterpret_cast<PFN_vkCreateInstance>(gipa(VK_NULL_HANDLE, "vkCreateInstance"));
    if (!createInst) return false;
    VkApplicationInfo app{};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.apiVersion = VK_API_VERSION_1_1;
    VkInstanceCreateInfo ici{};
    ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ici.pApplicationInfo = &app;
    VkInstance inst = VK_NULL_HANDLE;
    if (createInst(&ici, nullptr, &inst) != VK_SUCCESS || !inst) return false;
    auto enumDevs = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(gipa(inst, "vkEnumeratePhysicalDevices"));
    auto getProps = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(gipa(inst, "vkGetPhysicalDeviceProperties"));
    auto destroyInst = reinterpret_cast<PFN_vkDestroyInstance>(gipa(inst, "vkDestroyInstance"));
    uint32_t count = 0;
    bool ok = enumDevs && enumDevs(inst, &count, nullptr) == VK_SUCCESS && count > 0;
    if (ok && outName && getProps) {
        VkPhysicalDevice dev = VK_NULL_HANDLE;
        uint32_t one = 1;
        if (enumDevs(inst, &one, &dev) == VK_SUCCESS && dev != VK_NULL_HANDLE) {
            VkPhysicalDeviceProperties props{};
            getProps(dev, &props);
            *outName = props.deviceName;
        }
    }
    if (destroyInst) destroyInst(inst, nullptr);
    return ok;
}

static std::string readKgslModel() {
    FILE* fp = std::fopen("/sys/class/kgsl/kgsl-3d0/gpu_model", "r");
    if (!fp) return {};
    char buf[128]{};
    size_t n = std::fread(buf, 1, sizeof(buf) - 1, fp);
    std::fclose(fp);
    while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\r' || buf[n - 1] == ' ')) --n;
    return std::string(buf, n);
}

// SELinux-safe fallback: query the system libvulkan.so physical device name + vendorID.
static std::string querySystemVulkanGpu(uint32_t* outVendorId) {
    if (outVendorId) *outVendorId = 0;
    void* sysVk = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!sysVk) return {};
    auto gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(sysVk, "vkGetInstanceProcAddr"));
    std::string name;
    if (gipa) {
        auto createInst = reinterpret_cast<PFN_vkCreateInstance>(gipa(VK_NULL_HANDLE, "vkCreateInstance"));
        if (createInst) {
            VkApplicationInfo app{};
            app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
            app.apiVersion = VK_API_VERSION_1_1;
            VkInstanceCreateInfo ici{};
            ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
            ici.pApplicationInfo = &app;
            VkInstance inst = VK_NULL_HANDLE;
            if (createInst(&ici, nullptr, &inst) == VK_SUCCESS && inst) {
                auto enumDevs = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(gipa(inst, "vkEnumeratePhysicalDevices"));
                auto getProps = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(gipa(inst, "vkGetPhysicalDeviceProperties"));
                auto destroyInst = reinterpret_cast<PFN_vkDestroyInstance>(gipa(inst, "vkDestroyInstance"));
                uint32_t count = 1;
                VkPhysicalDevice dev = VK_NULL_HANDLE;
                if (enumDevs && getProps && enumDevs(inst, &count, &dev) == VK_SUCCESS && count > 0 && dev) {
                    VkPhysicalDeviceProperties props{};
                    getProps(dev, &props);
                    if (outVendorId) *outVendorId = props.vendorID;
                    name = props.deviceName;
                }
                if (destroyInst) destroyInst(inst, nullptr);
            }
        }
    }
    dlclose(sysVk);
    return name;
}

// Auto-Turnip for Trackmania Turbo (D3D11): enable only on Qualcomm Adreno 6xx where
// older proprietary Vulkan drivers lack D3D11 features; Adreno 7xx/8xx & Mali stay on System.
static bool isTurnipAutoGpu(const std::string& raw, uint32_t vendorId) {
    if (vendorId != 0 && vendorId != 0x5143) return false; // 0x5143 = Qualcomm
    std::string lower;
    lower.reserve(raw.size());
    for (char c : raw) lower.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(c))));
    size_t pos = lower.find("adreno");
    if (pos == std::string::npos) return false;
    pos += 6;
    while (pos < lower.size() && !std::isdigit(static_cast<unsigned char>(lower[pos]))) ++pos;
    if (pos >= lower.size()) return false;
    // Exclude Adreno 610 (Snapdragon 6s Gen 1 / 665 / 680): bundled Turnip v26 GMEM fails to start on a610 (#5).
    if (lower.compare(pos, 3, "610") == 0) return false;
    return lower[pos] == '6';
}
#endif

extern "C" void tmLoadCustomVulkanDriver(const char* tempDir) {
#ifdef TM_ADRENOTOOLS
    Dl_info dli{};
    if (!dladdr(reinterpret_cast<const void*>(&tmLoadCustomVulkanDriver), &dli) || !dli.dli_fname) return;
    std::string hooks(dli.dli_fname);
    auto slash = hooks.rfind('/');
    if (slash == std::string::npos) return;
    hooks.resize(slash + 1);

    std::string drvDir, drvLib, detectedGpu, customLabel;
    bool isCustom = false;
    const char* mode = std::getenv("TM_VK_DRIVER");
    if (!mode || !*mode) mode = "auto";
    const char* extDir = std::getenv("TM_VK_DRIVER_DIR");
    const char* extLib = std::getenv("TM_VK_DRIVER_LIB");
    const char* extName = std::getenv("TM_VK_DRIVER_NAME");

    if ((std::strcmp(mode, "custom") == 0) ||
        (extDir && *extDir && extLib && *extLib &&
         std::strcmp(mode, "system") != 0 && std::strcmp(mode, "turnip") != 0)) {
        if (!extDir || !*extDir || !extLib || !*extLib) {
            setSummary("Vulkan driver: System fallback (custom driver not configured)", "");
            return;
        }
        isCustom = true;
        drvDir = extDir;
        drvLib = extLib;
        customLabel = (extName && *extName) ? extName : extLib;
        std::string fullPath = drvDir;
        if (!fullPath.empty() && fullPath.back() != '/') fullPath += '/';
        fullPath += drvLib;
        if (access(fullPath.c_str(), R_OK) != 0) {
            setSummary("Vulkan driver: System fallback (custom driver missing: '%s')", fullPath.c_str());
            return;
        }
        detectedGpu = customLabel;
    } else if (std::strcmp(mode, "system") == 0) {
        setSummary("Vulkan driver: System (manually selected)", "");
        return;
    } else {
        std::string bundled = hooks + "libvulkan_turnip.so";
        if (access(bundled.c_str(), R_OK) != 0) {
            setSummary("Vulkan driver: System (no bundled Turnip)", "");
            return;
        }
        if (std::strcmp(mode, "turnip") == 0) {
            detectedGpu = "manual";
            drvDir = hooks;
            drvLib = "libvulkan_turnip.so";
        } else {
            uint32_t vendorId = 0;
            detectedGpu = readKgslModel();
            if (detectedGpu.empty()) {
                detectedGpu = querySystemVulkanGpu(&vendorId);
            }
            if (!isTurnipAutoGpu(detectedGpu, vendorId)) {
                setSummary("Vulkan driver: System (auto, gpu='%s')", detectedGpu.c_str());
                return;
            }
            __android_log_print(ANDROID_LOG_INFO, "TMRecomp",
                "Vulkan driver: auto-selecting bundled Mesa Turnip for '%s'", detectedGpu.c_str());
            drvDir = hooks;
            drvLib = "libvulkan_turnip.so";
        }
    }

    if (!drvDir.empty() && drvDir.back() != '/') drvDir += '/';
    std::string fullPath = drvDir + drvLib;
    void* h = adrenotools_open_libvulkan(RTLD_NOW, ADRENOTOOLS_DRIVER_CUSTOM,
        tempDir && *tempDir ? tempDir : nullptr, hooks.c_str(), drvDir.c_str(), drvLib.c_str(), nullptr, nullptr);
    if (!h && isCustom) {
        // Fallback to direct dlopen for non-Adrenotools/standard ICD .so drivers.
        h = dlopen(fullPath.c_str(), RTLD_NOW | RTLD_LOCAL);
    }
    if (h) {
        void* fn = dlsym(h, "vkGetInstanceProcAddr");
        std::string vkName;
        if (fn && probeVulkanDriverHasAdapter(fn, &vkName)) {
            dxvkAndroidSetInstanceProcAddr(fn);
            if (isCustom) {
                setSummary("Vulkan driver: Custom ('%s', vk='%s', path='%s')",
                    customLabel.c_str(), vkName.empty() ? drvLib.c_str() : vkName.c_str(), fullPath.c_str());
            } else {
                setSummary("Vulkan driver: Bundled Turnip ('%s', detected='%s', path='%s')",
                    vkName.empty() ? drvLib.c_str() : vkName.c_str(), detectedGpu.c_str(), fullPath.c_str());
            }
        } else {
            dlclose(h);
            setSummary("Vulkan driver: System fallback (%s 0 adapters, path='%s')",
                isCustom ? customLabel.c_str() : "Turnip", fullPath.c_str());
        }
    } else {
        setSummary("Vulkan driver: System fallback (%s load failed, path='%s')",
            isCustom ? customLabel.c_str() : "Turnip", fullPath.c_str());
    }
#else
    (void)tempDir;
#endif
}
