#include "../../app/src/main/cpp/GuestSaveStore.hpp"
#include <cassert>
#include <csignal>
#include <cstdlib>
#include <filesystem>
#include <sys/resource.h>
#include <sys/wait.h>

using Save=pjdv::GuestSaveStore;
using S=Save::Status;
using T=Save::Type;
constexpr char file[]="/progress/player.bin";
bool content(Save& store,const char* expected) {
    uint8_t bytes[64]{}; size_t got=0;
    return store.read(file,0,bytes,sizeof(bytes),got)==S::Ok && got==std::strlen(expected) &&
        std::memcmp(bytes,expected,got)==0;
}
void replace(Save& store,const char* value) {
    size_t n=std::strlen(value);
    assert(store.resize(file,n)==S::Ok);
    assert(store.write(file,0,reinterpret_cast<const uint8_t*>(value),n)==S::Ok);
}
int main() {
    char temp[]="/tmp/pjdv-save-store-XXXXXX"; assert(mkdtemp(temp));
    int files=open(temp,O_RDONLY|O_DIRECTORY|O_NOFOLLOW);
    assert(files>=0);
    {
        Save s; assert(s.mount(files,0,1,Save::Mode::TemporaryTest)==S::Ok);
        assert(s.create("/unused",T::File,1)==S::Ok && s.commit()==S::Ok);
        assert(faccessat(files,"PJDVSaves",F_OK,0)<0 && errno==ENOENT);
    }
    {
        Save s; assert(s.mount(files,0,1)==S::Ok);
        Save concurrent; assert(concurrent.mount(files,0,1)==S::Busy);
        for(const auto& bad:{std::string("../file"),std::string("/../else"),std::string("/a//b"),
                std::string("/symlink\\else"),std::string("/bad\0name",9),std::string("/tail/")})
            assert(s.create(bad,T::File)==S::InvalidPath);
        assert(s.create(file,T::File)==S::NotFound);
        assert(s.create("/progress",T::Directory)==S::Ok);
        assert(s.create(file,T::File)==S::Ok && s.create(file,T::File)==S::Exists);
        replace(s,"previous");
        assert(s.create("/settings",T::File,3)==S::Ok);
        assert(s.remove("/progress",T::Directory)==S::NotEmpty);
        assert(s.commit()==S::Ok && content(s,"previous"));
        replace(s,"second");
        assert(s.resize("/settings",Save::defaultQuota)==S::NoSpace);
        assert(s.commit()==S::NoSpace && content(s,"previous")); // Reject partial transaction.
        Save test; assert(test.mount(files,0,1,Save::Mode::TemporaryTest)==S::Ok && content(test,"previous"));
        replace(test,"autoplay"); assert(test.commit()==S::Ok);
        replace(test,"discard"); assert(test.rollback()==S::Ok && content(test,"autoplay"));
        assert(content(s,"previous"));
        Save other; assert(other.mount(files,0,2)==S::Ok);
        T dummy; assert(other.type(file,dummy)==S::NotFound);
    }
    const auto path=std::filesystem::path(temp)/"PJDVSaves"/"0100F3100DA46000"/"00000000000000000000000000000001";
    // A worker lost after writes but before commit must retain the previous generation.
    pid_t child=fork(); assert(child>=0);
    if (!child) {
        Save s; assert(s.mount(files,0,1)==S::Ok); replace(s,"interrupted"); _exit(0);
    }
    int status=0; assert(waitpid(child,&status,0)==child && WIFEXITED(status) && !WEXITSTATUS(status));
    {
        Save s; assert(s.mount(files,0,1)==S::Ok && content(s,"previous"));
        const auto stale=path/"pending";
        int fd=open(stale.c_str(),O_WRONLY|O_CREAT|O_EXCL,0600); assert(fd>=0);
        uint8_t bytes[]={0xff,1}; assert(write(fd,bytes,sizeof(bytes))==sizeof(bytes)); close(fd);
        replace(s,"new"); assert(s.commit()==S::Ok && !std::filesystem::exists(stale));
    }
    // Force an actual POSIX output error mid-save without filling the user's SSD.
    child=fork(); assert(child>=0);
    if (!child) {
        Save s; assert(s.mount(files,0,1)==S::Ok && content(s,"new"));
        struct rlimit quota{24,24};
        std::signal(SIGXFSZ,SIG_IGN); assert(setrlimit(RLIMIT_FSIZE,&quota)==0);
        replace(s,"failed"); assert(s.commit()!=S::Ok && content(s,"new")); _exit(0);
    }
    assert(waitpid(child,&status,0)==child && WIFEXITED(status) && !WEXITSTATUS(status));
    {
        Save s; assert(s.mount(files,0,1)==S::Ok && content(s,"new"));
        assert(s.remove(file,T::File)==S::Ok && s.remove("/progress",T::Directory)==S::Ok);
        assert(s.rollback()==S::Ok && content(s,"new"));
    }
    // Never follow an externally inserted symlink posing as the committed save.
    assert(unlink((path/"committed").c_str())==0);
    assert(symlink("/etc/passwd",(path/"committed").c_str())==0);
    Save corrupt; assert(corrupt.mount(files,0,1)!=S::Ok);
    close(files); std::filesystem::remove_all(temp);
}
