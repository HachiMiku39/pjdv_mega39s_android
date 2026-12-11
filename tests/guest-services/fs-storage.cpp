#include "../../app/src/main/cpp/GuestServiceManager.hpp"
#include <cassert>
#include <cstring>
#include <fstream>
#include <filesystem>
#include <iterator>
#include <vector>

using namespace pjdv;
using Message=GuestServiceManager::Buffer;
static constexpr uint64_t destination=0x7100000700;

template<class Bytes> void put(Bytes& b,size_t at,uint64_t x,unsigned n=4) {
    for (unsigned i=0;i<n;++i) b[at+i]=uint8_t(x>>(i*8));
}
template<class Bytes> uint64_t get(const Bytes& b,size_t at,unsigned n=4) {
    uint64_t x=0;
    for (unsigned i=0;i<n;++i) x|=uint64_t(b[at+i])<<(i*8);
    return x;
}
Message message(uint32_t cmd,uint32_t obj=0,bool pid=false,const std::vector<uint64_t>& args={},
                bool receive=false,uint64_t capacity=0) {
    Message m{};
    put(m,0,4u | (receive?1u<<24:0));
    put(m,4,(pid?0x80000000u:0) | (8u+(obj?4:0)+2*args.size()));
    size_t raw=pid?20:8;
    if (pid) put(m,8,1);
    if (receive) {
        put(m,raw,capacity); put(m,raw+4,destination);
        put(m,raw+8,1 | ((destination>>32&15)<<28) | ((destination>>36)<<2) | ((capacity>>32)<<24));
        raw+=12;
    }
    size_t hdr=(raw+15)&~size_t(15);
    if (obj) {
        put(m,hdr,1u | ((16+args.size()*8)<<16)); put(m,hdr+4,obj);
        hdr+=16;
    }
    put(m,hdr,0x49434653); put(m,hdr+8,cmd);
    for (size_t i=0;i<args.size();++i) put(m,hdr+16+8*i,args[i],8);
    return m;
}
uint32_t moved(const Message& m) {
    assert(get(m,8)==0x20 && get(m,4)>>31);
    return get(m,12);
}
struct Memory {
    std::vector<uint8_t> target;
    size_t writes=0;
    static bool writable(void* ptr,uint64_t at,uint64_t len) {
        auto& m=*static_cast<Memory*>(ptr);
        return at>=destination && at-destination<=m.target.size() && len<=m.target.size()-(at-destination);
    }
    static bool write(void* ptr,uint64_t at,const uint8_t* src,size_t len) {
        assert(writable(ptr,at,len));
        auto& m=*static_cast<Memory*>(ptr);
        assert(len<=32768); ++m.writes;
        std::memcpy(m.target.data()+(at-destination),src,len);
        return true;
    }
    static bool read(void* ptr,uint64_t at,uint8_t* dest,size_t len) {
        if(!writable(ptr,at,len)) return false;
        auto& m=*static_cast<Memory*>(ptr);
        std::memcpy(dest,m.target.data()+at-destination,len); return true;
    }
};

Message saveCmd(uint32_t id,uint32_t object,int desc,size_t bufferBytes,const std::vector<uint8_t>& arguments={}) {
    Message m{}; put(m,0,6u | uint32_t(desc)<<16); put(m,4,12+arguments.size()/4);
    size_t raw=8;
    if(desc==1) {
        put(m,raw,uint32_t(bufferBytes<<16 | ((destination>>32&15)<<12) | ((destination>>36&63)<<6)));
        put(m,raw+4,destination); raw+=8;
    } else if(desc) {
        put(m,raw,bufferBytes); put(m,raw+4,destination);
        put(m,raw+8,1 | ((destination>>32&15)<<28) | ((destination>>36)<<2)); raw+=12;
    }
    const size_t hdr=(raw+15)&~size_t(15);
    put(m,hdr,1u|((16+arguments.size())<<16)); put(m,hdr+4,object);
    put(m,hdr+16,0x49434653); put(m,hdr+20,1); put(m,hdr+24,id);
    std::copy(arguments.begin(),arguments.end(),m.begin()+hdr+32);
    return m;
}
void verifySaveIpc() {
    char path[]="/tmp/pjdv-save-ipc-XXXXXX"; assert(mkdtemp(path));
    int base=open(path,O_DIRECTORY|O_RDONLY);
    for(bool first : {true,false}) {
        GuestServiceManager s;
        s.localUser={1,2}; assert(s.attachSaveRoot(base,false));
        auto sm=s.connect({'s','m',':',0}); auto m=message(0,0,true,{0}); assert(s.request(sm,m).status==SmStatus::Replied);
        uint64_t name=0; std::memcpy(&name,"fsp-srv",7);
        m=message(1,0,false,{name}); assert(s.request(sm,m).status==SmStatus::Replied);
        auto h=moved(m); m=message(0); put(m,0,5); assert(s.request(h,m).status==SmStatus::Replied);
        const uint32_t fsp=get(m,32); m=message(1,fsp,true,{0}); assert(s.request(h,m).status==SmStatus::Replied);
        Memory memory{std::vector<uint8_t>(32768)};
        auto send=[&](Message r) {
            assert(s.request(h,r,&memory,Memory::read,{Memory::writable,Memory::write}).status==SmStatus::Replied);
            assert(get(r,40)==0); return r;
        };
        auto attr=std::vector<uint8_t>(72); attr[0]=1; attr[16]=1; attr[24]=2; attr[40]=1;
        auto wrong=attr; wrong[16]=7;
        auto bad=saveCmd(51,fsp,0,0,wrong); assert(s.request(h,bad).status==SmStatus::UnsupportedRequest);
        m=send(saveCmd(51,fsp,0,0,attr)); const uint32_t fs=get(m,48);
        std::memcpy(memory.target.data(),"/save.bin",10);
        if(first) {
            auto create=std::vector<uint8_t>(16); create[8]=4;
            send(saveCmd(0,fs,1,10,create));
        }
        auto mode=std::vector<uint8_t>(4); mode[0]=first?3:1;
        m=send(saveCmd(8,fs,1,10,mode)); const uint32_t file=get(m,48);
        auto io=std::vector<uint8_t>(24); io[16]=4;
        if(first) {
            std::memcpy(memory.target.data(),"ABCD",4);
            io[0]=1; send(saveCmd(1,file,0x10,4,io)); io[0]=0;
            bad=saveCmd(10,fs,0,0); assert(s.request(h,bad).status==SmStatus::Replied && get(bad,40));
        }
        std::fill_n(memory.target.begin(),4,0); m=send(saveCmd(0,file,0x100,4,io));
        assert(get(m,48,8)==4 && !std::memcmp(memory.target.data(),"ABCD",4));
        m={}; put(m,0,4); put(m,4,8); put(m,16,2); put(m,20,file);
        assert(s.request(h,m).status==SmStatus::Replied);
        send(saveCmd(10,fs,0,0));
    }
    close(base); std::filesystem::remove_all(path);
}

// Construct a one-file RomFS; file contents are arbitrary private test input.
static constexpr size_t payload=0x200;
void attach(GuestReadOnlyImage& image,const std::vector<uint8_t>& data) {
    const size_t dirHash=(payload+data.size()+3)&~size_t(3), dirTable=dirHash+4,
                 fileHash=dirTable+24, fileTable=fileHash+4;
    std::vector<uint8_t> bytes(fileTable+36);
    const uint64_t fields[]={80,dirHash,4,dirTable,24,fileHash,4,fileTable,36,payload};
    for (size_t i=0;i<10;++i) put(bytes,i*8,fields[i],8);
    put(bytes,dirTable+4,UINT32_MAX); put(bytes,dirTable+8,UINT32_MAX); put(bytes,dirTable+16,UINT32_MAX);
    put(bytes,fileTable+4,UINT32_MAX); put(bytes,fileTable+16,data.size(),8);
    put(bytes,fileTable+24,UINT32_MAX); put(bytes,fileTable+28,4);
    std::memcpy(bytes.data()+fileTable+32,"test",4);
    std::copy(data.begin(),data.end(),bytes.begin()+payload);
    char path[]="/tmp/pjdv-romfs-test-XXXXXX";
    int fd=mkstemp(path); assert(fd>=0);
    size_t sent=0;
    while(sent<bytes.size()) {
        const auto n=write(fd,bytes.data()+sent,bytes.size()-sent);
        assert(n>0); sent+=size_t(n);
    }
    close(fd); fd=open(path,O_RDONLY); unlink(path);
    assert(fd>=0 && image.attach(fd)); close(fd);
}
void run(bool domain,const std::vector<uint8_t>& payloadData) {
    GuestServiceManager server;
    const uint32_t sm=server.connect({'s','m',':',0});
    auto m=message(0,0,true,{0}); assert(server.request(sm,m).status==SmStatus::Replied);
    uint64_t name=0; std::memcpy(&name,"fsp-srv",7);
    m=message(1,0,false,{name}); assert(server.request(sm,m).status==SmStatus::Replied);
    const uint32_t fs=moved(m);
    uint32_t root=0;
    if (domain) {
        m=message(0); put(m,0,5);
        assert(server.request(fs,m).status==SmStatus::Replied); root=get(m,32); assert(root);
    }
    const size_t header=domain?32:16;
    m=message(200,root); assert(server.request(fs,m).status==SmStatus::InvalidMessage);
    m=message(1,root,true,{0}); assert(server.request(fs,m).status==SmStatus::Replied);
    m=message(200,root); assert(server.request(fs,m).status==SmStatus::Replied);
    assert(get(m,header+8)==GuestFsStorage::notMounted);
    attach(server.romFs,payloadData);
    m=message(200,root); assert(server.request(fs,m).status==SmStatus::Replied);
    const uint32_t storage=domain?fs:moved(m), object=domain?uint32_t(get(m,header+16)):0;
    if (domain) assert(object && object!=root && get(m,16)==1);
    m=message(4,object); assert(server.request(storage,m).status==SmStatus::Replied);
    assert(get(m,header+16,8)==server.romFs.size());
    Memory mem{std::vector<uint8_t>(payloadData.size()+1,0xa7)};
    GuestFsWriter out{Memory::writable,Memory::write};
    m=message(0,object,false,{payload,payloadData.size()},true,payloadData.size());
    assert(server.request(storage,m,&mem,nullptr,out).status==SmStatus::Replied);
    assert(!get(m,header+8) && server.storage.bytes==payloadData.size() && server.storage.requests==1);
    assert(mem.writes==(payloadData.size()+32767)/32768 && mem.target.back()==0xa7);
    assert(std::equal(payloadData.begin(),payloadData.end(),mem.target.begin()));
    for (const auto& pair : {std::make_pair(UINT64_MAX,GuestFsStorage::invalidOffset),
                              std::make_pair(server.romFs.size(),GuestFsStorage::outOfRange)}) {
        m=message(0,object,false,{pair.first,4},true,4);
        assert(server.request(storage,m,&mem,nullptr,out).status==SmStatus::Replied && get(m,header+8)==pair.second);
    }
    m=message(0,object,false,{0,2},true,1);
    assert(server.request(storage,m,&mem,nullptr,out).status==SmStatus::Replied && get(m,header+8)==GuestFsStorage::invalidSize);
    m=message(0,object,false,{0,2},true,mem.target.size()+1);
    auto orig=m;
    assert(server.request(storage,m,&mem,nullptr,out).status==SmStatus::InvalidMessage && m==orig);
    m=message(0,object,false,{0,2},true,2); m[16]=(m[16]&~3)|2;
    assert(server.request(storage,m,&mem,nullptr,out).status==SmStatus::InvalidMessage);
    m=message(0,object,false,{0,2}); assert(server.request(storage,m).status==SmStatus::InvalidMessage);
    m=message(1,object); assert(server.request(storage,m).status==SmStatus::UnsupportedRequest);
    assert(server.storage.requests==1 && server.storage.bytes==payloadData.size());
    m=message(0,object,false,{server.romFs.size(),0},true,0);
    assert(server.request(storage,m).status==SmStatus::Replied && get(m,header+8)==0);
    m=message(2,root); assert(server.request(fs,m).status==SmStatus::Replied);
    const uint32_t volume=domain?fs:moved(m), volumeId=domain?get(m,header+16):0;
    std::string path="/test";
    auto readPath=+[](void* value,uint64_t at,uint8_t* out,size_t n) {
        if (at!=0x70001000 || n!=0x301) return false;
        std::memset(out,0,n);
        auto& p=*static_cast<std::string*>(value);
        std::memcpy(out,p.c_str(),p.size()+1);
        return true;
    };
    auto pathMessage=[&](uint32_t cmd) {
        Message b{};
        put(b,0,0x10004); put(b,4,8+(domain?4:0)+(cmd==8?1:0));
        put(b,8,0x301u<<16); put(b,12,0x70001000);
        if (domain) { put(b,16,1u|((cmd==8?20u:16u)<<16)); put(b,20,volumeId); }
        put(b,header,0x49434653); put(b,header+8,cmd);
        if (cmd==8) put(b,header+16,1);
        return b;
    };
    m=pathMessage(7); assert(server.request(volume,m,&path,readPath).status==SmStatus::Replied);
    assert(!get(m,header+8) && get(m,header+16)==1);
    m=pathMessage(8); assert(server.request(volume,m,&path,readPath).status==SmStatus::Replied);
    assert(!get(m,header+8) && server.openedResourceFiles==1);
    const uint32_t file=domain?fs:moved(m), fileId=domain?get(m,header+16):0;
    m=message(4,fileId); assert(server.request(file,m).status==SmStatus::Replied);
    assert(get(m,header+16,8)==payloadData.size());
    if (payloadData.size()>=2) {
        m=message(0,fileId,false,{0,payloadData.size()-2,4},true,4);
        assert(server.request(file,m,&mem,nullptr,out).status==SmStatus::Replied);
        assert(!get(m,header+8) && get(m,header+16,8)==2);
        assert(mem.target[0]==payloadData[payloadData.size()-2] && mem.target[1]==payloadData.back());
    }
    path="/missing"; m=pathMessage(8); assert(server.request(volume,m,&path,readPath).status==SmStatus::Replied);
    assert(get(m,header+8)==0x202);
    m=message(2); put(m,0,7); // CMIF CloneCurrentObject with context
    assert(server.request(fs,m).status==SmStatus::Replied);
    auto clone=moved(m); assert(clone && clone!=fs);
    m=message(2); put(m,0,5);
    assert(server.request(clone,m).status==SmStatus::Replied);
    auto sibling=moved(m); assert(sibling!=clone && sibling!=fs);
    assert(server.close(fs));
    if (domain) {
        m=message(4,object);
        assert(server.request(clone,m).status==SmStatus::Replied && get(m,header+16)==server.romFs.size());
    } else {
        m=message(200); assert(server.request(clone,m).status==SmStatus::Replied);
    }
    GuestServiceManager::Buffer closed{}; put(closed,0,2);
    assert(server.request(clone,closed).status==SmStatus::SessionClosed);
    m=message(200,root); assert(server.request(sibling,m).status==SmStatus::Replied);
    assert(server.close(clone) && server.close(sibling));
    m=message(4,object);
    assert(server.request(storage,m).status==(domain?SmStatus::InvalidHandle:SmStatus::Replied));
}
int main(int argc,char** argv) {
    verifySaveIpc();
    std::vector<uint8_t> data;
    if (argc==2) {
        std::ifstream f(argv[1],std::ios::binary);
        assert(f); data.assign(std::istreambuf_iterator<char>(f),{});
    } else {
        data.resize(93001);
        for (size_t i=0;i<data.size();++i) data[i]=uint8_t((i*41)^(i>>8));
    }
    assert(!data.empty());
    run(false,data); run(true,data);
}
