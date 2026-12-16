//
// PICO Panel Touch - Zygisk injector
//
// Injects payload/libpanelhook.so (installed as /system/lib64/libpanelhook.so)
// into com.picoxr.xrshell only. That process owns libxrshell.so, the native
// panel renderer: every SurfacePanel is created there via
// PanelManager::createPanelSurface(). The payload hooks that function and the
// per-frame XREngine::onFrame() so it can give our own panels an independent
// XRTransform and write arbitrary 6DoF poses.
//
// Nothing else is touched: system_server, zygote and every other app are left
// alone, and the payload is a no-op when libxrshell.so never appears.
#include <sys/types.h>

#include "zygisk.hpp"

#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <sys/system_properties.h>
#include <unistd.h>

#include <cstdio>
#include <cstring>

#define TAG "PT-zygisk"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static const char* kTarget = "com.picoxr.xrshell";
static const char* kPayload64 = "/system/lib64/libpanelhook.so";
static const char* kPayloadFallback = "/data/local/tmp/libpanelhook.so";

static void start_payload() {
    char enabled[PROP_VALUE_MAX] = {0};
    __system_property_get("persist.pt.enable", enabled);
    if (enabled[0] == '0') {
        LOGI("persist.pt.enable=0, injection skipped");
        return;
    }
    /* persist.pt.lib lets development builds hot-swap the payload without a
     * reboot (the /system bind mount pins the old inode). */
    char override[PROP_VALUE_MAX] = {0};
    const char* path = kPayload64;
    if (__system_property_get("persist.pt.lib", override) > 0 && override[0]) path = override;
    void* handle = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    if (!handle) {
        LOGE("dlopen %s: %s", path, dlerror());
        /* A dev override (persist.pt.lib) may point into /data/user or
         * /data/local/tmp, which can be unavailable / denied by SELinux when
         * xrshell starts early during boot. Always fall back to the module's
         * mounted /system payload before giving up. */
        if (strcmp(path, kPayload64) != 0) {
            handle = dlopen(kPayload64, RTLD_NOW | RTLD_GLOBAL);
            if (!handle) LOGE("dlopen %s: %s", kPayload64, dlerror());
        }
        if (!handle) {
            handle = dlopen(kPayloadFallback, RTLD_NOW | RTLD_GLOBAL);
            if (!handle) {
                LOGE("dlopen %s: %s", kPayloadFallback, dlerror());
                return;
            }
        }
    }
    typedef void (*entry_t)(void);
    entry_t entry = (entry_t)dlsym(handle, "panelhook_main");
    if (!entry) {
        LOGE("panelhook_main missing");
        return;
    }
    entry();
    LOGI("payload started");
}

class PanelTouchModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api* api, JNIEnv* env) override {
        api_ = api;
        env_ = env;
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs* args) override {
        // Run in the child: preAppSpecialize executes in zygote and its state
        // can belong to a different process when apps start concurrently.
        if (!args || !args->nice_name) return;
        const char* name = env_->GetStringUTFChars(args->nice_name, nullptr);
        if (!name) return;
        bool target = strcmp(name, kTarget) == 0;
        char proc[128];
        snprintf(proc, sizeof proc, "%s", name);
        env_->ReleaseStringUTFChars(args->nice_name, name);
        if (!target) return;

        LOGI("postAppSpecialize: injecting into %s (uid=%d)", proc, (int)args->uid);
        start_payload();
    }

private:
    zygisk::Api* api_ = nullptr;
    JNIEnv* env_ = nullptr;
};

REGISTER_ZYGISK_MODULE(PanelTouchModule)
