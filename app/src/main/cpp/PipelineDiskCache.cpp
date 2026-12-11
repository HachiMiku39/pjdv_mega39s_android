#include "PipelineDiskCache.h"
#include <array>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <mutex>
#include <sys/stat.h>
#include <unistd.h>
#include <zlib.h>

namespace {
constexpr char magic[] = "PJDVPSO2";
constexpr size_t prefix = 20;
constexpr size_t maxIdentity = 512;
std::mutex diskLock;
// The Android host uses a single private directory for every session in the process.
uint64_t activeGeneration = 1;
std::string activeKey;

uint32_t read32(const uint8_t* data) {
    return uint32_t(data[0]) | uint32_t(data[1]) << 8 |
           uint32_t(data[2]) << 16 | uint32_t(data[3]) << 24;
}
void put32(uint8_t* data, uint32_t value) {
    for (unsigned i = 0; i < 4; ++i) data[i] = static_cast<uint8_t>(value >> (i * 8));
}
bool transfer(int fd, uint8_t* data, size_t length) {
    while (length) {
        auto n = read(fd, data, length);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        data += n;
        length -= size_t(n);
    }
    return true;
}
bool append(int fd, const void* data, size_t length) {
    auto p = static_cast<const uint8_t*>(data);
    while (length) {
        auto n = write(fd,p,length);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        p += n;
        length -= size_t(n);
    }
    return true;
}
struct File {
    int fd;
    ~File() { if (fd >= 0) close(fd); }
};
}
PipelineDiskCache::PipelineDiskCache(std::string dir) :
    directory(std::move(dir)), path(directory + "/pjdv-vulkan-v2.bin") {}

bool PipelineDiskCache::validHeader(const std::vector<uint8_t>& bytes, const VkPhysicalDeviceProperties& gpu) {
    // VkPipelineCacheHeaderVersionOne is a little-endian sequence, independent of host alignment.
    return bytes.size() >= 32 && bytes.size() <= maxBlob && read32(bytes.data()) == 32 &&
        read32(bytes.data() + 4) == VK_PIPELINE_CACHE_HEADER_VERSION_ONE &&
        read32(bytes.data() + 8) == gpu.vendorID && read32(bytes.data() + 12) == gpu.deviceID &&
        std::memcmp(bytes.data() + 16, gpu.pipelineCacheUUID, VK_UUID_SIZE) == 0;
}

std::vector<uint8_t> PipelineDiskCache::load(const std::string& name,
        const VkPhysicalDeviceProperties& gpu, std::string& state) {
    std::lock_guard guard(diskLock);
    identity = name;
    auto newKey = path + "|" + name;
    if (newKey != activeKey) { activeKey = newKey; ++activeGeneration; }
    generation = activeGeneration;
    if (directory.empty() || name.empty() || name.size() > maxIdentity) {
        state = "unavailable";
        return {};
    }
    File file{open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW)};
    if (file.fd < 0) { state = errno == ENOENT ? "cold" : "unavailable"; return {}; }
    struct stat st{};
    std::array<uint8_t, prefix> hdr{};
    state = "corrupt";
    if (fstat(file.fd, &st) || !S_ISREG(st.st_mode) || st.st_size < off_t(prefix) ||
        st.st_size > off_t(prefix + maxIdentity + maxBlob) || !transfer(file.fd, hdr.data(), hdr.size()) ||
        std::memcmp(hdr.data(), magic, 8) != 0) return {};
    auto keySize = read32(&hdr[8]), blobSize = read32(&hdr[12]), checksum = read32(&hdr[16]);
    if (keySize == 0 || keySize > maxIdentity || blobSize < 32 || blobSize > maxBlob ||
        st.st_size != off_t(prefix + keySize + blobSize)) return {};
    std::string key(keySize, '\0');
    if (!transfer(file.fd, reinterpret_cast<uint8_t*>(key.data()), keySize)) return {};
    if (key != identity) { state = "mismatch"; return {}; }
    std::vector<uint8_t> blob(blobSize);
    if (!transfer(file.fd, blob.data(), blobSize) || crc32(0, blob.data(), blobSize) != checksum ||
        !validHeader(blob, gpu)) return {};
    state = "restored";
    return blob;
}

bool PipelineDiskCache::save(const std::vector<uint8_t>& blob, const VkPhysicalDeviceProperties& gpu) {
    std::lock_guard guard(diskLock);
    if (generation != activeGeneration || directory.empty() || identity.empty() ||
        identity.size() > maxIdentity || !validHeader(blob, gpu)) return false;
    std::string tmp = path + ".XXXXXX";
    File file{mkstemp(tmp.data())};
    if (file.fd < 0) return false;
    std::array<uint8_t, prefix> hdr{};
    std::memcpy(hdr.data(), magic, 8);
    put32(&hdr[8], identity.size());
    put32(&hdr[12], blob.size());
    put32(&hdr[16], crc32(0, blob.data(), blob.size()));
    bool success = append(file.fd, hdr.data(), hdr.size()) &&
        append(file.fd, identity.data(), identity.size()) && append(file.fd, blob.data(), blob.size()) &&
        fsync(file.fd) == 0 && rename(tmp.c_str(), path.c_str()) == 0;
    if (!success) unlink(tmp.c_str());
    return success;
}

bool PipelineDiskCache::clear() {
    std::lock_guard guard(diskLock);
    ++activeGeneration;
    activeKey.clear();
    generation = 0;
    return !directory.empty() && (unlink(path.c_str()) == 0 || errno == ENOENT);
}
