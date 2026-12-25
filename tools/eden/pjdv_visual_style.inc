// A per-boot, read-only Program RomFS layer. Never modify the user's base or Mod files.
#include "core/file_sys/pjdv_style_args.h"
#include "core/file_sys/pjdv_style_session.h"
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include <openssl/evp.h>

namespace PjdvStyle {
constexpr std::string_view Stage = "rom_switch/rom/objset/stgpv266.farc";
constexpr size_t HdSize = 68715936;
constexpr auto HdHash = "818eeab2597aadd2b5e6c89e6ff35786019559f0118833176529fb389f311dae";
constexpr auto StockHash = "f689b22156c9a5de768995c2f20b037b22fa311a35e66a80f93598a07c2aa75b";
Session session;
// A pending mount is never reported as a failure. Finish once, including early exits
// (empty layer list, malformed RomFS or failure to pack the final directory).
struct MountReport {
    const Selection& request;
    Result result{Result::Failed};
    ~MountReport() {
        if (!session.publish(request, result)) return;
        __android_log_print(ANDROID_LOG_INFO, "PJDVStyle", "mount request=%d result=%d",
                            request.mode, static_cast<int>(result));
    }
};
Selection current() { return session.current(); }
// First read is logged separately from construction so QA can distinguish mount from use.
class MaterialArgs final : public FileSys::VectorVfsFile {
    mutable std::atomic<bool> seen{false};
public:
    explicit MaterialArgs(std::vector<u8> bytes) : VectorVfsFile(std::move(bytes), "args.txt") {}
    size_t Read(u8* dst, size_t count, size_t offset) const override {
        const auto n = VectorVfsFile::Read(dst, count, offset);
        if (n && !seen.exchange(true))
            __android_log_print(ANDROID_LOG_INFO, "PJDVStyle", "material arguments read");
        return n;
    }
};

// Keep one read-only descriptor for the lifetime of the mount. An atomic replacement
// or removal by the launcher cannot change the bytes underneath the current session.
class StageFile final : public FileSys::VfsFile {
    const int fd;
    mutable std::atomic<bool> awaitingRead{false};
public:
    void verified() { awaitingRead.store(true); }
    explicit StageFile(const char* path) : fd(::open(path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC)) {}
    ~StageFile() override { if (fd >= 0) ::close(fd); }
    StageFile(const StageFile&) = delete;
    StageFile& operator=(const StageFile&) = delete;
    std::string GetName() const override { return "stgpv266.farc"; }
    size_t GetSize() const override { return HdSize; }
    FileSys::VirtualDir GetContainingDirectory() const override { return {}; }
    bool IsReadable() const override {
        struct stat st{};
        return fd >= 0 && !::fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_size == HdSize;
    }
    bool IsWritable() const override { return false; }
    bool Rename(std::string_view) override { return false; }
    bool Resize(size_t) override { return false; }
    size_t Write(const u8*, size_t, size_t) override { return 0; }
    size_t Read(u8* dst, size_t count, size_t offset) const override {
        if (offset >= HdSize || fd < 0) return 0;
        count = std::min(count, HdSize - offset);
        size_t got{};
        while (got < count) {
            const auto n = ::pread(fd, dst + got, count - got, offset + got);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) break;
            got += static_cast<size_t>(n);
        }
        if (got && awaitingRead.load() && awaitingRead.exchange(false))
            __android_log_print(ANDROID_LOG_INFO, "PJDVStyle", "verified stage 266 read");
        return got;
    }
};

bool matches(const FileSys::VirtualFile& file, size_t size, std::string_view expected) {
    if (!file || !file->IsReadable() || file->GetSize() != size) return false;
    std::unique_ptr<EVP_MD_CTX, decltype(&EVP_MD_CTX_free)> ctx(EVP_MD_CTX_new(), EVP_MD_CTX_free);
    if (!ctx || EVP_DigestInit_ex(ctx.get(), EVP_sha256(), nullptr) != 1) return false;
    std::vector<u8> block(256 * 1024);
    for (size_t offset = 0; offset < size;) {
        const auto n = std::min(size - offset, block.size());
        if (file->Read(block.data(), n, offset) != n || EVP_DigestUpdate(ctx.get(), block.data(), n) != 1)
            return false;
        offset += n;
    }
    std::array<unsigned char, EVP_MAX_MD_SIZE> digest;
    unsigned int len{};
    if (EVP_DigestFinal_ex(ctx.get(), digest.data(), &len) != 1 || len != 32) return false;
    constexpr std::string_view hex = "0123456789abcdef";
    for (size_t i = 0; i < len; ++i)
        if (expected[i*2] != hex[digest[i] >> 4] || expected[i*2+1] != hex[digest[i] & 15])
            return false;
    return true;
}

Result mount(const Selection& choice, const FileSys::VirtualDir& stock,
             std::vector<FileSys::VirtualDir>& layers) {
    auto args = stock->GetFileRelative("args.txt");
    for (const auto& mod : layers) {
        if (auto file = mod->GetFileRelative("args.txt")) { args = std::move(file); break; }
    }
    std::vector<u8> bytes;
    if (args) {
        const auto size = args->GetSize();
        if (!args->IsReadable() || size > MaxArgs) return Result::InvalidArgs;
        bytes = args->ReadBytes(size);
        if (bytes.size() != size || args->GetSize() != size) return Result::InvalidArgs;
    }
    if (!addMaterial(bytes)) return Result::InvalidArgs;
    auto root = std::make_shared<FileSys::VectorVfsDirectory>();
    root->AddFile(std::make_shared<MaterialArgs>(std::move(bytes)));
    // The higher priority synthetic args preserve the winning Mod. A stage Mod always wins.
    layers.insert(layers.begin(), root);
    if (choice.mode != 2) return Result::Material;
    for (const auto& dir : layers)
        if (dir->GetFileRelative(Stage)) return Result::ModStage;
    if (!matches(stock->GetFileRelative(Stage), 44492208, StockHash)) return Result::StockMismatch;
    auto file = std::make_shared<StageFile>(choice.path.c_str());
    if (!matches(file, HdSize, HdHash)) return Result::InvalidHD;
    for (const char* name : {"rom_switch", "rom", "objset"}) {
        auto sub = std::make_shared<FileSys::VectorVfsDirectory>(
            std::vector<FileSys::VirtualFile>{}, std::vector<FileSys::VirtualDir>{}, name);
        root->AddDirectory(sub);
        root = std::move(sub);
    }
    file->verified();
    root->AddFile(std::move(file));
    return Result::HD;
}
}

extern "C" JNIEXPORT void JNICALL Java_org_pjdv_android_VisualStyleBackend_configure(
    JNIEnv* env, jclass, jint mode, jstring archive) {
    auto path = mode == 2 && archive ? Common::Android::GetJString(env, archive) : std::string{};
    PjdvStyle::session.configure(mode, std::move(path));
}
extern "C" JNIEXPORT jint JNICALL Java_org_pjdv_android_VisualStyleBackend_status(JNIEnv*, jclass) {
    return static_cast<jint>(PjdvStyle::session.status());
}
