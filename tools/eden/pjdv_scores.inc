// M39 JP 1.0.9 only. No changes to sys.dat's layout, original game files,
// or the diagnostic process. A session owns one immutable profile.
#include <mutex>
#include <fcntl.h>
#include <unistd.h>
namespace PjdvScores {
namespace fs = std::filesystem;
constexpr size_t row=4596, headerSize=112;
constexpr u32 stub=0x9fad40;
static std::mutex gate;
static std::vector<jint> ids;
static fs::path file;
static std::string domain;
static u64 shadow=0;
static u32 written=0;
static bool attached=false,unlockRows=false;
static std::array<u8,52> controls{};
extern "C" JNIEXPORT jboolean JNICALL Java_org_pjdv_android_M39SongProfiles_attach(
    JNIEnv* env,jclass,jstring key) {
    using namespace Common::FS;
    std::scoped_lock lock(gate);
    if(attached || !key || PjdvAutoPlay::mode()!=PjdvAutoPlay::Mode::Normal)return false;
    const char* chars=env->GetStringUTFChars(key,nullptr);
    if(!chars)return false;
    std::string token(chars);
    env->ReleaseStringUTFChars(key,chars);
    const auto home=GetEdenPath(EdenPath::EdenDir);
    auto save=home/"nand";
    if(!token.empty()){
        if(token.size()!=64 || token.find_first_not_of("0123456789abcdef")!=std::string::npos)return false;
        auto dir=home/"PjdvMods"/"profiles"/token;
        save=dir/"nand";
        std::error_code ec;
        if(fs::canonical(save,ec)!=save || ec)return false;
        SetEdenPath(EdenPath::SaveDir,save);
        file=dir/"pjdv-scores.v1";
    }
    if(GetEdenPath(EdenPath::SaveDir)!=save)return false;
    domain=token;
    attached=true;
    return true;
}
extern "C" JNIEXPORT jboolean JNICALL Java_org_pjdv_android_M39SongProfiles_bindRows(
    JNIEnv* env,jclass,jintArray numbers,jbyteArray buttons,jboolean unlock) {
    std::scoped_lock lock(gate);
    if(!attached || domain.empty() || !numbers || !buttons || shadow || !ids.empty())return false;
    auto count=env->GetArrayLength(numbers);
    if(count>2048 || env->GetArrayLength(buttons)!=52)return false;
    env->GetByteArrayRegion(buttons,0,52,reinterpret_cast<jbyte*>(controls.data()));
    if(env->ExceptionCheck())return false;
    std::vector<jint> sorted(count);
    if(count)env->GetIntArrayRegion(numbers,0,count,sorted.data());
    if(env->ExceptionCheck())return false;
    int last=0;
    for(int id:sorted){if(id<=last || id>=24576)return false;last=id;}
    ids=std::move(sorted);
    unlockRows=unlock;
    return true;
}
// Grow the main image once, before the loader zero-fills BSS. A resize
// after BSS initialization can transiently copy an entire multi-GB image.
static u32 extraPages(){
    return static_cast<u32>((ids.size()*row+4+4095)&~size_t{4095});
}
static bool reserveMain(Kernel::CodeSet& set,u32 size){
    std::scoped_lock lock(gate);
    if(ids.empty())return true;
    const u32 grow=2*extraPages();
    if(size>UINT32_MAX-grow || size<set.memory.size())return false;
    set.memory.reserve(size+grow);
    return true;
}
static bool digest(std::span<const u8> src,u8* dst){
    unsigned n=0;
    return EVP_Digest(src.data(),src.size(),dst,&n,EVP_sha256(),nullptr)==1 && n==32;
}
static bool verifyRows(const u8* rows){
    for(size_t i=0;i<ids.size();i++)
        if(std::memcmp(rows+i*row,&ids[i],4)!=0)return false;
    return true;
}
static bool makeHeader(const u8* rows,u8* out){
    std::memset(out,0,headerSize);
    std::memcpy(out,"PJSAND1",8);
    u32 count=static_cast<u32>(ids.size());
    std::memcpy(out+8,&count,4);
    std::memcpy(out+16,domain.data(),64);
    return verifyRows(rows) && digest({rows,ids.size()*row},out+80);
}
static bool restore(u8* rows){
    int fd=open(file.c_str(),O_RDONLY|O_NOFOLLOW|O_NONBLOCK|O_CLOEXEC);
    if(fd<0){
        if(errno!=ENOENT)return false;
        for(size_t i=0;i<ids.size();i++){
            u8* p=rows+i*row;
            std::memset(p,0,row);
            std::memcpy(p,&ids[i],4);
            for(int d=0;d<15;d++){p[288+d*288]=1;p[289+d*288]=unlockRows;}
            std::memcpy(p+4544,controls.data(),controls.size());
            for(int j=0;j<6;j++)std::memset(p+4328+j*28,255,24);
            p[4500]=p[4510]=1;
        }
        return true;
    }
    const auto readAll=[&](u8* out,size_t size){
        while(size){
            auto n=read(fd,out,size);
            if(n<0 && errno==EINTR)continue;
            if(n<=0)return false;
            out+=n;size-=n;
        }
        return true;
    };
    u8 hdr[headerSize],expected[headerSize],b;
    bool ok=readAll(hdr,sizeof hdr) && readAll(rows,ids.size()*row) &&
        read(fd,&b,1)==0 && makeHeader(rows,expected) && !std::memcmp(hdr,expected,headerSize);
    close(fd);
    return ok;
}
// The Switch selector indexes digits from the right but pads on the
// wrong side below 1%. Keep the native sentinel and all full-width values.
// Install only after checking the layout, with a slot separate from both
// the score table helpers and the diagnostic AutoPlay routine.
static bool selectorDigits(std::span<u8> image){
    constexpr u32 site=0x886dcc, formatter=0x21bba0, slot=stub+0x200;
    const auto branch=[](u32 pc,u32 dest,bool link=false){
        return (link?0x94000000u:0x14000000u)|(((dest-pc)>>2)&0x3ffffffu);
    };
    const u32 code[]={
        0x51000408,0x71018d1f,0x54000043,branch(slot+12,formatter),
        0x52800148,0x1ac80809,0x1b088128,0x3900003f,
        0x39000429,0x39000828,0x52800060,0xd65f03c0
    };
    static_assert(slot+sizeof code<=0x9fb000);
    const auto word=[&](u32 offset){u32 v;std::memcpy(&v,image.data()+offset,sizeof v);return v;};
    if(image.size()<slot+sizeof code || word(site)!=branch(site,formatter,true) ||
       word(0x886dfc)!=0x0b1a0108 ||
       !std::all_of(image.data()+slot,image.data()+slot+sizeof code,[](u8 v){return v==0;}))return false;
    const auto call=branch(site,slot,true);
    std::memcpy(image.data()+slot,code,sizeof code);
    std::memcpy(image.data()+site,&call,sizeof call);
    return true;
}
static bool prepare(const Loader::NSOHeader& header, Kernel::CodeSet& set, size_t start,
                    u32& imageSize,VAddr base,bool finalLoad){
    std::scoped_lock lock(gate);
    const bool known=Common::HexToString(header.build_id)=="179265BD41F7781DAC979E77702011241B442BA1000000000000000000000000";
    if(ids.empty()){
        // Leave other revisions and modified code alone. Isolated AutoPlay
        // authenticates the original text in before(), prior to its own edits.
        if(known && start<=set.memory.size() && set.memory.size()-start>=0x9fb000){
            auto view=std::span<u8>(set.memory).subspan(start);
            std::array<u8,32> textHash{};
            if(PjdvAutoPlay::mode()==PjdvAutoPlay::Mode::Isolated ||
               (digest(view.first(stub),textHash.data()) &&
                Common::HexToString(textHash,false)=="231f6cddab86b34e62fd3ebf4481ec918fd594c5de77c64e42712c9ac906c5d9"))
                selectorDigits(view);
        }
        return true;
    }
    const auto extra=extraPages();
    if(Common::FS::GetEdenPath(Common::FS::EdenPath::SaveDir)!=file.parent_path()/"nand" ||
       set.memory.capacity()<static_cast<size_t>(imageSize)+2*extra ||
       set.memory.size()!=imageSize || start>imageSize || imageSize-start<0xc9d000 ||
       ((imageSize-start)&4095) || imageSize>UINT32_MAX-2*extra ||
       set.DataSegment().offset+set.DataSegment().size!=imageSize ||
       !known)return false;
    const u32 table=static_cast<u32>(imageSize-start);
    std::array<u8,32> hash{};
    if(!digest({set.memory.data()+start,stub},hash.data()) ||
        Common::HexToString(hash,false)!="231f6cddab86b34e62fd3ebf4481ec918fd594c5de77c64e42712c9ac906c5d9" ||
        !std::all_of(set.memory.data()+start+stub,set.memory.data()+start+0x9fb000,[](u8 v){return v==0;}))return false;
    set.memory.resize(imageSize+2*extra);
    set.DataSegment().size+=2*extra;
    imageSize+=2*extra;
    u8* mod=set.memory.data()+start;
    if(!restore(mod+table) || !selectorDigits({mod,table}))return false;
    std::memset(mod+table+extra,0,extra);
    const auto branch=[](u32 pc,u32 dest,bool link=false){
        return (link?0x94000000u:0x14000000u)|(((dest-pc)>>2)&0x3ffffffu);
    };
    const auto page=[](u32 pc,u32 target,u32 reg){
        u32 d=(target>>12)-(pc>>12);
        return 0x90000000u|((d&3)<<29)|(((d>>2)&0x7ffff)<<5)|reg;
    };
    const auto put=[&](u32 addr,u32 word){std::memcpy(mod+addr,&word,4);};
    u32 code[]={
#include "core/loader/pjdv_register.inc"
    };
    static_assert(sizeof code==140);
    u32 count=static_cast<u32>(ids.size());
    code[3]=branch(stub+12,0x4be740,true);
    code[5]=page(stub+20,table,19);
    code[6]=0x52800014|(count<<5);
    code[9]=branch(stub+36,0xc86f0,true);
    code[18]=page(stub+72,table,9);
    code[19]=page(stub+76,table+extra,10);
    code[20]=0x5280000b|(count<<5);
    code[34]=branch(stub+136,0x1f48f0);
    std::memcpy(mod+stub,code,sizeof code);
    for(u32 site:{0xc5c10u,0xc637cu})put(site,branch(site,stub,true));
    put(0xc986c,branch(0xc986c,stub+72,true));
    for(u32 site:{0x4c1274u,0x4c1344u})put(site,0xf1401abf);
    const auto thumbnail=[&](u32 site,u32 dest,u32 pad){
        std::memcpy(mod+pad,mod+site,4);
        put(pad+4,0x710fa11f); put(pad+8,0x54000043);
        put(pad+12,branch(pad+12,dest)); put(pad+16,branch(pad+16,site+4));
        put(site,branch(site,pad));
    };
    thumbnail(0x5d1bc8,0x5d1cb8,stub+144);
    thumbnail(0x5d29cc,0x5d2a3c,stub+164);
    if(finalLoad){shadow=static_cast<u64>(base)+start+table+extra;written=0;}
    return true;
}
bool persist(Core::System& system){
    std::scoped_lock lock(gate);
    if(!shadow)return true;
    const size_t length=row*ids.size();
    auto& memory=system.ApplicationMemory();
    const auto seq=[&](u32& n){
        return memory.ReadBlock(Common::ProcessAddress{shadow+length},&n,4);
    };
    u32 a=0,b=0;
    if(!seq(a))return false;
    if(!a || a==written)return true;
    if(a&1)return false;
    std::vector<u8> out(headerSize+length);
    std::atomic_thread_fence(std::memory_order_acquire);
    if(!memory.ReadBlock(Common::ProcessAddress{shadow},out.data()+headerSize,length))return false;
    std::atomic_thread_fence(std::memory_order_acquire);
    if(!seq(b) || a!=b || !makeHeader(out.data()+headerSize,out.data()))return false;
    std::string tmp=file.string()+".XXXXXX";
    int fd=mkstemp(tmp.data());
    if(fd<0)return false;
    size_t pos=0;
    while(pos<out.size()){
        auto n=write(fd,out.data()+pos,out.size()-pos);
        if(n<0 && errno==EINTR)continue;
        if(n<=0)break;
        pos+=n;
    }
    bool ok=pos==out.size() && fsync(fd)==0;
    if(close(fd)!=0 || !ok || rename(tmp.c_str(),file.c_str())!=0){
        unlink(tmp.c_str());return false;
    }
    written=a;
    return true;
}
} // namespace PjdvScores
