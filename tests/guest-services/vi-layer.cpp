#include "../../app/src/main/cpp/GuestViLayer.hpp"
#include "../../app/src/main/cpp/GuestViConsumer.hpp"
#include <cassert>
#include <cstdio>
#include <vector>

using Layer=pjdv::GuestViLayer;
using Bytes=std::vector<uint8_t>;
static uint32_t word(const uint8_t* p){uint32_t v; std::memcpy(&v,p,4); return v;}
static void put(uint8_t* p,uint32_t v){std::memcpy(p,&v,4);}
static Bytes words(std::initializer_list<uint32_t> w){Bytes b(w.size()*4); if(!b.empty())std::memcpy(b.data(),w.begin(),b.size());return b;}
static Bytes parcel(Bytes body) {
    auto b=words({0,16,0,0,0x100,34});
    for(char c:std::string("android.gui.IGraphicBufferProducer")){ b.push_back(uint8_t(c)); b.push_back(0); }
    do {b.push_back(0);} while(b.size()%4);
    b.insert(b.end(),body.begin(),body.end());
    put(b.data(),uint32_t(b.size()-16));put(b.data()+12,uint32_t(b.size()));return b;
}
static Bytes invoke(Layer& layer,uint32_t code,Bytes body,size_t cap=1024) {
    auto in=parcel(std::move(body)); Bytes out(cap);
    auto n=layer.transact(1,code,0,in.data(),in.size(),out.data(),cap);
    out.resize(n); return out;
}
int main() {
    Layer l;
    auto window=Layer::nativeWindow(13); assert(word(window.data()+24)==13 && word(window.data()+12)==0x38);
    assert(!l.adjustRef(0,1,1) && !l.adjustRef(1,-1,1) && l.adjustRef(1,1,0) && l.adjustRef(1,1,1));
    auto connect=words({0,1,1});
    assert(invoke(l,10,connect,16).empty());
    assert(invoke(l,10,connect).size()==36 && !l.bufferAvailable->load());
    auto bad=parcel(connect); bad[26]=0; std::array<uint8_t,100> scratch{};
    assert(!l.transact(1,10,0,bad.data(),bad.size(),scratch.data(),scratch.size()));
    assert(word(invoke(l,9,words({6})).data()+16)==1280 && invoke(l,37,{}).empty());
    auto image=words({0,1,Layer::bufferBytes,0}); image.resize(16+Layer::bufferBytes);
    auto* b=image.data()+16;
    put(b,0x47424652);put(b+4,1280);put(b+8,720);put(b+12,1280);
    put(b+16,1);put(b+20,0xb00);put(b+36,(Layer::bufferBytes-40)/4);put(b+44,12);
    put(b+52,0xdaffcaff);put(b+84,1);put(b+120,4096);put(b+148,0x384000);
    put(b+68,1);put(b+92,1280);put(b+96,720);put(b+100,0x00532120);put(b+104,1);put(b+112,5120);
    assert(invoke(l,14,image).empty());
    auto allocation=std::make_shared<pjdv::GuestNvIoctl::Backing>(pjdv::GuestNvIoctl::Backing{12,0x1a00000,0x400000});
    std::weak_ptr<const pjdv::GuestNvIoctl::Backing> weak=allocation;
    l.retainBuffer=[&](const Layer::Buffer& i) -> pjdv::GuestNvIoctl::BufferRef {
        return i.mapId==12 && i.offset+i.planeBytes<=allocation->size ? allocation : nullptr;
    };
    assert(invoke(l,14,image).size()==16 && l.bufferAvailable->load());
    allocation.reset();
    auto demand=words({1,1280,720,1,0x300});
    auto grab=invoke(l,3,demand);assert(grab.size()==72 && word(grab.data()+16)==0 && !l.bufferAvailable->load());
    assert(static_cast<int32_t>(word(invoke(l,3,demand).data()+24))==-11);
    auto request=invoke(l,1,words({0}));
    assert(request.size()==32+Layer::bufferBytes && !std::memcmp(request.data()+28,b,Layer::bufferBytes));
    auto queued=words({0,84,0});queued.resize(96);put(queued.data()+60,1);put(queued.data()+64,8);put(queued.data()+68,35);
    assert(invoke(l,7,queued).size()==36 && !l.bufferAvailable->load());
    Layer::Frame frame;
    assert(!l.acquire({},frame));
    assert(l.acquire([](uint32_t id,uint32_t value){return id==8 && value==35;},frame));
    assert(frame.slot==0 && frame.allocation->handle==12 && frame.buffer.offset==4096);
    Layer::Fence release{1,{{9,77}}};
    assert(!l.release(frame.slot,frame.sequence+1,release) && l.release(frame.slot,frame.sequence,release));
    assert(l.bufferAvailable->load());
    grab=invoke(l,3,demand);
    assert(word(grab.data()+32)==1 && word(grab.data()+36)==9 && word(grab.data()+40)==77);
    auto cancel=words({0,36,0});cancel.resize(48);
    assert(invoke(l,8,cancel).size()==16);
    pjdv::GuestViConsumer consumer;
    pjdv::GuestNvnDispatch::Present fromGame{17,18,19,1,{},l.latestSequence()};
    grab=invoke(l,3,demand);
    assert(!word(grab.data()+16) && invoke(l,1,words({0})).size()==32+Layer::bufferBytes);
    assert(invoke(l,7,queued).size()==36);
    const auto sequence=l.latestSequence();
    const pjdv::GuestViConsumer::Backing backing{0x1a01000,0x384000};
    auto fence=[](uint32_t id,uint32_t value){return id==8 && value==35;};
    GuestDisplayReceipt receipt;
    unsigned accepted=0;
    auto receive=[&](const auto& p,const GuestDisplayReceipt& r){assert(p.index==1);receipt=r;++accepted;return true;};
    consumer.observe(fromGame,backing,sequence+1);
    consumer.pump(l,fence,receive);assert(!accepted);
    consumer.observe(fromGame,pjdv::GuestViConsumer::Backing{0x1a00000,0x384000},sequence);
    consumer.pump(l,fence,receive);assert(!accepted);
    consumer.observe(fromGame,backing,sequence);
    consumer.pump(l,{},receive);assert(!accepted);
    consumer.pump(l,fence,[](const auto&,const auto&){return false;});
    assert(l.readyFrame(fence) && !l.bufferAvailable->load());
    consumer.pump(l,fence,receive);consumer.pump(l,fence,receive);
    assert(accepted==1 && !l.readyFrame(fence) && !l.bufferAvailable->load() && consumer.submitted==1);
    receipt->store(true,std::memory_order_release);
    consumer.pump(l,fence,receive);
    assert(l.bufferAvailable->load() && consumer.completed==1 && accepted==1);
    assert(!weak.expired() && invoke(l,14,words({0,0})).size()==16);
    frame={};assert(weak.expired() && !l.bufferAvailable->load());
    auto disconnect=invoke(l,11,words({1}));assert(disconnect.size()==20 && !word(disconnect.data()+16));
    std::puts("VI parcels, slot states, native allocation lifetime, acquire and release fences passed.");
}
