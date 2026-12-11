#pragma once

#include <algorithm>
#include <array>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <map>
#include <memory>
#include <new>
#include <string>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

namespace pjdv {
// A single title/account transaction. Guest path strings are logical keys and
// are never passed to the OS. Only the trusted Android filesDir fd is accepted.
// The last commit is one atomically replaced file. A session dying before
// rename leaves it intact; the next writer can reuse the private staging file.
class GuestSaveStore {
public:
    enum class Status { Ok, NotMounted, InvalidPath, NotFound, Exists, WrongType, NotEmpty,
                        InvalidRange, NoSpace, Busy, Corrupt, Io };
    enum class Mode { Player, TemporaryTest };
    enum class Type { Directory, File };
    static constexpr uint32_t defaultQuota=4u<<20;
    GuestSaveStore()=default;
    GuestSaveStore(const GuestSaveStore&)=delete;
    GuestSaveStore& operator=(const GuestSaveStore&)=delete;
    ~GuestSaveStore() { if (dir>=0) close(dir); }

    Status mount(int appFiles,uint64_t userHigh,uint64_t userLow,Mode mode=Mode::Player,uint32_t bytes=defaultQuota) {
        if (ready || appFiles<0 || !bytes || bytes>16u<<20) return Status::InvalidRange;
        quota=bytes; temporary=mode==Mode::TemporaryTest;
        char account[33]{};
        std::snprintf(account,sizeof(account),"%016llx%016llx",(unsigned long long)userHigh,(unsigned long long)userLow);
        int base=openDirectory(appFiles,"PJDVSaves",!temporary);
        if (base<0) return mountMissing();
        int title=openDirectory(base,"0100F3100DA46000",!temporary);
        const int titleError=errno;
        close(base);
        if (title<0) { errno=titleError; return mountMissing(); }
        dir=openDirectory(title,account,!temporary);
        const int accountError=errno;
        close(title);
        if (dir<0) { errno=accountError; return mountMissing(); }
        // Test mode only reads the last atomic generation and cannot commit to disk.
        if (!temporary && flock(dir,LOCK_EX|LOCK_NB)!=0) {
            const auto status=errno==EWOULDBLOCK?Status::Busy:Status::Io;
            close(dir); dir=-1; return status;
        }
        const auto status=load();
        if (status!=Status::Ok) { close(dir); dir=-1; return status; }
        ready=true;
        return Status::Ok;
    }

    Status type(const std::string& path,Type& result) const {
        if (!ready) return Status::NotMounted;
        if (!valid(path)) return Status::InvalidPath;
        if (path=="/") { result=Type::Directory; return Status::Ok; }
        auto at=entries.find(path);
        if (at==entries.end()) return Status::NotFound;
        result=at->second.type; return Status::Ok;
    }
    Status create(const std::string& path,Type kind,uint64_t size=0) {
        Type current;
        auto status=type(path,current);
        if (status!=Status::NotFound) return status==Status::Ok ? Status::Exists:status;
        status=type(parent(path),current);
        if (status!=Status::Ok) return status;
        if (current!=Type::Directory) return Status::WrongType;
        if (kind==Type::Directory && size) return Status::InvalidRange;
        if (size>quota-used || entries.size()>=maxEntries) return fail(Status::NoSpace);
        try { entries.emplace(path,Entry{kind,std::vector<uint8_t>(size_t(size))}); }
        catch(const std::bad_alloc&) { return fail(Status::NoSpace); }
        used+=size; dirty=true;
        return Status::Ok;
    }
    Status remove(const std::string& path,Type expected) {
        Type got;
        const auto status=type(path,got);
        if (status!=Status::Ok) return status;
        if (path=="/" || got!=expected) return Status::WrongType;
        if (got==Type::Directory) {
            auto prefix=path+"/";
            auto first=entries.lower_bound(prefix);
            if (first!=entries.end() && first->first.compare(0,prefix.size(),prefix)==0) return Status::NotEmpty;
        }
        auto entry=entries.find(path); used-=entry->second.contents.size(); entries.erase(entry); dirty=true;
        return Status::Ok;
    }
    Status fileSize(const std::string& path,uint64_t& size) const {
        Type got; auto status=type(path,got);
        if(status!=Status::Ok) return status;
        if(got!=Type::File) return Status::WrongType;
        size=entries.at(path).contents.size(); return Status::Ok;
    }
    Status resize(const std::string& path,uint64_t size) {
        uint64_t old; auto status=fileSize(path,old);
        if(status!=Status::Ok) return fail(status);
        if(size>quota-(used-old)) return fail(Status::NoSpace);
        if(size!=old) {
            try { entries.at(path).contents.resize(size_t(size)); }
            catch(const std::bad_alloc&) { return fail(Status::NoSpace); }
            used=used-old+size; dirty=true;
        }
        return Status::Ok;
    }
    Status read(const std::string& path,uint64_t offset,uint8_t* dst,size_t count,size_t& copied) const {
        copied=0;
        uint64_t size; auto status=fileSize(path,size);
        if(status!=Status::Ok) return status;
        if(offset>size || (count && !dst)) return Status::InvalidRange;
        copied=std::min<uint64_t>(count,size-offset);
        if(copied) std::memcpy(dst,entries.at(path).contents.data()+offset,copied);
        return Status::Ok;
    }
    Status write(const std::string& path,uint64_t offset,const uint8_t* src,size_t count,bool allowExtend=false) {
        uint64_t size; auto status=fileSize(path,size);
        if(status!=Status::Ok) return fail(status);
        if((count && !src) || count>UINT64_MAX-offset) return fail(Status::InvalidRange);
        if(offset+count>size) {
            if(!allowExtend) return fail(Status::InvalidRange);
            status=resize(path,offset+count);
            if(status!=Status::Ok) return status;
        }
        if(count) { std::memcpy(entries.at(path).contents.data()+offset,src,count); dirty=true; }
        return Status::Ok;
    }
    uint64_t freeBytes() const { return ready?quota-used:0; }
    uint64_t totalBytes() const { return ready?quota:0; }
    void rejectWrite() { fail(Status::Io); }

    Status commit() {
        if (!ready) return Status::NotMounted;
        if (failure!=Status::Ok) {
            const auto first=failure; auto reset=rollback();
            return reset==Status::Ok ? first:reset;
        }
        if (!dirty) return syncDirectory();
        if (temporary) {
            try { Entries next(entries); testCommitted.swap(next); }
            catch(const std::bad_alloc&) { return Status::NoSpace; }
            dirty=false; return Status::Ok;
        }
        auto problem=flush();
        if (problem==Status::Ok && renameat(dir,"pending",dir,"committed")!=0) problem=ioStatus();
        if (problem!=Status::Ok) { unlinkat(dir,"pending",0); return undo(problem); }
        dirty=false; pendingSync=true;
        return syncDirectory();
    }
    // IFile::Flush writes and syncs the private work generation while keeping
    // it invisible to the next mount until IFileSystem::Commit.
    Status flush() {
        if(!ready) return Status::NotMounted;
        if(failure!=Status::Ok) return failure;
        if(!dirty || temporary) return Status::Ok;
        // Refuse links even within the app uid. Unlinking the exact stale temp
        // before O_EXCL avoids truncating a planted hard link.
        if (unlinkat(dir,"pending",0)!=0 && errno!=ENOENT) return fail(ioStatus());
        int fd=openat(dir,"pending",O_WRONLY|O_CREAT|O_EXCL|O_NOFOLLOW|O_CLOEXEC,0600);
        if (fd<0) return fail(ioStatus());
        Stream out{fd};
        bool written=out.emit(magic,sizeof(magic)) && out.number(entries.size(),4);
        for (const auto& item:entries) {
            if (!written) break;
            const auto& name=item.first;
            const auto& entry=item.second;
            written=out.number(entry.type==Type::File,1) && out.number(name.size(),2) &&
                out.number(entry.contents.size(),4) && out.emit(name.data(),name.size()) &&
                out.emit(entry.contents.data(),entry.contents.size());
        }
        if (written) written=out.number(out.hash,8) && fsync(fd)==0;
        auto problem=written?Status::Ok:ioStatus();
        if (close(fd)!=0 && problem==Status::Ok) problem=ioStatus();
        return problem==Status::Ok?Status::Ok:fail(problem);
    }
    Status rollback() {
        if (!ready) return Status::NotMounted;
        if (temporary) {
            try { Entries previous(testCommitted); entries.swap(previous); }
            catch(const std::bad_alloc&) { ready=false; return Status::NoSpace; }
            used=0;
            for (const auto& item:entries) used+=item.second.contents.size();
        } else {
            auto status=load();
            if (status!=Status::Ok) { ready=false; return status; }
        }
        dirty=false; failure=Status::Ok; return Status::Ok;
    }
private:
    struct Entry { Type type; std::vector<uint8_t> contents; };
    using Entries=std::map<std::string,Entry>;
    static constexpr char magic[8]={'P','J','D','V','S','V','0','1'};
    static constexpr size_t maxEntries=512, maxPath=768;
    static constexpr uint64_t initialHash=14695981039346656037ull;
    static uint64_t checksum(uint64_t hash,const uint8_t* data,size_t n) {
        while (n--) { hash^=*data++; hash*=1099511628211ull; }
        return hash;
    }
    struct Stream {
        int fd;
        uint64_t hash=initialHash;
        bool emit(const void* ptr,size_t n) {
            auto p=static_cast<const uint8_t*>(ptr);
            hash=checksum(hash,p,n);
            while (n) {
                ssize_t w=::write(fd,p,n);
                if (w<0 && errno==EINTR) continue;
                if (w<=0) return false;
                p+=w; n-=size_t(w);
            }
            return true;
        }
        bool number(uint64_t x,size_t n) {
            uint8_t data[8]; for(size_t i=0;i<n;i++) data[i]=uint8_t(x>>(8*i));
            return emit(data,n);
        }
    };
    static std::string parent(const std::string& path) {
        auto at=path.rfind('/'); return at?path.substr(0,at):"/";
    }
    static bool valid(const std::string& path) {
        if (path.empty() || path[0]!='/' || path.size()>maxPath) return false;
        if (path.size()==1) return true;
        for(size_t i=1,at=1;i<=path.size();++i) {
            if(i==path.size() || path[i]=='/') {
                const size_t n=i-at;
                if(!n || n>255 || (n==1 && path[at]=='.') || (n==2 && path[at]=='.' && path[at+1]=='.')) return false;
                at=i+1;
            } else if(uint8_t(path[i])<32 || path[i]=='\\' || path[i]==':' || path[i]==0x7f) return false;
        }
        return true;
    }
    static int openDirectory(int base,const char* name,bool create) {
        if (create) {
            if(mkdirat(base,name,0700)==0) { if(fsync(base)!=0) return -1; }
            else if(errno!=EEXIST) return -1;
        }
        return openat(base,name,O_RDONLY|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
    }
    static Status ioStatus() { return errno==ENOSPC || errno==EDQUOT ? Status::NoSpace:Status::Io; }
    Status syncDirectory() {
        if (!pendingSync) return Status::Ok;
        if (fsync(dir)!=0) return ioStatus();
        pendingSync=false; return Status::Ok;
    }
    Status mountMissing() {
        if (temporary && errno==ENOENT) { ready=true; return Status::Ok; }
        return ioStatus();
    }
    Status fail(Status code) { if(ready && failure==Status::Ok) failure=code; return code; }
    Status undo(Status original) { auto rc=rollback(); return rc==Status::Ok?original:rc; }
    Status load() {
        int fd=openat(dir,"committed",O_RDONLY|O_NONBLOCK|O_NOFOLLOW|O_CLOEXEC);
        if (fd<0) {
            if (errno!=ENOENT) return ioStatus();
            entries.clear(); used=0; return Status::Ok;
        }
        struct stat stat{};
        if(fstat(fd,&stat)!=0 || !S_ISREG(stat.st_mode) || stat.st_nlink!=1 || stat.st_size<20 ||
                uint64_t(stat.st_size)>quota+maxEntries*(maxPath+7)+20) { close(fd); return Status::Corrupt; }
        std::vector<uint8_t> raw;
        try { raw.resize(size_t(stat.st_size)); }
        catch(const std::bad_alloc&) { close(fd); return Status::NoSpace; }
        size_t at=0;
        while(at<raw.size()) {
            auto n=::read(fd,raw.data()+at,raw.size()-at);
            if(n<0 && errno==EINTR) continue;
            if(n<=0) { close(fd); return n<0 ? Status::Io:Status::Corrupt; }
            at+=size_t(n);
        }
        close(fd);
        try { return decode(raw); } catch(const std::bad_alloc&) { return Status::NoSpace; }
    }
    Status decode(const std::vector<uint8_t>& raw) {
        auto num=[&](size_t pos,size_t n) {
            uint64_t value=0; for(size_t i=0;i<n;++i) value|=uint64_t(raw[pos+i])<<(i*8);
            return value;
        };
        const size_t end=raw.size()-8;
        if(std::memcmp(raw.data(),magic,8)!=0 || checksum(initialHash,raw.data(),end)!=num(end,8)) return Status::Corrupt;
        const auto count=num(8,4);
        if(count>maxEntries) return Status::Corrupt;
        size_t at=12; Entries loaded; uint64_t total=0;
        for(uint64_t i=0;i<count;++i) {
            if(end-at<7) return Status::Corrupt;
            auto t=num(at,1), nameSize=num(at+1,2), n=num(at+3,4); at+=7;
            if(t>1 || (!t && n) || nameSize>end-at || nameSize>maxPath) return Status::Corrupt;
            std::string name(reinterpret_cast<const char*>(raw.data()+at),size_t(nameSize)); at+=nameSize;
            if(!valid(name) || name=="/" || n>end-at || n>quota-total || loaded.count(name)) return Status::Corrupt;
            const auto dirName=parent(name); const auto it=loaded.find(dirName);
            if(dirName!="/" && (it==loaded.end() || it->second.type!=Type::Directory)) return Status::Corrupt;
            loaded.emplace(std::move(name),Entry{t?Type::File:Type::Directory,{raw.begin()+at,raw.begin()+at+n}});
            at+=n; total+=n;
        }
        if(at!=end) return Status::Corrupt;
        entries=std::move(loaded); used=total;
        if(temporary) testCommitted=entries;
        return Status::Ok;
    }
    int dir=-1;
    bool ready=false,dirty=false,temporary=false,pendingSync=false;
    uint32_t quota=defaultQuota;
    uint64_t used=0;
    Status failure=Status::Ok;
    Entries entries,testCommitted;
};

class GuestSaveRoot {
public:
    GuestSaveRoot()=default;
    GuestSaveRoot(const GuestSaveRoot&)=delete;
    GuestSaveRoot& operator=(const GuestSaveRoot&)=delete;
    ~GuestSaveRoot() { if(fd>=0) close(fd); }
    bool attach(int parent,bool temporary) {
        struct stat s{};
        if(fd>=0 || parent<0 || fstat(parent,&s)!=0 || !S_ISDIR(s.st_mode) || s.st_uid!=geteuid()) return false;
        fd=fcntl(parent,F_DUPFD_CLOEXEC,0);
        mode=temporary?GuestSaveStore::Mode::TemporaryTest:GuestSaveStore::Mode::Player;
        return fd>=0;
    }
    GuestSaveStore::Status open(uint64_t high,uint64_t low,std::shared_ptr<GuestSaveStore>& fileSystem) {
        using S=GuestSaveStore::Status;
        if(fd<0) return S::NotMounted;
        fileSystem=active.lock();
        if(fileSystem) return high==activeHigh && low==activeLow ? S::Ok:S::Busy;
        try { fileSystem=std::make_shared<GuestSaveStore>(); }
        catch(const std::bad_alloc&) { return S::NoSpace; }
        auto result=fileSystem->mount(fd,high,low,mode);
        if(result==S::Ok) { active=fileSystem; activeHigh=high; activeLow=low; }
        else fileSystem.reset();
        return result;
    }
private:
    int fd=-1;
    GuestSaveStore::Mode mode=GuestSaveStore::Mode::TemporaryTest;
    uint64_t activeHigh=0,activeLow=0;
    std::weak_ptr<GuestSaveStore> active;
};
} // namespace pjdv
