#include "common/fs/path_util.h"
#include <openssl/evp.h>
#include <atomic>
#include <filesystem>
#include <fstream>
#include <jni.h>
#include <span>

namespace PjdvAutoPlay {
static std::atomic<int> evidence{0};
static constexpr size_t call=0x1af6a4, stub=0x9fad40;
static constexpr std::array<u8,4> original={0xd3,0x06,0x00,0x94};
static constexpr auto payload=std::to_array<u8>({
    0x60,0x03,0x00,0xb4,0x41,0x03,0x00,0xb4,0x29,0x17,0x00,0xb0,0x29,0x05,0x43,0xf9,
    0xe9,0x02,0x00,0xb4,0x3f,0x01,0x00,0x79,0x09,0x00,0x40,0x39,0x89,0x02,0x00,0x34,
    0x49,0x44,0x26,0xf0,0x29,0x21,0x1e,0x91,0x2a,0x01,0x40,0x39,0x0a,0x02,0x00,0x34,
    0x2a,0x05,0x40,0x39,0xca,0x01,0x00,0x35,0x2a,0x14,0x40,0xb9,0x5f,0x61,0x00,0x71,
    0x68,0x01,0x00,0x54,0x20,0x18,0x40,0xbd,0x0a,0x00,0x26,0x1e,0x4a,0x79,0x17,0x53,
    0x5f,0xfd,0x03,0x71,0xc0,0x00,0x00,0x54,0x08,0x20,0x20,0x1e,0x8c,0x00,0x00,0x54,
    0x3f,0x1c,0x00,0xb9,0x00,0x00,0x80,0x52,0xc0,0x03,0x5f,0xd6,0xa0,0x02,0x80,0x52,
    0xc0,0x03,0x5f,0xd6});

enum class Mode { Normal, Isolated, Invalid };
static Mode mode() {
    using namespace Common::FS;
    const auto& root=GetEdenPath(EdenPath::EdenDir);
    if (root.parent_path().filename()!="EdenM39AutoPlay") return Mode::Normal;
    std::error_code ec;
    if (root!=std::filesystem::canonical(root,ec) || ec ||
        GetEdenPath(EdenPath::SaveDir)!=root/"nand" || GetEdenPath(EdenPath::NANDDir)!=root/"nand" ||
        GetEdenPath(EdenPath::LoadDir)!=root/"load" ||
        !std::filesystem::is_regular_file(std::filesystem::symlink_status(root/".pjdv-autoplay-v1",ec)) || ec)
        return Mode::Invalid;
    return Mode::Isolated;
}
static bool deny() {
    evidence.store(-1);
    LOG_ERROR(Loader,"PJDV AutoPlay: incompatible guest image or non-isolated mount; launch stopped");
    return false;
}
static bool before(const Loader::NSOHeader& header,std::span<const u8> image) {
    const auto m=mode();
    if (m==Mode::Normal) return true;
    if (m!=Mode::Isolated || Common::HexToString(header.build_id)!="179265BD41F7781DAC979E77702011241B442BA1000000000000000000000000" ||
        image.size()<0xc9d000+0x4a6d8 ||
        !std::equal(original.begin(),original.end(),image.begin()+call) ||
        !std::all_of(image.begin()+stub,image.begin()+0x9fb000,[](u8 v){ return v==0; })) return deny();
    constexpr size_t offsets[]={0,0x9fb000,0xc9d000}, sizes[]={stub,0x2a1cf8,0x4a6d8};
    constexpr const char* sha[]={
        "231f6cddab86b34e62fd3ebf4481ec918fd594c5de77c64e42712c9ac906c5d9",
        "3d0e02dd3de16dc8e175a6140c557ee0c2edeae33ab48452b46657856d590a20",
        "deac2a85b1d3c121ff779f8d73157f2f48636ca17e9c725071e01add133b2935"};
    for(size_t i=0;i<3;++i) {
        std::array<u8,32> hash{}; unsigned int bytes=0;
        if (header.segments[i].location!=offsets[i] || header.segments[i].size!=sizes[i] ||
            EVP_Digest(image.data()+offsets[i],sizes[i],hash.data(),&bytes,EVP_sha256(),nullptr)!=1 ||
            bytes!=hash.size() || Common::HexToString(hash,false)!=sha[i]) return deny();
    }
    return true;
}
// The upstream general IPS routine copies the whole image including >1 GiB of BSS.
// This single authenticated IPS32 contains two fixed, bounded records. Copy their
// actual bytes to the pre-relocation guest image without materializing a second BSS.
static bool apply(std::span<u8> image) {
    using namespace Common::FS;
    const auto path=GetEdenPath(EdenPath::LoadDir)/"0100F3100DA46000"/"M39 Diagnostic AutoPlay"/"exefs"/
                    "179265BD41F7781DAC979E77702011241B442BA1.ips";
    std::error_code ec;
    if (!std::filesystem::is_regular_file(std::filesystem::symlink_status(path,ec)) || ec ||
        std::filesystem::file_size(path,ec)!=141 || ec || path!=std::filesystem::canonical(path,ec) || ec) return deny();
    std::array<u8,141> file{}; std::ifstream in(path,std::ios::binary);
    std::array<u8,32> hash{}; unsigned int bytes=0;
    if (!in.read(reinterpret_cast<char*>(file.data()),file.size()) ||
        EVP_Digest(file.data(),file.size(),hash.data(),&bytes,EVP_sha256(),nullptr)!=1 || bytes!=hash.size() ||
        Common::HexToString(hash,false)!="1d1382e1ffe9e316726a200988b01318a6ea4881b9079358dc44f6b900ce9e04" ||
        image.size()<stub+payload.size()) return deny();
    std::memcpy(image.data()+call,file.data()+11,4);
    std::memcpy(image.data()+stub,file.data()+21,payload.size());
    return true;
}
static bool after(std::span<const u8> image,bool finalLoad) {
    const auto m=mode();
    const uint32_t expected=0x94000000u+uint32_t((stub-call)/4);
    uint32_t branch=0;
    if (image.size()>=call+4) std::memcpy(&branch,image.data()+call,4);
    const bool helper=image.size()>=stub+payload.size() &&
        std::equal(payload.begin(),payload.end(),image.begin()+stub);
    if(m==Mode::Normal) return !helper || deny(); // Refuse our own helper in a real player's profile.
    if(m!=Mode::Isolated || !helper || branch!=expected) return deny();
    if(finalLoad) {
        evidence.store(1);
        LOG_INFO(Loader,"PJDV AutoPlay: verified JP 1.0.9 judgement hook in isolated runtime");
    }
    return true;
}
}
extern "C" JNIEXPORT jint JNICALL Java_org_pjdv_android_M39AutoPlayLaunch_coreEvidence(JNIEnv*,jclass) {
    return PjdvAutoPlay::evidence.load();
}
