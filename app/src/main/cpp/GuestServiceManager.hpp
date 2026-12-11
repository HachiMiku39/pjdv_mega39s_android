#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <string>
#include <vector>
#include "GuestLogPacket.hpp"
#include "GuestEvents.hpp"
#include "GuestTransferMemory.hpp"
#include "GuestNvIoctl.hpp"
#include "GuestNvChannel.hpp"
#include "GuestAutoBuffers.hpp"
#include "GuestViLayer.hpp"
#include "GuestFsStorage.hpp"
#include "GuestSaveStore.hpp"
#include "GuestRomDirectory.hpp"
#include "GuestHidMemory.hpp"

namespace pjdv {

enum class SmStatus { Replied, ServiceUnavailable, UnsupportedRequest, InvalidMessage, InvalidHandle, SessionClosed };
constexpr uint32_t kSmSessionClosed = 1u | (123u << 9);

struct SmReply {
    SmStatus status;
    uint32_t command = std::numeric_limits<uint32_t>::max();
    std::array<char, 9> service{};
};

// One instance per isolated guest CPU session. No host handles, IPC or process IDs
// enter the guest. Only its bootstrap thread may call this instance.
// Wire formats: switchbrew/libnx nx/include/switch/sf/{hipc,cmif,tipc}.h and
// nx/source/services/sm.c. The TLS command buffer occupies its first 256 bytes.
class GuestServiceManager {
public:
    using Buffer = std::array<uint8_t, 256>;
    GuestServiceManager() {
        viLayer.retainBuffer=[this](const GuestViLayer::Buffer& buffer) {
            if (buffer.mapId && buffer.mapHandle && buffer.mapId!=buffer.mapHandle) return GuestNvIoctl::BufferRef{};
            return ioctls.retainBuffer(buffer.mapHandle?buffer.mapHandle:buffer.mapId,buffer.offset,buffer.planeBytes);
        };
    }
    GuestServiceManager(const GuestServiceManager&)=delete;
    GuestServiceManager& operator=(const GuestServiceManager&)=delete;
    bool fenceReached(uint32_t id,uint32_t value) const {
        for (const auto& session:sessions)
            if (session.nv && session.nv->fenceReached(id,value)) return true;
        return false;
    }
    bool needsDisplayTicks() const {return vsyncRequested && displayVsync.use_count()>1;}
    void onDisplayTick() {if (vsyncRequested) GuestEvents::signal(displayVsync);}
    GuestEvents events;
    GuestTransferMemory transfers;
    GuestHidMemory hid;
    GuestNvIoctl ioctls;
    std::shared_ptr<GuestNvFiles::Ids> nvDeviceIds=std::make_shared<GuestNvFiles::Ids>();
    GuestViLayer viLayer;
    std::array<uint64_t,2> localUser{};
    std::vector<std::string> serviceClients;
    bool enforceServiceClients=false;
    enum class Language { Japanese, SimplifiedChinese, TraditionalChinese };
    Language preferredLanguage=Language::Japanese;
    GuestReadOnlyImage romFs;
    GuestFsStorage storage;
    bool attachSaveRoot(int fd,bool temporary) { return saves.attach(fd,temporary); }
    uint32_t reportedTerminateResult() const { return terminateResult; }
    uint64_t openedResourceFiles=0;
    struct { uint32_t type=0, descriptors=0, kind=0; int32_t cmifCommand=-1; } lastMessage;
    struct { uint32_t opcode=0; NvDevice device=NvDevice::None; uint64_t input=0,output=0; } lastNvIoctl;
    static constexpr uint64_t appletResourceUserId=0x51;
    void reportGpuError() { GuestEvents::signal(gpuError); GuestEvents::signal(nvCtrlError); }
    void onGpuSemaphore() { GuestEvents::signal(nvCtrlSemaphore); }

    uint32_t connect(const std::array<char, 4>& port) {
        if (port != std::array<char, 4>{'s', 'm', ':', 0}) return 0;
        size_t managers=0;
        for (const auto& entry:sessions) if (entry.handle && entry.kind==Kind::Manager) ++managers;
        return managers<8 ? allocate(Kind::Manager) : 0;
    }

    uint64_t logPackets() const { return packetCount; }

    bool close(uint32_t handle) {
        auto* session = lookup(handle);
        if (!session || session->owner || !session->endpointOpen) return false;
        const auto root=session->aliasOf ? session->aliasOf : handle;
        if (session->aliasOf) *session={};
        else session->endpointOpen=false;
        auto* primary=lookup(root);
        if (primary->endpointOpen) return true;
        for (const auto& endpoint:sessions) if (endpoint.aliasOf==root) return true;
        for (auto& member:sessions) if (member.owner==root) member={};
        *primary={};
        return true;
    }

    // Replied replaces TLS with an answer. SessionClosed releases the server
    // endpoint only. All other outcomes preserve bytes and state for diagnosis.
    SmReply request(uint32_t handle, Buffer& tls, void* guest = nullptr, GuestLogReader read = nullptr,
                    GuestFsWriter output = {}) {
        auto* session = lookup(handle);
        if (!session || session->owner || !session->endpointOpen) return {SmStatus::InvalidHandle};
        if (session->peerClosed) return {SmStatus::SessionClosed};
        const uint32_t headerWord = word(tls, 0);
        const uint32_t type = headerWord & 0xffff;
        const uint32_t descriptors = headerWord >> 16;
        lastMessage={type,descriptors,static_cast<uint32_t>(session->kind),-1};
        // Record only CMIF envelope fields for diagnosing unsupported descriptor combinations.
        for (size_t pos=16;pos+16<=tls.size();pos+=16) {
            if (word(tls,pos)==0x49434653 && word(tls,pos+4)<=1) {
                lastMessage.cmifCommand=static_cast<int32_t>(word(tls,pos+8)); break;
            }
        }
        const uint32_t sizeAndFlags = word(tls, 4);
        if (type == 2 || type == 15) {
            if (descriptors || sizeAndFlags) return {SmStatus::InvalidMessage};
            session->peerClosed = true;
            return {SmStatus::SessionClosed};
        }
        // Closing one HIPC endpoint leaves the shared service and domain objects accessible to clones.
        if (session->aliasOf) {
            handle=session->aliasOf;
            session=lookup(handle);
        }
        const bool special = (sizeAndFlags >> 31) != 0;
        const uint32_t meta=special ? word(tls,8) : 0;
        const bool sendPid=(meta&1)!=0;
        const bool copySelf=meta==3 && word(tls,20)==0xffff8001 && session->kind==Kind::AppletService;
        const bool copyTransfer=meta==2 && (session->kind==Kind::AppletService || session->kind==Kind::ApplicationFunctions);
        const bool nvInit=meta==4 && session->kind==Kind::NvDriver && word(tls,12)==0xffff8001u;
        const size_t words = sizeAndFlags & 0x3ff;
        // A guest PID never establishes host identity. Copy handles are checked
        // against the object type and command after domain resolution.
        const bool autoLaunch=(session->kind==Kind::AppletService || session->kind==Kind::LaunchReader) &&
                              descriptors==0x100 && (sizeAndFlags&0x7ffffc00)==0xc00 && !special;
        const bool twoOutputs=session->kind==Kind::NvDriver && descriptors==0x211 && (sizeAndFlags&0xfffffc00)==0x1000;
        const bool twoInputs=session->kind==Kind::NvDriver && descriptors==0x122 && (sizeAndFlags&0xfffffc00)==0xc00;
        const bool autoPair=twoInputs || twoOutputs || ((session->kind==Kind::NvDriver || session->kind==Kind::ViRelay) &&
            descriptors==0x111 && (sizeAndFlags&0xfffffc00)==0xc00);
        if (((sizeAndFlags & 0x7ffffc00) && !autoLaunch && !autoPair) ||
            (special && meta!=1 && !copySelf && !copyTransfer && !nvInit)) return {SmStatus::InvalidMessage};
        size_t raw = copySelf ? 24 : copyTransfer ? 16 : (sendPid || nvInit) ? 20 : 8;
        GuestAutoBuffers pairBuffers;
        GuestLogBuffer packet;
        GuestFsBuffer destination;
        const bool fsEndpoint=session->kind==Kind::Fsp || session->kind==Kind::Storage ||
                              session->kind==Kind::FileSystem || session->kind==Kind::File ||
                              session->kind==Kind::SaveFs || session->kind==Kind::SaveFile;
        if (autoPair) {
            if (!pairBuffers.decode(tls,words,session->kind==Kind::ViRelay?12:8,twoOutputs?2:1,twoInputs?2:1)) return {SmStatus::InvalidMessage};
            raw=pairBuffers.raw;
        } else if (descriptors==1 && fsEndpoint) {
            if (special) return {SmStatus::InvalidMessage};
            const uint32_t x=word(tls,raw);
            if (x&63) return {SmStatus::InvalidMessage};
            packet.address=word(tls,raw+4) | (uint64_t((x>>12)&15)<<32) | (uint64_t((x>>6)&63)<<36);
            packet.size=x>>16;
            if (!packet.address || !packet.size || packet.size>0x301) return {SmStatus::InvalidMessage};
            raw+=8;
        } else if (descriptors==0x10 && (fsEndpoint || session->kind==Kind::NvDriver)) {
            if (special || !destination.decode(word(tls,raw),word(tls,raw+4),word(tls,raw+8)))
                return {SmStatus::InvalidMessage};
            raw+=12;
        } else if (descriptors==0x100 && (fsEndpoint || session->kind==Kind::ViDisplay || session->kind==Kind::Settings || session->kind==Kind::Aoc || session->kind==Kind::LaunchReader || session->kind==Kind::AppletService)) {
            if (((session->kind==Kind::Aoc || session->kind==Kind::ViDisplay) ? !sendPid : special) || !destination.decode(word(tls,raw),word(tls,raw+4),word(tls,raw+8)))
                return {SmStatus::InvalidMessage};
            raw+=12;
        } else if (descriptors) {
            if (session->kind != Kind::Logger || sendPid ||
                (descriptors != 0x11 && descriptors != 0x01 && descriptors != 0x10))
                return {SmStatus::InvalidMessage};
            if (descriptors & 1) {
                const uint32_t x = word(tls, raw);
                if ((x & 0x3f) != 0) return {SmStatus::InvalidMessage};
                packet.address = word(tls,raw+4) | (uint64_t((x >> 12) & 15) << 32) |
                                 (uint64_t((x >> 6) & 63) << 36);
                packet.size = x >> 16;
                if (bool(packet.address) != bool(packet.size)) return {SmStatus::InvalidMessage};
                raw += 8;
            }
            if (descriptors & 0x10) {
                const uint32_t a = word(tls,raw+8);
                if (a & 3) return {SmStatus::InvalidMessage}; // Normal transfer mode.
                const uint64_t address = word(tls,raw+4) | (uint64_t(a >> 28) << 32) |
                                         (uint64_t((a >> 2) & 0x3fffff) << 36);
                const uint64_t size = word(tls,raw) | (uint64_t((a >> 24) & 15) << 32);
                if (bool(address) != bool(size) || (size && packet.size)) return {SmStatus::InvalidMessage};
                if (size) packet = {address,size};
                raw += 12;
            }
            if (!packet.size) return {SmStatus::InvalidMessage};
        }
        if (words > (tls.size() - raw) / 4) return {SmStatus::InvalidMessage};
        size_t end = raw + 4 * words;
        if (autoPair) end-=4;
        if (autoLaunch) {
            // Output AutoSelect with a B buffer uses an empty C descriptor and
            // a zero uint16 pointer length padded at the end of HIPC raw data.
            if (words<1 || end>tls.size()-8 || word(tls,end) || word(tls,end+4) || word(tls,end-4))
                return {SmStatus::InvalidMessage};
            end-=4;
        }
        const bool tiny = type >= 16;
        const bool control = type == 5 || type == 7;
        uint32_t cmd = 0;
        uint32_t token = 0;
        size_t data = raw;
        size_t trailingPadding = 0;
        bool domain=false;
        if (tiny) {
            cmd = type - 16;
        } else {
            if (!control && type != 4 && type != 6) return {SmStatus::UnsupportedRequest};
            size_t header = (raw + 15) & ~size_t(15);
            trailingPadding=16-(header-raw);
            if (session->objectId && !control) {
                domain=true;
                if (header+16>end) return {SmStatus::InvalidMessage};
                const uint32_t descriptor=word(tls,header), object=word(tls,header+4);
                const uint32_t size=descriptor>>16;
                const uint32_t message=descriptor&255;
                if ((descriptor&0xff00) || word(tls,header+8) || !object || size>end-header-16)
                    return {SmStatus::InvalidMessage};
                auto* target=domainObject(handle,object);
                if (!target) return {SmStatus::InvalidHandle};
                if (message==2) {
                    if (size || special || descriptors) return {SmStatus::InvalidMessage};
                    if (target->owner) *target={}; else target->rootObjectClosed=true;
                    finish(tls,0,true,0,0,0);
                    return {SmStatus::Replied};
                }
                if (message!=1 || size<16 || end-header-16-((size+3)&~3u)>trailingPadding)
                    return {SmStatus::InvalidMessage};
                session=target;
                lastMessage.kind=static_cast<uint32_t>(session->kind);
                header+=16;
                end=header+size;
                trailingPadding=0;
            }
            if (header + 16 > end || word(tls, header) != 0x49434653)
                return {SmStatus::InvalidMessage};
            const uint32_t version = word(tls, header + 4);
            cmd = word(tls, header + 8);
            token = word(tls, header + 12);
            if (version > 1 || ((type == 4 || type == 5) && version != 0))
                return {SmStatus::InvalidMessage, cmd};
            data = header + 16;

        }
        // CMIF pads a scalar message with up to 16 alignment bytes across its
        // front and tail. TIPC starts immediately after the special header.
        const auto matches = [&](size_t bytes) {
            return bytes <= end - data && end - data - bytes <= trailingPadding;
        };
        if (nvInit && (control || tiny || cmd!=3)) return {SmStatus::InvalidMessage,cmd};
        if (copyTransfer && (control || tiny || session->kind!=Kind::ApplicationFunctions || cmd!=100))
            return {SmStatus::InvalidMessage,cmd};
        if (control) {
            if (cmd==0 && (session->kind==Kind::AppletService || session->kind==Kind::Fsp || session->kind==Kind::PctlFactory || session->kind==Kind::Hid || session->kind==Kind::Account) && !session->objectId) {
                if (special || descriptors || !matches(0)) return {SmStatus::InvalidMessage,cmd};
                session->objectId=nextObject++;
                finish(tls,token,false,0,session->objectId,4);
                return {SmStatus::Replied,cmd};
            }
            if (cmd==2 || cmd==4) { // CloneCurrentObject and CloneCurrentObjectEx (tag).
                if (special || descriptors || !matches(cmd==2 ? 0 : 4)) return {SmStatus::InvalidMessage,cmd};
                const uint32_t clone=allocate(session->kind);
                if (!clone) return {SmStatus::UnsupportedRequest,cmd};
                lookup(clone)->aliasOf=handle;
                success(tls,false,token,false,clone);
                return {SmStatus::Replied,cmd};
            }
            if (cmd != 3) return {SmStatus::UnsupportedRequest, cmd};
            if (sendPid || descriptors || !matches(0)) return {SmStatus::InvalidMessage, cmd};
            success(tls,false,token,true);
            if (fsEndpoint) put(tls,32,0x400); // Holds a complete FS path.
            return {SmStatus::Replied, cmd};
        }
        if (session->kind==Kind::Fsp) {
            if (tiny || (cmd!=1 && cmd!=2 && cmd!=51 && cmd!=200 && cmd!=1005)) return {SmStatus::UnsupportedRequest,cmd};
            if (descriptors) return {SmStatus::InvalidMessage,cmd};
            if (cmd==51) {
                if (special || !matches(72) || !session->registered) return {SmStatus::InvalidMessage,cmd};
                auto u64=[&](size_t ofs){return word(tls,data+ofs)|(uint64_t(word(tls,data+ofs+4))<<32);};
                if (u64(0)!=1 || (u64(8) && u64(8)!=0x0100f3100da46000ull) ||
                    u64(16)!=localUser[0] || u64(24)!=localUser[1] || (!localUser[0] && !localUser[1]) ||
                    u64(32) || u64(40)!=1 || u64(48) || u64(56) || u64(64))
                    return {SmStatus::UnsupportedRequest,cmd};
                std::shared_ptr<GuestSaveStore> save;
                const auto result=saves.open(localUser[1],localUser[0],save);
                if (result!=GuestSaveStore::Status::Ok)
                    finish(tls,token,domain,0,0,0,0,saveResult(result));
                else {
                    auto* fs=childReply(tls,token,Kind::SaveFs,domain?handle:0);
                    if (!fs) return {SmStatus::UnsupportedRequest,cmd};
                    fs->saved=std::move(save);
                }
            } else if (cmd==1005) {
                if (special || !matches(0) || !session->registered) return {SmStatus::InvalidMessage,cmd};
                // This read-only backend has no FS access-log sink enabled.
                finish(tls,token,domain,0,0,4);
            } else if (cmd==1) { // IFileSystemProxy::SetCurrentProcess. Only this isolated process exists.
                if (!sendPid || !matches(8) || session->registered) return {SmStatus::InvalidMessage,cmd};
                session->registered=true;
                finish(tls,token,domain,0,0,0);
            } else {
                if (special || !matches(0) || !session->registered) return {SmStatus::InvalidMessage,cmd};
                if (!romFs.size()) finish(tls,token,domain,0,0,0,0,GuestFsStorage::notMounted);
                else if (!childReply(tls,token,cmd==2 ? Kind::FileSystem : Kind::Storage,domain ? handle : 0))
                    return {SmStatus::UnsupportedRequest,cmd};
            }
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::SaveFs) {
            if (tiny || special || !session->saved) return {SmStatus::InvalidMessage,cmd};
            using S=GuestSaveStore::Status; using T=GuestSaveStore::Type;
            auto& save=*session->saved;
            if (cmd==10) {
                if (descriptors || !matches(0)) return {SmStatus::InvalidMessage,cmd};
                bool writer=false;
                for(const auto& s:sessions)
                    if(s.handle && s.kind==Kind::SaveFile && s.saved==session->saved && (s.openMode&2)) writer=true;
                finish(tls,token,domain,0,0,0,0,writer ? 2|(6457<<9):saveResult(save.commit()));
                return {SmStatus::Replied,cmd};
            }
            if (cmd>3 && cmd!=7 && cmd!=8 && cmd!=11 && cmd!=12) return {SmStatus::UnsupportedRequest,cmd};
            if (descriptors!=1 || !matches(cmd==0?16:cmd==8?4:0) || !read) return {SmStatus::InvalidMessage,cmd};
            std::array<uint8_t,0x301> name{};
            if (!read(guest,packet.address,name.data(),packet.size)) return {SmStatus::InvalidMessage,cmd};
            const auto endName=std::find(name.begin(),name.begin()+packet.size,0);
            if(endName==name.begin()+packet.size) return {SmStatus::InvalidMessage,cmd};
            const std::string path(reinterpret_cast<const char*>(name.data()),size_t(endName-name.begin()));
            S result=S::Ok;
            uint64_t value=0; size_t scalar=0;
            if(cmd==0) {
                if(word(tls,data)!=0) return {SmStatus::UnsupportedRequest,cmd};
                value=word(tls,data+8)|(uint64_t(word(tls,data+12))<<32);
                result=save.create(path,T::File,value);
            } else if (cmd==1 || cmd==3) result=save.remove(path,cmd==1?T::File:T::Directory);
            else if (cmd==2) result=save.create(path,T::Directory);
            else {
                T type{}; result=save.type(path,type);
                if (cmd==7) { value=type==T::File; scalar=4; }
                if (cmd==11 || cmd==12) { scalar=8; value=cmd==11?save.freeBytes():save.totalBytes(); }
                if(cmd==8 && result==S::Ok) {
                    const auto mode=word(tls,data);
                    if (!(mode&3) || mode&~7u) return {SmStatus::UnsupportedRequest,cmd};
                    if(type!=T::File) result=S::WrongType;
                    else {
                        auto* f=childReply(tls,token,Kind::SaveFile,domain?handle:0);
                        if (!f) return {SmStatus::UnsupportedRequest,cmd};
                        f->saved=session->saved; f->savePath=path; f->openMode=mode;
                        return {SmStatus::Replied,cmd};
                    }
                }
            }
            finish(tls,token,domain,0,result==S::Ok?value:0,scalar,0,saveResult(result));
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::SaveFile) {
            if (tiny || special || !session->saved) return {SmStatus::InvalidMessage,cmd};
            if (cmd>4) return {SmStatus::UnsupportedRequest,cmd};
            if(!matches(cmd<2?24:cmd==3?8:0) || descriptors!=(cmd==0?0x100u:cmd==1?0x10u:0u))
                return {SmStatus::InvalidMessage,cmd};
            auto& save=*session->saved; const auto& path=session->savePath;
            auto number=[&](size_t ofs){return word(tls,data+ofs)|(uint64_t(word(tls,data+ofs+4))<<32);};
            uint64_t fileSize=0, value=0;
            auto rc=saveResult(save.fileSize(path,fileSize));
            if(!rc && ((cmd==0 && !(session->openMode&1)) || ((cmd==1 || cmd==3) && !(session->openMode&2))))
                rc=2 | ((cmd==0?6202:6203)<<9);
            if (rc==0 && cmd==2) rc=saveResult(save.flush());
            if (rc==0 && cmd==3) rc=saveResult(save.resize(path,number(0)));
            if (cmd==4) value=fileSize;
            if (rc==0 && cmd<2) {
                const uint64_t offset=number(8), requested=number(16);
                const uint32_t flags=word(tls,data);
                if ((cmd==0 && flags) || (cmd==1 && flags>1)) return {SmStatus::UnsupportedRequest,cmd};
                if(offset>INT64_MAX) rc=GuestFsStorage::invalidOffset;
                else if(requested>INT64_MAX || requested>destination.capacity) rc=GuestFsStorage::invalidSize;
                else if((cmd==0 && offset>fileSize) || (cmd==1 && !(session->openMode&4) &&
                        (offset>fileSize || requested>fileSize-offset))) rc=GuestFsStorage::outOfRange;
                if (rc==0) {
                    auto bytes=cmd==0 ? std::min(requested,fileSize-offset) : requested;
                    if (cmd==0 && bytes && (!output.canWrite || !output.write || !output.canWrite(guest,destination.address,bytes)))
                        return {SmStatus::InvalidMessage,cmd};
                    if (cmd==1 && bytes && !read) return {SmStatus::InvalidMessage,cmd};
                    std::array<uint8_t,32768> block;
                    while (!rc && value<bytes) {
                        size_t n=std::min<uint64_t>(bytes-value,block.size());
                        if (cmd==0) {
                            size_t copied=0; rc=saveResult(save.read(path,offset+value,block.data(),n,copied));
                            if (!rc && (copied!=n || !output.write(guest,destination.address+value,block.data(),n)))
                                return {SmStatus::InvalidMessage,cmd};
                        } else {
                            if (!read(guest,destination.address+value,block.data(),n)) {
                                save.rejectWrite(); return {SmStatus::InvalidMessage,cmd};
                            }
                            rc=saveResult(save.write(path,offset+value,block.data(),n,session->openMode&4));
                        }
                        if (!rc) value+=n;
                    }
                    if (cmd==1 && flags && !rc) rc=saveResult(save.flush());
                }
            }
            if (cmd==1 && rc) save.rejectWrite();
            finish(tls,token,domain,0,rc?0:value,(cmd==0 || cmd==4)?8:0,0,rc);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::FileSystem) {
            if (tiny || (cmd!=7 && cmd!=8)) return {SmStatus::UnsupportedRequest,cmd};
            if (special || descriptors!=1 || !matches(cmd==8 ? 4 : 0) || !read)
                return {SmStatus::InvalidMessage,cmd};
            std::array<uint8_t,0x301> name{};
            if (!read(guest,packet.address,name.data(),packet.size)) return {SmStatus::InvalidMessage,cmd};
            const auto begin=name.begin(), endName=std::find(begin,begin+packet.size,0);
            constexpr uint32_t pathNotFound=2 | (1<<9), invalidPath=2 | (6002<<9), unsupportedWrite=2 | (6300<<9);
            uint32_t result=invalidPath;
            GuestRomDirectory::Entry entry{};
            if (endName!=begin+packet.size) {
                const std::string_view path(reinterpret_cast<const char*>(name.data()),size_t(endName-begin));
                const auto lookup=GuestRomDirectory::lookup(romFs,path,entry);
                if (lookup==GuestRomDirectory::Status::Found) result=0;
                else if (lookup==GuestRomDirectory::Status::Missing) result=pathNotFound;
                else if (lookup==GuestRomDirectory::Status::Corrupt) result=GuestFsStorage::readFailure;
            }
            if (!result && cmd==8 && entry.directory) result=pathNotFound;
            if (!result && cmd==8 && word(tls,data)!=1) result=unsupportedWrite;
            if (result || cmd==7) finish(tls,token,domain,0,entry.directory?0:1,cmd==7?4:0,0,result);
            else {
                auto* file=childReply(tls,token,Kind::File,domain?handle:0);
                if (!file) return {SmStatus::UnsupportedRequest,cmd};
                file->fileOffset=entry.offset; file->fileSize=entry.size; ++openedResourceFiles;
            }
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::File) {
            if (tiny || (cmd!=0 && cmd!=4)) return {SmStatus::UnsupportedRequest,cmd};
            if (special || !matches(cmd==4?0:24) || descriptors!=(cmd==4?0:0x100))
                return {SmStatus::InvalidMessage,cmd};
            if (cmd==4) finish(tls,token,domain,0,session->fileSize,8);
            else {
                const uint64_t offset=word(tls,data+8) | (uint64_t(word(tls,data+12))<<32);
                const uint64_t count=word(tls,data+16) | (uint64_t(word(tls,data+20))<<32);
                uint32_t result=0;
                uint64_t copied=0;
                if (offset>INT64_MAX || offset>session->fileSize) result=GuestFsStorage::outOfRange;
                else if (count>INT64_MAX || count>destination.capacity) result=GuestFsStorage::invalidSize;
                else {
                    copied=std::min(count,session->fileSize-offset);
                    const auto io=storage.read(romFs,session->fileOffset+offset,copied,destination,guest,output);
                    if (!io.valid) return {SmStatus::InvalidMessage,cmd};
                    result=io.result;
                }
                finish(tls,token,domain,0,result?0:copied,8,0,result);
            }
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::Storage) {
            if (tiny || (cmd!=0 && cmd!=4)) return {SmStatus::UnsupportedRequest,cmd};
            if (special) return {SmStatus::InvalidMessage,cmd};
            if (cmd==4) {
                if (descriptors || !matches(0)) return {SmStatus::InvalidMessage,cmd};
                finish(tls,token,domain,0,romFs.size(),8);
            } else {
                if (descriptors!=0x100 || !matches(16)) return {SmStatus::InvalidMessage,cmd};
                const uint64_t offset=word(tls,data) | (uint64_t(word(tls,data+4))<<32);
                const uint64_t count=word(tls,data+8) | (uint64_t(word(tls,data+12))<<32);
                const auto result=storage.read(romFs,offset,count,destination,guest,output);
                if (!result.valid) return {SmStatus::InvalidMessage,cmd};
                finish(tls,token,domain,0,0,0,0,result.result);
            }
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::AppletService) {
            if (tiny || cmd!=0) return {SmStatus::UnsupportedRequest,cmd};
            if (!copySelf || descriptors || !matches(8) || word(tls,data) || word(tls,data+4))
                return {SmStatus::InvalidMessage,cmd};
            if (!childReply(tls,token,Kind::AppletProxy,domain ? handle : 0)) return {SmStatus::UnsupportedRequest,cmd};
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::AppletProxy) {
            if (tiny || special || descriptors || !matches(0)) return {SmStatus::InvalidMessage,cmd};
            Kind child;
            switch (cmd) {
            case 0: child=Kind::CommonState; break;
            case 1: child=Kind::SelfController; break;
            case 2: child=Kind::WindowController; break;
            case 3: child=Kind::AudioController; break;
            case 4: child=Kind::DisplayController; break;
            case 11: child=Kind::LibraryCreator; break;
            case 20: child=Kind::ApplicationFunctions; break;
            case 1000: child=Kind::DebugFunctions; break;
            default: return {SmStatus::UnsupportedRequest,cmd};
            }
            if (!childReply(tls,token,child,domain ? handle : 0)) return {SmStatus::UnsupportedRequest,cmd};
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::WindowController && (cmd==1 || cmd==10 || cmd==11)) {
            if (special || descriptors || !matches(0)) return {SmStatus::InvalidMessage,cmd};
            if (cmd==1) finish(tls,token,domain,0,appletResourceUserId,8);
            else {
                foregroundOwner=cmd==10 ? appletResourceUserId : 0;
                finish(tls,token,domain,0,0,0);
            }
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::CommonState && (cmd==0 || cmd==1 || cmd==5 || cmd==6 || cmd==8 || cmd==9)) {
            if (special || descriptors || !matches(0)) return {SmStatus::InvalidMessage,cmd};
            if (cmd==0) {
                const auto h=events.copyReadable(appletMessages);
                if (!h) return {SmStatus::UnsupportedRequest,cmd};
                finish(tls,token,domain,0,0,0,h);
            } else if (cmd==1) {
                if (focusMessagePending) {
                    focusMessagePending=false; GuestEvents::clear(appletMessages);
                    finish(tls,token,domain,0,15,4);
                } else {
                    finish(tls,token,domain,0,0,0);
                    put(tls,(domain?32:16)+8,0x680); // AM: no messages in the queue.
                }
            } else finish(tls,token,domain,0,cmd==9?1:0,(cmd==5 || cmd==8 || cmd==9)?1:4);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::SelfController && cmd==40) {
            if (tiny || special || descriptors || !matches(0) || layerId!=0) return {SmStatus::UnsupportedRequest,cmd};
            layerId=1;
            finish(tls,token,domain,0,layerId,8);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::SelfController && (cmd==11 || cmd==12 || cmd==13 || cmd==14 || cmd==16)) {
            size_t n=cmd==13 ? 3 : 1;
            if (special || descriptors || !matches(n)) return {SmStatus::InvalidMessage,cmd};
            for (size_t i=0;i<n;++i) if (tls[data+i]>1) return {SmStatus::InvalidMessage,cmd};
            switch (cmd) {
            case 11: lifecycle.operationNotify=tls[data]; break;
            case 12: lifecycle.performanceNotify=tls[data]; break;
            case 13:
                lifecycle.focusNotify=tls[data]; lifecycle.background=tls[data+1]; lifecycle.suspend=tls[data+2]; break;
            case 14: lifecycle.restartNotify=tls[data]; break;
            case 16: lifecycle.outOfFocusSuspends=tls[data]; break;
            }
            finish(tls,token,domain,0,0,0);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::SelfController && (cmd==90 || cmd==91)) {
            if (special || descriptors || !matches(0)) return {SmStatus::InvalidMessage,cmd};
            if (cmd==91) {
                const auto h=events.copyReadable(suspensionChanged);
                if (!h) return {SmStatus::UnsupportedRequest,cmd};
                finish(tls,token,domain,0,0,0,h);
            } else finish(tls,token,domain,0,0,8); // This foreground bootstrap has never been suspended.
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::ApplicationFunctions && cmd==100) {
            if (!copyTransfer || descriptors || !matches(16)) return {SmStatus::InvalidMessage,cmd};
            const uint64_t size=word(tls,data+8)|(uint64_t(word(tls,data+12))<<32);
            auto region=transfers.retain(word(tls,12));
            if (!region) return {SmStatus::InvalidHandle,cmd};
            if (region->permissions || region->size!=size || size!=0x3c0000 ||
                word(tls,data)!=1280 || word(tls,data+4)!=720 || copyrightMemory)
                return {SmStatus::UnsupportedRequest,cmd};
            // AM owns a reference to the capture overlay until the application exits.
            copyrightMemory=std::move(region);
            finish(tls,token,domain,0,0,0);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::ApplicationFunctions && cmd==102) {
            if (special || descriptors || !matches(1) || tls[data]>1 || !copyrightMemory)
                return {SmStatus::InvalidMessage,cmd};
            copyrightVisible=tls[data];
            finish(tls,token,domain,0,0,0);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::ViRelay) {
            if (tiny || special || !layerOpen) return {SmStatus::InvalidMessage,cmd};
            if (cmd==1) {
                if (descriptors || !matches(12) || !viLayer.adjustRef(word(tls,data),int32_t(word(tls,data+4)),word(tls,data+8)))
                    return {SmStatus::InvalidMessage,cmd};
                finish(tls,token,domain,0,0,0);
            } else if (cmd==2) {
                if (descriptors || !matches(8) || word(tls,data)!=producerId || word(tls,data+4)!=0xf)
                    return {SmStatus::InvalidMessage,cmd};
                const auto handle=events.copyReadable(viLayer.bufferAvailable);
                if (!handle) return {SmStatus::UnsupportedRequest,cmd};
                finish(tls,token,domain,0,0,0,handle);
            } else if (cmd==3) {
                if (!matches(12) || !autoPair || !read || !output.canWrite || !output.write ||
                    !pairBuffers.input.capacity || pairBuffers.input.capacity>4096 || pairBuffers.output.capacity<16)
                    return {SmStatus::InvalidMessage,cmd};
                std::array<uint8_t,4096> input{}, result{};
                const auto outSize=std::min<uint64_t>(result.size(),pairBuffers.output.capacity);
                if (!read(guest,pairBuffers.input.address,input.data(),pairBuffers.input.capacity) ||
                    !output.canWrite(guest,pairBuffers.output.address,outSize)) return {SmStatus::InvalidMessage,cmd};
                const auto actual=viLayer.transact(word(tls,data),word(tls,data+4),word(tls,data+8),
                    input.data(),pairBuffers.input.capacity,result.data(),outSize);
                if (!actual) return {SmStatus::UnsupportedRequest,cmd};
                if (!output.write(guest,pairBuffers.output.address,result.data(),actual)) return {SmStatus::InvalidMessage,cmd};
                finish(tls,token,domain,0,0,0);
            } else return {SmStatus::UnsupportedRequest,cmd};
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::ViUser && cmd==0) {
            if (tiny || special || descriptors || !matches(4) || word(tls,data)!=0)
                return {SmStatus::InvalidMessage,cmd};
            if (!childReply(tls,token,Kind::ViDisplay,domain?handle:0)) return {SmStatus::UnsupportedRequest,cmd};
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::ViDisplay && cmd==2020) {
            if (tiny || !sendPid || descriptors!=0x100 || !matches(80) || !session->displayRefs ||
                !layerId || layerOpen || std::memcmp(tls.data()+data,"Default",8) ||
                word(tls,data+64)!=layerId || word(tls,data+68) ||
                word(tls,data+72)!=appletResourceUserId || word(tls,data+76)) return {SmStatus::InvalidMessage,cmd};
            const auto native=GuestViLayer::nativeWindow(producerId);
            if (destination.capacity<native.size() || !output.canWrite || !output.write ||
                !output.canWrite(guest,destination.address,native.size()) ||
                !output.write(guest,destination.address,native.data(),native.size())) return {SmStatus::InvalidMessage,cmd};
            layerOpen=true; finish(tls,token,domain,0,native.size(),8);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::ViDisplay) {
            if (tiny || special || descriptors) return {SmStatus::InvalidMessage,cmd};
            if (cmd==100) {
                if (!matches(0)) return {SmStatus::InvalidMessage,cmd};
                if (!childReply(tls,token,Kind::ViRelay,domain?handle:0)) return {SmStatus::UnsupportedRequest,cmd};
            } else if (cmd==1010) {
                if (!matches(64) || std::memcmp(tls.data()+data,"Default",8)) return {SmStatus::UnsupportedRequest,cmd};
                if (session->displayRefs==UINT32_MAX) return {SmStatus::UnsupportedRequest,cmd};
                ++session->displayRefs; finish(tls,token,domain,0,displayId,8);
            } else if (cmd==2021) {
                if (!matches(8) || !layerOpen || word(tls,data)!=layerId || word(tls,data+4))
                    return {SmStatus::InvalidMessage,cmd};
                layerOpen=false; finish(tls,token,domain,0,0,0);
            } else if (cmd==5202) {
                if (!matches(8) || !session->displayRefs || word(tls,data)!=displayId || word(tls,data+4))
                    return {SmStatus::InvalidMessage,cmd};
                const auto event=events.copyReadable(displayVsync);
                if (!event) return {SmStatus::UnsupportedRequest,cmd};
                vsyncRequested=true;
                finish(tls,token,domain,0,0,0,event);
            } else if (cmd==1020 || cmd==1102) {
                if (!matches(8) || word(tls,data)!=displayId || word(tls,data+4) || !session->displayRefs)
                    return {SmStatus::InvalidMessage,cmd};
                if (cmd==1020) {--session->displayRefs; finish(tls,token,domain,0,0,0);}
                else { finish(tls,token,domain,0,1280,16); put(tls,(domain?32:16)+24,720); }
            } else return {SmStatus::UnsupportedRequest,cmd};
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::NvDriver) {
            if (tiny || domain) return {SmStatus::UnsupportedRequest,cmd};
            auto& client=session->nv;
            if (cmd==3) {
                if (!nvInit || descriptors || !matches(4) || client) return {SmStatus::InvalidMessage,cmd};
                auto memory=transfers.retain(word(tls,16));
                if (!memory) return {SmStatus::InvalidHandle,cmd};
                if (memory->permissions || memory->size!=word(tls,data)) return {SmStatus::InvalidMessage,cmd};
                client=std::make_shared<GuestNvFiles>(nvDeviceIds); client->workMemory=std::move(memory);
                finish(tls,token,false,0,0,4);
            } else if (!client) return {SmStatus::InvalidMessage,cmd};
            else if (cmd==8) {
                if (!sendPid || descriptors || !matches(8) || word(tls,data)!=appletResourceUserId || word(tls,data+4))
                    return {SmStatus::InvalidMessage,cmd};
                client->appletId=appletResourceUserId;
                finish(tls,token,false,0,0,4);
            } else if (cmd==13) {
                if (special || descriptors || !matches(8) || word(tls,data)>1 || word(tls,data+4))
                    return {SmStatus::InvalidMessage,cmd};
                client->firmwareMarginRequested=word(tls,data)!=0;
                finish(tls,token,false,0,0,0);
            } else if (cmd==0) {
                std::array<char,40> name{};
                if (special || descriptors!=0x10 || !matches(0) || !destination.capacity ||
                    destination.capacity>name.size() || !read || !read(guest,destination.address,
                    reinterpret_cast<uint8_t*>(name.data()),destination.capacity)) return {SmStatus::InvalidMessage,cmd};
                auto path=std::string_view(name.data(),destination.capacity);
                if (path.back()=='\0') path.remove_suffix(1);
                const auto device=GuestNvFiles::identify(path);
                // This process exposes a retail graphics interface without an NV hardware profiler.
                if (path=="/dev/nvhost-prof-gpu") {
                    finish(tls,token,false,0,(uint64_t(2)<<32)|UINT32_MAX,8);
                    return {SmStatus::Replied,cmd};
                }
                if (device==NvDevice::None) return {SmStatus::UnsupportedRequest,cmd};
                const uint32_t fd=client->open(device);
                finish(tls,token,false,0,fd ? fd : (uint64_t(6)<<32)|UINT32_MAX,8);
            } else if (cmd==4) {
                if (special || descriptors || !matches(8)) return {SmStatus::InvalidMessage,cmd};
                const uint32_t eventId=word(tls,data+4);
                const uint32_t fd=word(tls,data);
                GuestEvents::Event event;
                if (client->lookup(fd)==NvDevice::CtrlGpu && (eventId==1 || eventId==2))
                    event=eventId==1?nvCtrlError:nvCtrlSemaphore;
                else if (auto channel=client->channel(fd)) event=channel->event(eventId);
                if (!event) return {SmStatus::UnsupportedRequest,cmd};
                const auto h=events.copyReadable(event);
                if (!h) return {SmStatus::UnsupportedRequest,cmd};
                finish(tls,token,false,0,0,4,h);
            } else if (cmd==1 || cmd==11 || cmd==12) {
                if (!autoPair || (cmd==11)!=twoInputs || (cmd==12)!=twoOutputs || !matches(8)) return {SmStatus::InvalidMessage,cmd};
                const uint32_t fd=word(tls,data), op=word(tls,data+4);
                const auto device=client->lookup(fd);
                lastNvIoctl={op,device,pairBuffers.input.capacity,pairBuffers.output.capacity};
                uint32_t nvResult=4;
                if (device==NvDevice::Channel) {
                    auto channel=client->channel(fd);
                    const auto validMapFd=[&](uint32_t candidate){return client->lookup(candidate)==NvDevice::NvMap;};
                    if (!channel || cmd!=1 || !channel->call(op,guest,read,output,pairBuffers.input,pairBuffers.output,validMapFd,nvResult))
                        return {SmStatus::UnsupportedRequest,cmd};
                } else if (cmd==11) return {SmStatus::UnsupportedRequest,cmd};
                else if (device!=NvDevice::None && !ioctls.call(device,fd,op,guest,read,output,pairBuffers.input,pairBuffers.output,nvResult,pairBuffers.extraOutput,client.get()))
                    return {SmStatus::UnsupportedRequest,cmd};
                finish(tls,token,false,0,nvResult,4);
            } else if (cmd==2) {
                if (special || descriptors || !matches(4)) return {SmStatus::InvalidMessage,cmd};
                finish(tls,token,false,0,client->close(word(tls,data))?0:4,4);
            } else return {SmStatus::UnsupportedRequest,cmd};
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::Settings) {
            if (tiny || special) return {SmStatus::InvalidMessage,cmd};
            // SetLanguage IDs are also positions in the OS language-code list.
            static constexpr const char* codes[]={"ja","en-US","fr","de","it","es","zh-CN","ko","nl",
                "pt","ru","zh-TW","en-GB","fr-CA","es-419","zh-Hans","zh-Hant","pt-BR"};
            const auto packed=[](const char* tag) {
                uint64_t code=0; std::memcpy(&code,tag,std::strlen(tag)); return code;
            };
            if (cmd==5) {
                if (descriptors!=0x100 || !matches(0)) return {SmStatus::InvalidMessage,cmd};
                const auto count=std::min<uint64_t>(std::size(codes),destination.capacity/8);
                std::array<uint64_t,std::size(codes)> available{};
                for (size_t i=0;i<count;++i) available[i]=packed(codes[i]);
                if (count && (!output.canWrite || !output.write || !output.canWrite(guest,destination.address,count*8) ||
                    !output.write(guest,destination.address,reinterpret_cast<const uint8_t*>(available.data()),count*8)))
                    return {SmStatus::InvalidMessage,cmd};
                finish(tls,token,domain,0,count,4);
            } else if (cmd==3 || cmd==6) {
                if (descriptors || !matches(0)) return {SmStatus::InvalidMessage,cmd};
                finish(tls,token,domain,0,cmd==3?15:std::size(codes),4);
            } else if (cmd==0 || cmd==2) {
                if (descriptors || !matches(cmd==0?0:4)) return {SmStatus::InvalidMessage,cmd};
                const uint32_t id=cmd==2 ? word(tls,data) : preferredLanguage==Language::SimplifiedChinese?15 :
                    preferredLanguage==Language::TraditionalChinese?16:0;
                if (id>=std::size(codes)) return {SmStatus::UnsupportedRequest,cmd};
                finish(tls,token,domain,0,packed(codes[id]),8);
            } else return {SmStatus::UnsupportedRequest,cmd};
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::ApplicationFunctions && cmd==21) {
            if (tiny || special || descriptors || !matches(0)) return {SmStatus::InvalidMessage,cmd};
            std::string_view tag="ja"; // Baseline language of the verified Japanese title.
            if (preferredLanguage!=Language::Japanese) {
                const bool traditional=preferredLanguage==Language::TraditionalChinese;
                GuestRomDirectory::Entry resource;
                auto path=traditional ? "/rom_switch_tw/rom/2d/aet_nswgam_menu.bin" :
                                        "/rom_switch_cn/rom/2d/aet_nswgam_menu.bin";
                if (GuestRomDirectory::lookup(romFs,path,resource)==GuestRomDirectory::Status::Found &&
                    !resource.directory && resource.size) tag=traditional?"zh-Hant":"zh-Hans";
            }
            uint64_t code=0;
            std::memcpy(&code,tag.data(),tag.size());
            finish(tls,token,domain,0,code,8);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::ApplicationFunctions && cmd==22) {
            if (tiny || special || descriptors || !matches(4)) return {SmStatus::InvalidMessage,cmd};
            terminateResult=word(tls,data);
            finish(tls,token,domain,0,0,0);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::ApplicationFunctions && cmd==1) {
            if (tiny || special || descriptors || !matches(4)) return {SmStatus::InvalidMessage,cmd};
            const auto kind=word(tls,data);
            if (kind!=1 && kind!=2) return {SmStatus::UnsupportedRequest,cmd};
            if (kind==2 && (localUser[0] || localUser[1]) && !preselectionConsumed) {
                if (!childReply(tls,token,Kind::LaunchStorage,domain?handle:0)) return {SmStatus::UnsupportedRequest,cmd};
                preselectionConsumed=true;
            } else finish(tls,token,domain,0,0,0,0,128u | (2u<<9));
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::LaunchStorage && cmd==0) {
            if (tiny || special || descriptors || !matches(0)) return {SmStatus::InvalidMessage,cmd};
            if (!childReply(tls,token,Kind::LaunchReader,domain?handle:0)) return {SmStatus::UnsupportedRequest,cmd};
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::LaunchReader && (cmd==0 || cmd==11)) {
            constexpr size_t length=0x88;
            if (tiny || special) return {SmStatus::InvalidMessage,cmd};
            if (cmd==0) {
                if (descriptors || !matches(0)) return {SmStatus::InvalidMessage,cmd};
                finish(tls,token,domain,0,length,8);
            } else {
                if (descriptors!=0x100 || !matches(8)) return {SmStatus::InvalidMessage,cmd};
                const uint64_t off=word(tls,data)|(uint64_t(word(tls,data+4))<<32);
                if (off>length || destination.capacity>length-off || !output.canWrite || !output.write ||
                    !output.canWrite(guest,destination.address,destination.capacity)) return {SmStatus::InvalidMessage,cmd};
                std::array<uint8_t,length> bytes{};
                const uint32_t magic=0xc79497ca;
                std::memcpy(bytes.data(),&magic,4); bytes[4]=1;
                std::memcpy(bytes.data()+8,localUser.data(),16);
                if (destination.capacity && !output.write(guest,destination.address,bytes.data()+off,destination.capacity))
                    return {SmStatus::InvalidMessage,cmd};
                finish(tls,token,domain,0,0,0);
            }
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::ApplicationFunctions && cmd==130) {
            if (special || descriptors || !matches(0)) return {SmStatus::InvalidMessage,cmd};
            const auto h=events.copyReadable(gpuError);
            if (!h) return {SmStatus::UnsupportedRequest,cmd};
            finish(tls,token,domain,0,0,0,h);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::Account && cmd==101) {
            if (tiny || special || descriptors || !matches(16) || !session->registered) return {SmStatus::InvalidMessage,cmd};
            std::array<uint64_t,2> uid{};
            std::memcpy(uid.data(),tls.data()+data,16);
            if (!(uid[0] || uid[1]) || uid!=localUser) return {SmStatus::UnsupportedRequest,cmd};
            if (!childReply(tls,token,Kind::AccountManager,domain?handle:0)) return {SmStatus::UnsupportedRequest,cmd};
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::Account && cmd==150) {
            if (tiny || special || descriptors || !matches(0) || !session->registered)
                return {SmStatus::InvalidMessage,cmd};
            // Verified control.nacp field 0x3026 for both supported JP control archives.
            finish(tls,token,domain,0,0,1);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::Account && (cmd==100 || cmd==140)) {
            if (tiny || descriptors || !sendPid || !matches(8) || word(tls,data) || word(tls,data+4))
                return {SmStatus::InvalidMessage,cmd};
            // Associate this offline application session with the validated game process.
            session->registered=true;
            finish(tls,token,domain,0,0,0);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::Hid && cmd==0) {
            if (tiny || descriptors || !sendPid || !matches(8) || word(tls,data)!=appletResourceUserId || word(tls,data+4))
                return {SmStatus::InvalidMessage,cmd};
            if (!childReply(tls,token,Kind::HidResource,domain?handle:0)) return {SmStatus::UnsupportedRequest,cmd};
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::Hid && (cmd==11 || cmd==100 || cmd==101 || cmd==103 || cmd==104 || cmd==109)) {
            const bool extra=(cmd==100 || cmd==109);
            const size_t id=data+(extra?8:0);
            if (tiny || descriptors || !sendPid || !matches(extra?16:8) ||
                word(tls,id)!=appletResourceUserId || word(tls,id+4)) return {SmStatus::InvalidMessage,cmd};
            if (cmd==11) hid.touchActive=true;
            if (cmd==100) hid.supportedStyles=word(tls,data);
            if (cmd==103 || cmd==109) hid.npadActive=true;
            if (cmd==104) hid.npadActive=false;
            finish(tls,token,domain,0,cmd==101?hid.supportedStyles:0,cmd==101?4:0);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::HidResource && cmd==0) {
            if (tiny || special || descriptors || !matches(0)) return {SmStatus::InvalidMessage,cmd};
            const uint32_t h=hid.copy();
            if (!h) return {SmStatus::UnsupportedRequest,cmd};
            finish(tls,token,domain,0,0,0,h);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::Aoc) {
            if (tiny || (descriptors && cmd!=3)) return {SmStatus::InvalidMessage,cmd};
            if (cmd==8 || cmd==10) {
                if (sendPid!=(cmd==10) || !matches(sendPid?8:0)) return {SmStatus::InvalidMessage,cmd};
                const auto h=events.copyReadable(addonChanged);
                if (!h) return {SmStatus::UnsupportedRequest,cmd};
                finish(tls,token,domain,0,0,0,h);
            } else if (cmd==3) {
                if (!sendPid || descriptors!=0x100 || !matches(16) ||
                    (destination.capacity && (!output.canWrite || !output.canWrite(guest,destination.address,destination.capacity))))
                    return {SmStatus::InvalidMessage,cmd};
                // A list read with no registered AOC mounts writes no IDs.
                finish(tls,token,domain,0,0,4,0,word(tls,data) ? (128u|(37u<<9)) : 0u);
            } else if (cmd==2) {
                if (!sendPid || !matches(8)) return {SmStatus::InvalidMessage,cmd};
                // This process currently mounts one program image and no separate AOC images.
                finish(tls,token,domain,0,0,4);
            } else return {SmStatus::UnsupportedRequest,cmd};
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::PctlFactory) {
            if (tiny || cmd>1) return {SmStatus::UnsupportedRequest,cmd};
            if (!sendPid || descriptors || !matches(8) || word(tls,data) || word(tls,data+4))
                return {SmStatus::InvalidMessage,cmd};
            auto* child=childReply(tls,token,Kind::Pctl,domain ? handle : 0);
            if (!child) return {SmStatus::UnsupportedRequest,cmd};
            child->registered=cmd==0;
            return {SmStatus::Replied,cmd};
        }
        if (session->kind==Kind::Pctl && cmd==1) {
            if (tiny || special || descriptors || !matches(0)) return {SmStatus::InvalidMessage,cmd};
            session->registered=true;
            finish(tls,token,domain,0,0,0);
            return {SmStatus::Replied,cmd};
        }
        if (session->kind>=Kind::CommonState) return {SmStatus::UnsupportedRequest,cmd};
        if (session->kind == Kind::Apm || session->kind == Kind::ApmSession) {
            if (tiny || cmd>1) return {SmStatus::UnsupportedRequest,cmd};
            if (sendPid || descriptors) return {SmStatus::InvalidMessage,cmd};
            if (session->kind == Kind::Apm) {
                if (!matches(0)) return {SmStatus::InvalidMessage,cmd};
                if (cmd==0) {
                    const auto child=allocate(Kind::ApmSession);
                    if (!child) return {SmStatus::UnsupportedRequest,cmd};
                    success(tls,false,token,false,child);
                } else {
                    success(tls,false,token,true);
                    put(tls,32,0); // Handheld performance mode.
                }
            } else {
                if (!matches(cmd==0 ? 8 : 4)) return {SmStatus::InvalidMessage,cmd};
                const auto mode=word(tls,data);
                if (mode>=performanceConfigs.size()) return {SmStatus::UnsupportedRequest,cmd};
                if (cmd==0) {
                    const auto value=word(tls,data+4);
                    if (!((value>=0x10000 && value<=0x10002) || (value>=0x20000 && value<=0x20006) ||
                          (value>=0x92220007 && value<=0x9222000c))) return {SmStatus::UnsupportedRequest,cmd};
                    performanceConfigs[mode]=value;
                    success(tls,false,token,false);
                } else {
                    const auto value=performanceConfigs[mode];
                    success(tls,false,token,true);
                    put(tls,32,value);
                }
            }
            return {SmStatus::Replied,cmd};
        }
        if (session->kind != Kind::Manager) {
            if (tiny || cmd != 0) return {SmStatus::UnsupportedRequest, cmd};
            if (session->kind == Kind::LogService) {
                if (descriptors || !sendPid || !matches(8)) return {SmStatus::InvalidMessage,cmd};
                const uint32_t logger = allocate(Kind::Logger);
                if (!logger) return {SmStatus::UnsupportedRequest,cmd};
                success(tls,false,token,false,logger);
            } else {
                if (!descriptors || sendPid || !matches(0) || !readLogPacket(packet,guest,read))
                    return {SmStatus::InvalidMessage,cmd};
                ++packetCount;
                success(tls,false,token,false);
            }
            return {SmStatus::Replied,cmd};
        }
        if (cmd == 0) {
            if (!sendPid || !matches(tiny ? 0 : 8) || session->registered)
                return {SmStatus::InvalidMessage, cmd};
            session->registered = true;
            success(tls, tiny, token, false);
            return {SmStatus::Replied, cmd};
        }
        if (cmd != 1) return {SmStatus::UnsupportedRequest, cmd};
        if (!session->registered || sendPid || !matches(8)) return {SmStatus::InvalidMessage, cmd};
        SmReply reply{SmStatus::ServiceUnavailable, cmd};
        bool terminated = false;
        for (size_t i = 0; i < 8; ++i) {
            const uint8_t c = tls[data + i];
            if (!c) { terminated = true; continue; }
            const bool safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                              (c >= '0' && c <= '9') || c == ':' || c == '-' || c == '_' || c == '.';
            if (terminated || !safe) return {SmStatus::InvalidMessage, cmd};
            reply.service[i] = static_cast<char>(c);
        }
        if (!reply.service[0]) return {SmStatus::InvalidMessage, cmd};
        if (enforceServiceClients) {
            const std::string name(reply.service.data());
            bool permitted=false;
            for (const auto& allowed:serviceClients) {
                if (name==allowed || (!allowed.empty() && allowed.back()=='*' &&
                    !name.compare(0,allowed.size()-1,allowed,0,allowed.size()-1))) { permitted=true; break; }
            }
            if (!permitted) {
                constexpr uint32_t notAllowed=21 | (8<<9);
                if (tiny) { success(tls,true,token,false); put(tls,8,notAllowed); }
                else finish(tls,token,false,0,0,0,0,notAllowed);
                return {SmStatus::Replied,cmd};
            }
        }
        struct NamedService { std::array<char,9> name; Kind kind; };
        static constexpr NamedService available[] = {
            {{"lm"},Kind::LogService}, {{"apm"},Kind::Apm}, {{"appletOE"},Kind::AppletService},
            {{"aoc:u"},Kind::Aoc}, {{"fsp-srv"},Kind::Fsp}, {{"pctl"},Kind::PctlFactory},
            {{"hid"},Kind::Hid}, {{"acc:u0"},Kind::Account}, {{"set"},Kind::Settings}, {{"nvdrv"},Kind::NvDriver}, {{"vi:u"},Kind::ViUser}
        };
        for (const auto& named:available) {
            if (named.name!=reply.service) continue;
            const uint32_t service=allocate(named.kind);
            if (!service) return {SmStatus::UnsupportedRequest,cmd};
            success(tls,tiny,token,false,service);
            reply.status=SmStatus::Replied;
            break;
        }
        return reply;
    }

private:
    GuestSaveRoot saves;
    static uint32_t saveResult(GuestSaveStore::Status s) {
        using S=GuestSaveStore::Status;
        switch(s) {
            case S::Ok: return 0;
            case S::NotFound: case S::WrongType: return 2 | (1<<9);
            case S::Exists: return 2 | (2<<9);
            case S::Busy: return 2 | (7<<9);
            case S::NoSpace: return 2 | (37<<9);
            case S::NotMounted: return GuestFsStorage::notMounted;
            case S::InvalidPath: return 2 | (6005<<9);
            case S::NotEmpty: return 2 | (8<<9);
            case S::InvalidRange: return GuestFsStorage::outOfRange;
            case S::Corrupt: case S::Io: return GuestFsStorage::readFailure;
        }
        return GuestFsStorage::readFailure;
    }
    enum class Kind {Manager, LogService, Logger, Apm, ApmSession, Fsp, Storage, AppletService, AppletProxy, CommonState, SelfController, WindowController, AudioController, DisplayController, LibraryCreator, ApplicationFunctions, DebugFunctions, Aoc, PctlFactory, Pctl, Hid, HidResource, Account, FileSystem, File, LaunchStorage, LaunchReader, AccountManager, SaveFs, SaveFile, Settings, NvDriver, ViUser, ViDisplay, ViRelay};
    std::array<uint32_t,2> performanceConfigs{0x20003,0x20003};
    struct Session;
    static void finish(Buffer& b,uint32_t token,bool domain,uint32_t object,uint64_t scalar,size_t size,
                       uint32_t event=0,uint32_t result=0) {
        b.fill(0);
        uint32_t flags=0;
        if (event) { flags=0x80000000u; put(b,8,2); put(b,12,event); } // one copy handle
        const size_t hdr=domain?32:16;
        put(b,4,flags|uint32_t(8+(domain?4:0)+(size+3)/4+(object?1:0)));
        if (domain) put(b,16,object?1:0);
        put(b,hdr,0x4f434653); put(b,hdr+8,result); put(b,hdr+12,token);
        if (size) put(b,hdr+16,uint32_t(scalar));
        if (size>4) put(b,hdr+20,uint32_t(scalar>>32));
        if (object) put(b,hdr+16+size,object);
    }
    Session* domainObject(uint32_t owner,uint32_t id) {
        for (auto& item:sessions)
            if ((item.owner==owner || item.handle==owner) && item.objectId==id && !item.rootObjectClosed) return &item;
        return nullptr;
    }
    Session* childReply(Buffer& b,uint32_t token,Kind kind,uint32_t owner) {
        const auto h=allocate(kind);
        if (!h) return nullptr;
        if (!owner) success(b,false,token,false,h);
        else { auto* child=lookup(h); child->owner=owner; child->objectId=nextObject++; finish(b,token,true,child->objectId,0,0); }
        return lookup(h);
    }
    uint32_t allocate(Kind kind) {
        if (nextHandle == 0) return 0;
        for (auto& session : sessions) {
            if (session.handle) continue;
            session.handle = nextHandle++;
            session.kind = kind;
            return session.handle;
        }
        return 0;
    }

    struct Session { uint32_t handle = 0; Kind kind = Kind::Manager; bool registered = false; bool peerClosed = false; uint32_t owner=0,objectId=0; bool rootObjectClosed=false; uint32_t aliasOf=0; bool endpointOpen=true; uint64_t fileOffset=0,fileSize=0;
        uint32_t displayRefs=0;
        std::shared_ptr<GuestNvFiles> nv;
        std::shared_ptr<GuestSaveStore> saved; std::string savePath; uint32_t openMode=0;
    };
    uint64_t packetCount = 0;
    std::array<Session, 64> sessions{};
    static constexpr uint32_t producerId=1;
    static constexpr uint32_t displayId=1; // Single handheld 720p logical display.
    uint32_t nextObject=1;
    GuestEvents::Event appletMessages=GuestEvents::create(true);
    bool focusMessagePending=true;
    GuestTransferMemory::Reference copyrightMemory;
    bool copyrightVisible=false;
    uint64_t foregroundOwner=0,layerId=0;
    bool layerOpen=false,vsyncRequested=false;
    GuestEvents::Event displayVsync=GuestEvents::create(false);
    uint32_t terminateResult=0; bool preselectionConsumed=false;
    struct {
        bool operationNotify=false,performanceNotify=false,focusNotify=false,background=false;
        bool suspend=false,restartNotify=false,outOfFocusSuspends=false;
    } lifecycle;
    GuestEvents::Event addonChanged=GuestEvents::create(false);
    GuestEvents::Event gpuError=GuestEvents::create(false);
    GuestEvents::Event nvCtrlError=GuestEvents::create(false), nvCtrlSemaphore=GuestEvents::create(false);
    GuestEvents::Event suspensionChanged=GuestEvents::create(false);
    uint32_t nextHandle = 0x534d0001;

    Session* lookup(uint32_t handle) {
        if (handle) for (auto& session : sessions) if (session.handle == handle) return &session;
        return nullptr;
    }

    static uint32_t word(const Buffer& bytes, size_t offset) {
        return uint32_t(bytes[offset]) | (uint32_t(bytes[offset+1]) << 8) |
               (uint32_t(bytes[offset+2]) << 16) | (uint32_t(bytes[offset+3]) << 24);
    }
    static void put(Buffer& bytes, size_t offset, uint32_t value) {
        for (size_t i = 0; i < 4; ++i) bytes[offset+i] = uint8_t(value >> (i*8));
    }
    static void success(Buffer& tls, bool tiny, uint32_t token, bool pointerSize, uint32_t moveHandle = 0) {
        tls.fill(0);
        uint32_t flags = 0;
        if (moveHandle) {
            flags = 0x80000000u;
            put(tls,8,1u << 5); // A single moved guest handle.
            put(tls,12,moveHandle);
        }
        if (tiny) { put(tls, 4, flags | 1); return; } // One zero Result word.
        put(tls, 4, flags | (pointerSize ? 9 : 8));
        put(tls, 16, 0x4f434653); // SFCO, version 0 and ResultSuccess.
        put(tls, 28, token);
    }
};
} // namespace pjdv
