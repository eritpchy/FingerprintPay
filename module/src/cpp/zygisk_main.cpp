#include <sys/types.h>
#include "zygisk.hpp"
#include "memory_dex.h"
#include "log.h"
#include <vector>
#include <fcntl.h>
#include <unistd.h>
#include <sys/stat.h>
#include <cstring>

extern "C" const unsigned char fp_payload_start[], fp_payload_end[];

static bool claimBoot() {
    char boot[64]{}, previous[64]{};
    int fd = open("/proc/sys/kernel/random/boot_id", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t length = read(fd, boot, sizeof(boot)); close(fd);
    if (length != 37) return false;
    fd = open("/data/system/fingerprintpay-bridge-native.boot", O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0) return false;
    struct stat st{};
    bool valid = !fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_uid == 1000 && !(st.st_mode & 0077);
    ssize_t count = valid ? read(fd, previous, sizeof(previous)) : -1;
    bool claimed = valid && !(count == length && !memcmp(boot, previous, length))
            && lseek(fd, 0, SEEK_SET) == 0 && !ftruncate(fd, 0) && write(fd, boot, length) == length && !fsync(fd);
    close(fd); return claimed;
}

class ZygiskModule : public zygisk::ModuleBase {
    zygisk::Api* api = nullptr;
    JNIEnv* env = nullptr;
public:
    void onLoad(zygisk::Api* value, JNIEnv* jni) override { api = value; env = jni; }
    void preAppSpecialize(zygisk::AppSpecializeArgs*) override {
        api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
    }
    void postServerSpecialize(const zygisk::ServerSpecializeArgs*) override {
        if (!claimBoot()) return;
        if (env->PushLocalFrame(32) < 0) { env->ExceptionClear(); return; }
        do {
            std::vector<DexBytes> dex;
            if (!parseDexPayload(fp_payload_start, fp_payload_end - fp_payload_start, dex) || dex.size() != 1) break;
            jclass base = env->FindClass("java/lang/ClassLoader");
            if (!base || env->ExceptionCheck()) break;
            jmethodID system = env->GetStaticMethodID(base, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
            if (!system || env->ExceptionCheck()) break;
            jobject parent = env->CallStaticObjectMethod(base, system);
            if (!parent || env->ExceptionCheck()) break;
            jobject loader = memoryDexLoader(env, dex.data(), dex.size(), parent);
            if (!loader || env->ExceptionCheck()) break;
            jmethodID load = env->GetMethodID(base, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
            if (!load || env->ExceptionCheck()) break;
            auto bridge = static_cast<jclass>(env->CallObjectMethod(loader, load,
                    env->NewStringUTF("com.surcumference.fingerprint.runtime.bridge.SystemBootstrap")));
            if (!bridge || env->ExceptionCheck()) break;
            jmethodID start = env->GetStaticMethodID(bridge, "start", "(Ljava/lang/String;)V");
            if (!start || env->ExceptionCheck()) break;
            env->CallStaticVoidMethod(bridge, start, env->NewStringUTF("Zygisk"));
        } while (false);
        if (env->ExceptionCheck()) { env->ExceptionClear(); LOGE("System bridge initialization failed"); }
        env->PopLocalFrame(nullptr);
    }
};
REGISTER_ZYGISK_MODULE(ZygiskModule)
