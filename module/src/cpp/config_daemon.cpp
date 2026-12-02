#include "config_socket.h"
#include "json.hpp"
#include "runtime_status.h"
#include "runtime_retry.h"
#include <sodium.h>
#include <sys/file.h>
#include <poll.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <fstream>
#include <sstream>
#include <iostream>
#include <array>
#include <vector>
#include <map>
#include <memory>
#include <ctime>
#include <chrono>
#include <algorithm>
#include <sys/wait.h>
#include <signal.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <linux/capability.h>
#include <grp.h>
#include <dirent.h>

using json = nlohmann::json;
#ifdef FP_CONFIG_TEST
static const std::string root = "/data/local/tmp/fp-config-regression";
#else
static const std::string root = "/data/adb/fingerprintpay";
#endif
#include "payment_apps.h"
static std::array<unsigned char, 32> public_key{}, private_key{};
static std::string hex(const unsigned char* p, size_t n) { std::string out(n * 2 + 1, '\0'); sodium_bin2hex(&out[0], out.size(), p, n); out.resize(n * 2); return out; }
static std::vector<unsigned char> unhex(const std::string& value) {
    if (value.size() % 2 || value.size() > 8192) throw std::runtime_error("Invalid encrypted value");
    std::vector<unsigned char> result(value.size() / 2); size_t size = 0;
    if (sodium_hex2bin(result.data(), result.size(), value.data(), value.size(), nullptr, &size, nullptr) || size != result.size()) throw std::runtime_error("Invalid encrypted value");
    return result;
}
static std::string read_file(const std::string& path) {
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) { if (errno == ENOENT) return ""; throw std::runtime_error("Cannot read configuration"); }
    struct stat st{};
    if (fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_size > 1024 * 1024) { close(fd); throw std::runtime_error("Invalid configuration file"); }
    std::string data(st.st_size, '\0'); size_t offset = 0;
    while (offset < data.size()) { ssize_t n = read(fd, &data[offset], data.size() - offset); if (n < 0 && errno == EINTR) continue; if (n <= 0) { close(fd); throw std::runtime_error("Truncated configuration"); } offset += n; }
    close(fd); return data;
}
static void init_keys() { crypto_box_keypair(public_key.data(), private_key.data()); }
static uint64_t monotonic_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
}
struct Worker { pid_t pid = -1; uint64_t started = 0; fp::RestartBackoff retry; };
static bool worker_alive(Worker& worker, uint64_t now) {
    if (worker.pid <= 0) return false;
    if (waitpid(worker.pid, nullptr, WNOHANG) != 0) { worker.pid = -1; return false; }
    if (now - worker.started >= 60000) worker.retry.reset();
    return true;
}
static std::map<int, Worker> workers;
static std::map<std::string, uint64_t> consumed;
static const std::string module = "/data/adb/modules/zygisk-module-xfingerprint-pay-all";

static void prepare_worker(int user) {
    const std::string base = "/data/misc/fingerprintpay", directory = base + "/" + std::to_string(user);
    if (mkdir(base.c_str(), 0711) && errno != EEXIST) throw std::runtime_error("Runtime directory unavailable");
    struct stat st{};
    if (lstat(base.c_str(), &st) || !S_ISDIR(st.st_mode) || st.st_uid != 0 || (st.st_mode & 0022))
        throw std::runtime_error("Untrusted runtime directory");
    uid_t uid = user * 100000 + 1000;
    bool fresh = !mkdir(directory.c_str(), 0700);
    if (!fresh && errno != EEXIST) throw std::runtime_error("User runtime directory unavailable");
    if (lstat(directory.c_str(), &st) || !S_ISDIR(st.st_mode)) throw std::runtime_error("Wrong runtime owner");
    if (!fresh && st.st_uid != uid) {
        if (st.st_uid != 0) throw std::runtime_error("Wrong runtime owner");
        DIR* entries = opendir(directory.c_str());
        if (!entries) throw std::runtime_error("Cannot inspect runtime directory");
        bool empty = true;
        while (dirent* item = readdir(entries)) if (strcmp(item->d_name, ".") && strcmp(item->d_name, "..")) { empty = false; break; }
        closedir(entries);
        if (!empty) throw std::runtime_error("Unrecognized partial runtime directory");
        fresh = true;
    }
    if (chown(directory.c_str(), uid, uid) || chmod(directory.c_str(), 0700)) throw std::runtime_error("Runtime owner unavailable");

}

static pid_t start_worker(int user) {
    if (user < 0 || user > 21474 || (!workers.count(user) && workers.size() >= 8)) throw std::runtime_error("Runtime user limit");
    auto& worker = workers[user];
    uint64_t now = monotonic_ms();
    if (worker_alive(worker, now)) return worker.pid;
    if (!worker.retry.ready(now)) throw std::runtime_error("Runtime restart cooling down");
    worker.retry.attempt(now);
    prepare_worker(user);
    std::string jar = "/data/misc/fingerprintpay/worker.jar", directory = "/data/misc/fingerprintpay/" + std::to_string(user);
    struct stat st{};
    if (lstat(jar.c_str(), &st) || !S_ISREG(st.st_mode) || st.st_uid != 0 || (st.st_mode & 0022))
        throw std::runtime_error("Untrusted runtime code");
    int code = open(jar.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (code < 0) throw std::runtime_error("Runtime code unavailable");
    crypto_hash_sha256_state hash; crypto_hash_sha256_init(&hash);
    std::array<unsigned char, 16384> chunk{}; ssize_t bytes; size_t total = 0;
    while ((bytes = read(code, chunk.data(), chunk.size())) > 0 && (total += bytes) <= 32 * 1024 * 1024)
        crypto_hash_sha256_update(&hash, chunk.data(), bytes);
    close(code); std::array<unsigned char, 32> digest{}; crypto_hash_sha256_final(&hash, digest.data());
    if (bytes != 0 || hex(digest.data(), digest.size()) != FP_WORKER_SHA256) throw std::runtime_error("Runtime code hash mismatch");
    pid_t supervisor = getpid();
    pid_t child = fork();
    if (child < 0) throw std::runtime_error("Cannot start runtime");
    if (child == 0) {
        uid_t uid = user * 100000 + 1000;
        if (setgroups(0, nullptr) || setgid(uid) || setuid(uid)) _exit(126);
        __user_cap_header_struct header{_LINUX_CAPABILITY_VERSION_3, 0}; __user_cap_data_struct caps[2]{};
        if (syscall(SYS_capset, &header, caps) || prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0)) _exit(126);
        if (prctl(PR_SET_PDEATHSIG, SIGTERM) || getppid() != supervisor) _exit(126);
        setenv("CLASSPATH", jar.c_str(), 1);
        execl("/system/bin/app_process", "app_process", "/system/bin", "--nice-name=FingerprintPay-runtime",
                "com.surcumference.fingerprint.runtime.worker.RuntimeWorkerMain", directory.c_str(), nullptr);
        _exit(127);
    }
    worker.pid = child; worker.started = now; return child;
}

static json worker_request(int user, const json& request) {
    pid_t pid = start_worker(user);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) throw std::runtime_error("Runtime channel unavailable");
    struct Close { int fd; ~Close() { close(fd); } } close_fd{fd};
    timeval timeout{5, 0}; setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)); setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
    std::string name = "fingerprintpay.worker.v1." + std::to_string(user);
    sockaddr_un address{}; address.sun_family = AF_UNIX; memcpy(address.sun_path + 1, name.data(), name.size());
    bool connected = false;
    for (int attempt = 0; attempt < 20; ++attempt) {
        if (!connect(fd, reinterpret_cast<sockaddr*>(&address), offsetof(sockaddr_un, sun_path) + 1 + name.size())) { connected = true; break; }
        if (errno != ECONNREFUSED && errno != ENOENT) break;
        usleep(100000);
    }
    ucred peer{}; socklen_t size = sizeof(peer);
    if (!connected || getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) || peer.uid != uid_t(user * 100000 + 1000) || peer.pid != pid)
        throw std::runtime_error("Runtime peer mismatch");
    std::string data = request.dump();
    struct Wipe { std::string& data; ~Wipe() { if (!data.empty()) sodium_memzero(&data[0], data.size()); } } wipe{data};
    if (!fp::frame(fd, data, true)) throw std::runtime_error("Runtime request timed out");
    sodium_memzero(&data[0], data.size()); data.clear();
    if (!fp::frame(fd, data, false)) throw std::runtime_error("Runtime request timed out");
    return json::parse(data);
}

static json handle(json request, uid_t uid, pid_t pid) {
    std::string op = request.at("op"); int user = request.at("user");
    if (op == "runtimeStart" || op == "runtimeStop") {
        std::ifstream process("/proc/" + std::to_string(pid) + "/cmdline"); std::string name; std::getline(process, name, '\0');
        if (uid != 1000 || name != "system_server") throw std::runtime_error("System bridge required");
        if (user < 0 || user > 21474) throw std::runtime_error("Invalid runtime user");
        if (op == "runtimeStop") {
            auto worker = workers.find(user);
            if (worker != workers.end()) {
                if (worker->second.pid > 0 && waitpid(worker->second.pid, nullptr, WNOHANG) == 0)
                    kill(worker->second.pid, SIGTERM);
                workers.erase(worker);
            }
            return {{"ok", true}};
        }
        pid_t worker = start_worker(user); return {{"ok", true}, {"pid", worker}};
    }
    if (uid != 0) throw std::runtime_error("Management access required");
    std::string pkg = request.at("package");
    if (std::find(packages.begin(), packages.end(), pkg) == packages.end() || user < 0 || user > 21474)
        throw std::runtime_error("Unknown application or user");
    if (op == "publicKey") return {{"ok", true}, {"publicKey", hex(public_key.data(), public_key.size())}};
    if (op == "password" && request.contains("sealed")) {
        auto sealed = unhex(request.at("sealed"));
        if (sealed.size() <= crypto_box_SEALBYTES) throw std::runtime_error("Invalid enrollment envelope");
        std::vector<unsigned char> plain(sealed.size() - crypto_box_SEALBYTES);
        struct Wipe { std::vector<unsigned char>& value; ~Wipe() { sodium_memzero(value.data(), value.size()); } } wipe{plain};
        if (crypto_box_seal_open(plain.data(), sealed.data(), sealed.size(), public_key.data(), private_key.data()))
            throw std::runtime_error("Enrollment envelope expired");
        auto envelope = json::parse(plain.begin(), plain.end());
        if (envelope.at("user") != user || envelope.at("package") != pkg || envelope.at("credentialVersion") != request.at("credentialVersion"))
            throw std::runtime_error("Enrollment target changed");
        if (envelope.value("targets", json()) != request.value("targets", json()))
            throw std::runtime_error("Enrollment scope changed");
        timespec now{}; clock_gettime(CLOCK_REALTIME, &now);
        uint64_t current = uint64_t(now.tv_sec) * 1000 + now.tv_nsec / 1000000;
        uint64_t expires = envelope.at("expires"); std::string transaction = envelope.at("transaction");
        for (auto item = consumed.begin(); item != consumed.end();) {
            if (item->second <= current) item = consumed.erase(item); else ++item;
        }
        if (expires <= current || expires - current > 120000 || transaction.size() != 32
                || transaction.find_first_not_of("0123456789abcdef") != std::string::npos
                || consumed.count(transaction) || consumed.size() >= 64) throw std::runtime_error("Enrollment envelope consumed or expired");
        consumed[transaction] = expires;
        request["password"] = envelope.at("password"); request["transaction"] = envelope.at("transaction"); request.erase("sealed");
        auto& password = envelope["password"].get_ref<std::string&>(); sodium_memzero(&password[0], password.size());
    } else if (op == "password" && !request.value("password", "").empty()) throw std::runtime_error("Encrypted enrollment required");
    struct WipePassword { json& request; ~WipePassword() {
        if (request.contains("password") && request["password"].is_string()) {
            auto& value = request["password"].get_ref<std::string&>(); if (!value.empty()) sodium_memzero(&value[0], value.size());
        }
    } } wipe{request};
    if (user != 0) {
        start_worker(user);
        auto connected = worker_request(0, {{"op", "connectUser"}, {"user", user}});
        if (!connected.value("ok", false)) return connected;
    }
    return worker_request(user, request);
}
int main(int argc, char** argv) {
    if (getuid() != 0) { std::cerr << "FP_CONFIG_ERROR:ROOT_REQUIRED" << std::endl; return 1; }
    if (sodium_init() < 0) return 1;
    try {
        if (argc == 3 && std::string(argv[1]) == "webui-files") {
            auto manifest = json::parse(read_file(argv[2]));
            const auto& files = manifest.at("files");
            if (manifest.at("schema") != 1 || manifest.at("target") != "ES5"
                    || !files.is_object() || files.empty() || files.size() > 256)
                throw std::runtime_error("Invalid WebUI manifest");
            std::string names;
            for (auto it = files.begin(); it != files.end(); ++it) {
                const auto& name = it.key();
                if (name.empty() || name.size() > 256 || name.front() == '/' || name.back() == '/' || name.back() == '.'
                        || name == "manifest.json" || name.find("..") != std::string::npos
                        || name.find("//") != std::string::npos || name.find("./") != std::string::npos
                        || !std::all_of(name.begin(), name.end(), [](unsigned char c) {
                            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                                    || c == '/' || c == '.' || c == '_' || c == '-';
                        })) throw std::runtime_error("Invalid WebUI path");
                names += name + '\n';
            }
            std::cout << names;
            return 0;
        }
        if (argc == 2 && std::string(argv[1]) == "rezygisk-status") {
            std::cout << fp::rezygisk_status(read_file("/data/adb/rezygisk/state.json")) << std::endl;
            return 0;
        }
        if (argc == 3 && std::string(argv[1]) == "request") {
            std::string encoded(argv[2]); if (encoded.size() > 90000) return 1;
            std::vector<unsigned char> bytes(encoded.size()); size_t length;
            if (sodium_base642bin(bytes.data(), bytes.size(), encoded.data(), encoded.size(), nullptr, &length, nullptr, sodium_base64_VARIANT_ORIGINAL)) return 1;
            int error = 0;
            std::string response = fp::request(std::string(reinterpret_cast<char*>(bytes.data()), length), &error);
            if (response.empty()) { std::cerr << "FP_CONFIG_ERROR:CONNECT:" << error << std::endl; return 1; }
            std::cout << response << std::endl; return 0;
        }
        if (argc != 2 || std::string(argv[1]) != "serve") return 1;
        umask(0077); if (mkdir(root.c_str(), 0700) && errno != EEXIST) return 1;
        int lock = open((root + "/lock").c_str(), O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
        if (lock < 0 || flock(lock, LOCK_EX | LOCK_NB)) return 0;
        init_keys();
        int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        sockaddr_un address{}; address.sun_family = AF_UNIX; memcpy(address.sun_path + 1, fp::socket_name, strlen(fp::socket_name));
        if (bind(server, reinterpret_cast<sockaddr*>(&address), offsetof(sockaddr_un, sun_path) + 1 + strlen(fp::socket_name)) || listen(server, 16)) return 1;
        struct sigaction children{}; children.sa_handler = SIG_DFL; children.sa_flags = SA_NOCLDWAIT;
        if (sigaction(SIGCHLD, &children, nullptr)) return 1;
        try { start_worker(0); } catch (const std::exception&) { }
        for (;;) {
            for (auto& entry : workers) worker_alive(entry.second, monotonic_ms());
            pollfd waiting{server, POLLIN, 0}; int ready = poll(&waiting, 1, 1000);
            if (ready <= 0) { if (ready < 0 && errno != EINTR) return 1; continue; }
            int client = accept4(server, nullptr, nullptr, SOCK_CLOEXEC); if (client < 0) { if (errno == EINTR) continue; return 1; }
            timeval timeout{1, 500000}; setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)); setsockopt(client, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
            ucred peer{}; socklen_t size = sizeof(peer); std::string data;
            bool trusted = !getsockopt(client, SOL_SOCKET, SO_PEERCRED, &peer, &size);
            if (trusted) trusted = peer.uid == 0 || peer.uid == 1000;
            if (trusted && fp::frame(client, data, false)) {
                try {
                    json request = json::parse(data);
                    data = handle(request, peer.uid, peer.pid).dump();
                } catch (const std::exception&) {
                    data = json{{"ok", false}, {"error", "Independent runtime unavailable"}}.dump();
                }
                fp::frame(client, data, true);
                sodium_memzero(&data[0], data.size());
            }
            close(client);
        }
    } catch (const std::exception&) { std::cerr << "Configuration service unavailable" << std::endl; return 1; }
}
