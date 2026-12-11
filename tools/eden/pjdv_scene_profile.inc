// Android signed-byte-match overlay for M39's read-only handheld scene profiles.
#include <android/log.h>
#include <openssl/sha.h>
#include "common/pjdv_display_policy.h"
#include "core/file_sys/vfs/vfs_vector.h"
namespace PjdvScene {
constexpr uint64_t Base = 0x0100f3100da46000ULL;
struct Profile {
    uint64_t title;
    const char* path;
    size_t size;
    const char* sha;
    size_t row;
    bool insert;
};
constexpr Profile profiles[] = {
#include "core/file_sys/pjdv_stock_adp.inc"
};
bool requested(uint64_t title) {
    return PjdvDisplay::height.load() != 0 &&
           (title == Base || (title > Base + 0x1000 && title < Base + 0x1800));
}
bool verified(const Profile& profile, const std::vector<u8>& bytes) {
    if (bytes.size() != profile.size) return false;
    std::array<u8, SHA256_DIGEST_LENGTH> digest;
    SHA256(bytes.data(), bytes.size(), digest.data());
    static constexpr char hex[] = "0123456789abcdef";
    for (size_t i = 0; i < digest.size(); ++i) {
        if (profile.sha[i * 2] != hex[digest[i] >> 4] ||
            profile.sha[i * 2 + 1] != hex[digest[i] & 15]) return false;
    }
    return true;
}
// The tooling validated every record against the stock iOS converter before pinning its digest.
void setScale(std::vector<u8>& bytes, const Profile& profile) {
    constexpr size_t header = 24, stride = 32;
    const size_t offset = header + profile.row * stride;
    if (profile.insert) {
        std::array<u8, stride> cue;
        std::copy_n(bytes.data() + header, stride, cue.begin());
        bytes.insert(bytes.begin() + offset, cue.begin(), cue.end());
        const uint64_t recordCount = (bytes.size() - header) / stride;
        const uint64_t payload = bytes.size() - header;
        std::memcpy(bytes.data(), &recordCount, 8);
        std::memcpy(bytes.data() + 8, &payload, 8);
    }
    const uint32_t tag = 77, scale = 0x3f800000;
    std::memcpy(bytes.data() + offset + 20, &tag, 4);
    std::memcpy(bytes.data() + offset + 24, &scale, 4);
}
using Directory = std::shared_ptr<FileSys::VectorVfsDirectory>;
void add(Directory root, std::string_view path, std::vector<u8> bytes) {
    for (;;) {
        const auto slash = path.find('/');
        if (slash == path.npos) break;
        auto name = std::string(path.substr(0, slash));
        auto child = std::static_pointer_cast<FileSys::VectorVfsDirectory>(root->GetSubdirectory(name));
        if (!child) {
            child = std::make_shared<FileSys::VectorVfsDirectory>(std::vector<FileSys::VirtualFile>{},
                std::vector<FileSys::VirtualDir>{}, name);
            root->AddDirectory(child);
        }
        path.remove_prefix(slash + 1);
        root = std::move(child);
    }
    root->AddFile(std::make_shared<FileSys::VectorVfsFile>(std::move(bytes), std::string(path)));
}
FileSys::VirtualDir overlay(uint64_t title, const FileSys::VirtualDir& stock,
                            const std::vector<FileSys::VirtualDir>& mods) {
    auto root = std::make_shared<FileSys::VectorVfsDirectory>();
    unsigned changed = 0, overridden = 0;
    for (const auto& p : profiles) {
        if (p.title != title) continue;
        if (std::any_of(mods.begin(), mods.end(), [&](const auto& m) {
                return m && m->GetFileRelative(p.path) != nullptr; })) {
            ++overridden;
            continue;
        }
        auto file = stock->GetFileRelative(p.path);
        if (!file || file->GetSize() != p.size) continue;
        auto bytes = file->ReadAllBytes();
        if (!verified(p, bytes)) continue;
        setScale(bytes, p);
        add(root, p.path, std::move(bytes));
        ++changed;
    }
    __android_log_print(ANDROID_LOG_INFO, "PJDVDisplay",
                        "title=%016llx stock_adp_verified=%u mod_overrides=%u handheld_scale=1.0",
                        static_cast<unsigned long long>(title), changed, overridden);
    return changed ? root : nullptr;
}
}
