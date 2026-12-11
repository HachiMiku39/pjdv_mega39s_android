#pragma once

#include "GuestTransferMemory.hpp"
#include "GuestGpuAddressSpace.hpp"
#include "GuestNvChannel.hpp"
#include <array>
#include <cstdint>
#include <string_view>

namespace pjdv {

struct GuestNvBacking { uint32_t handle; uint64_t address,size; };

enum class NvDevice { None, NvMap, CtrlGpu, AsGpu, Channel, Ctrl };

// One guest nvdrv client. File descriptors only identify in-process devices.
class GuestNvFiles {
public:
    struct Ids { uint32_t nextFd=1, nextSyncpoint=1; };
    explicit GuestNvFiles(std::shared_ptr<Ids> processIds=std::make_shared<Ids>()):ids(std::move(processIds)) {}
    using GpuSpace=GuestGpuAddressSpace<GuestNvBacking>;
    GuestTransferMemory::Reference workMemory;
    uint64_t appletId=0;
    bool firmwareMarginRequested=false;
    static NvDevice identify(std::string_view name) {
        if (name=="/dev/nvmap") return NvDevice::NvMap;
        if (name=="/dev/nvhost-ctrl-gpu") return NvDevice::CtrlGpu;
        if (name=="/dev/nvhost-as-gpu") return NvDevice::AsGpu;
        if (name=="/dev/nvhost-gpu") return NvDevice::Channel;
        if (name=="/dev/nvhost-ctrl") return NvDevice::Ctrl;
        return NvDevice::None;
    }
    uint32_t open(NvDevice device) {
        if (device==NvDevice::None || !workMemory || ids->nextFd==UINT32_MAX || (device==NvDevice::Channel && ids->nextSyncpoint>191)) return 0;
        for (auto& file:files) {
            if (file.id) continue;
            file={ids->nextFd++,device,{},{}};
            if (device==NvDevice::Channel) file.channel=std::make_shared<GuestNvChannel>(ids->nextSyncpoint++);
            if (device==NvDevice::AsGpu) file.space=std::make_shared<GpuSpace>();
            return file.id;
        }
        return 0;
    }
    NvDevice lookup(uint32_t id) const {
        for (const auto& f:files) if (f.id==id) return f.device;
        return NvDevice::None;
    }
    std::shared_ptr<GuestNvChannel> channel(uint32_t id) const {
        for (const auto& f:files) if (id && f.id==id) return f.channel;
        return {};
    }
    bool fenceReached(uint32_t id,uint32_t value) const {
        for (const auto& f:files) {
            if (f.channel && f.channel->hasFifo() && f.channel->fenceId()==id)
                return int32_t(f.channel->fenceValue()-value)>=0;
        }
        return false;
    }
    std::shared_ptr<GpuSpace> addressSpace(uint32_t id) const {
        for (const auto& f:files) if (id && f.id==id) return f.space;
        return {};
    }
    bool bindChannel(uint32_t as,uint32_t channel) {
        if (lookup(as)!=NvDevice::AsGpu || lookup(channel)!=NvDevice::Channel) return false;
        auto space=addressSpace(as);
        for (auto& f:files) if (f.id==channel && !f.space && space) { f.space=space; return true; }
        return false;
    }
    bool close(uint32_t id) {
        if (!id) return false;
        for (auto& f:files) if (f.id==id) {f={}; return true;}
        return false;
    }
private:
    struct File {uint32_t id=0; NvDevice device=NvDevice::None; std::shared_ptr<GpuSpace> space; std::shared_ptr<GuestNvChannel> channel;};
    std::array<File,64> files{};
    std::shared_ptr<Ids> ids;
};
}
