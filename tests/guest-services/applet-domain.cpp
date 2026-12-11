#include "../../app/src/main/cpp/GuestServiceManager.hpp"
#include <cassert>
#include <cstring>
#include <vector>

using Server=pjdv::GuestServiceManager;
using Buffer=Server::Buffer;
static void put(Buffer& b,size_t p,uint32_t n) { std::memcpy(b.data()+p,&n,4); }
static uint32_t get(const Buffer& b,size_t p) { uint32_t n;std::memcpy(&n,b.data()+p,4);return n; }
static Buffer command(uint32_t cmd,std::vector<uint8_t> data={},uint32_t object=0,uint32_t flags=0,bool control=false) {
    Buffer b{};
    const size_t raw=flags==3?24:flags==2?16:(flags==1 || flags==4)?20:8;
    const size_t header=(raw+15)&~size_t(15),cmif=header+(object?16:0);
    const size_t words=(32+(object?16:0)+data.size()+3)/4;
    put(b,0,control?5:6); put(b,4,uint32_t(words)|(flags?0x80000000:0));
    if (flags) put(b,8,flags);
    if (flags==3) put(b,20,0xffff8001);
    if (object) { put(b,header,1u|(uint32_t(16+data.size())<<16));put(b,header+4,object); }
    put(b,cmif,0x49434653);put(b,cmif+4,control?0:1);put(b,cmif+8,cmd);
    std::copy(data.begin(),data.end(),b.begin()+cmif+16);
    return b;
}
static void replied(Server& s,uint32_t h,Buffer& m) { assert(s.request(h,m).status==pjdv::SmStatus::Replied); }
int main() {
    Server s;
    uint32_t sm=s.connect({'s','m',':',0});
    auto m=command(0,std::vector<uint8_t>(8),0,1); replied(s,sm,m);
    s.serviceClients={"appletOE","pctl"}; s.enforceServiceClients=true;
    std::vector<uint8_t> name(8);
    std::memcpy(name.data(),"pctl:s",6);m=command(1,name);replied(s,sm,m);assert(get(m,24)==0x1015);
    std::memcpy(name.data(),"appletOE",8);m=command(1,name);replied(s,sm,m);uint32_t app=get(m,12);assert(app);
    m=command(0,{},0,0,true);replied(s,app,m);uint32_t root=get(m,32);assert(root);
    m=command(0,std::vector<uint8_t>(8),root,1);
    assert(s.request(app,m).status==pjdv::SmStatus::InvalidMessage);
    m=command(0,std::vector<uint8_t>(8),root,3);replied(s,app,m);
    uint32_t proxy=get(m,48);assert(proxy && proxy!=root);
    m=command(1,{},proxy);replied(s,app,m);uint32_t self=get(m,48);
    m=command(13,{1,0,1},self);replied(s,app,m);
    m=command(13,{1,2,0},self);assert(s.request(app,m).status==pjdv::SmStatus::InvalidMessage);
    m=command(2,{},proxy);replied(s,app,m);uint32_t window=get(m,48);
    m=command(1,{},window);replied(s,app,m);assert(get(m,48)==Server::appletResourceUserId);
    m=command(10,{},window);replied(s,app,m);
    m=command(20,{},proxy);replied(s,app,m);const uint32_t funcs=get(m,48);
    m=command(1,{2,0,0,0},funcs);replied(s,app,m);assert(get(m,40)==0x480);
    s.localUser={18,22};
    m=command(1,{2,0,0,0},funcs);replied(s,app,m);const uint32_t launch=get(m,48);assert(launch);
    m=command(1,{2,0,0,0},funcs);replied(s,app,m);assert(get(m,40)==0x480);
    m=command(0,{},launch);replied(s,app,m);const uint32_t reader=get(m,48);
    m=command(0,{},reader);replied(s,app,m);assert(get(m,48)==0x88);
    m=command(21,{},funcs);replied(s,app,m);assert(get(m,48)==0x616a);
    s.preferredLanguage=Server::Language::TraditionalChinese;
    m=command(21,{},funcs);replied(s,app,m);assert(get(m,48)==0x616a); // No language assets mounted.
    auto arguments=std::vector<uint8_t>(16);
    const uint32_t size=0x3c0000,width=1280,height=720;
    std::memcpy(arguments.data(),&width,4);std::memcpy(arguments.data()+4,&height,4);
    std::memcpy(arguments.data()+8,&size,4);
    m=command(100,arguments,funcs,2);
    assert(s.request(app,m).status==pjdv::SmStatus::InvalidHandle);
    auto h=s.transfers.create(0x500000,size,0);assert(h);
    m=command(100,arguments,self,2);put(m,12,h);
    assert(s.request(app,m).status==pjdv::SmStatus::InvalidMessage);
    m=command(100,arguments,funcs,2);put(m,12,h);replied(s,app,m);
    assert(s.transfers.close(h)); s.transfers.collect([](const auto&) { assert(false); });
    m=command(102,{1},funcs);replied(s,app,m);
    m=command(102,{2},funcs);assert(s.request(app,m).status==pjdv::SmStatus::InvalidMessage);
    m=command(40,{},self);replied(s,app,m);uint32_t layer=get(m,48);assert(layer);
    assert(!s.needsDisplayTicks());
    s.serviceClients.push_back("vi:u");
    std::fill(name.begin(),name.end(),0);std::memcpy(name.data(),"vi:u",4);
    m=command(1,name);replied(s,sm,m);const auto vi=get(m,12);
    m=command(0,std::vector<uint8_t>(4));replied(s,vi,m);const auto display=get(m,12);
    auto title=std::vector<uint8_t>(64);std::memcpy(title.data(),"Default",7);
    m=command(1010,title);replied(s,display,m);auto id=get(m,32);
    auto displayArg=std::vector<uint8_t>(8);std::memcpy(displayArg.data(),&id,4);
    m=command(5202,displayArg);replied(s,display,m);auto tick=s.events.reference(get(m,12));
    assert(tick && !tick->load() && s.needsDisplayTicks());
    s.onDisplayTick();assert(tick->load());
    m=command(1020,displayArg);replied(s,display,m);
    assert(s.close(app));
}
