#pragma once
#include <array>
#include <cerrno>
#include <cstdint>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

namespace pjdv {
// A read-only, independently owned descriptor for a standard RomFS image.
class GuestReadOnlyImage {
public:
    GuestReadOnlyImage()=default;
    GuestReadOnlyImage(const GuestReadOnlyImage&)=delete;
    GuestReadOnlyImage& operator=(const GuestReadOnlyImage&)=delete;
    ~GuestReadOnlyImage() { if (fd_>=0) close(fd_); }
    bool attach(int source) {
        if (fd_>=0 || source<0) return false;
        const int flags=fcntl(source,F_GETFL);
        struct stat st{};
        if (flags<0 || (flags&O_ACCMODE)!=O_RDONLY || fstat(source,&st) || !S_ISREG(st.st_mode) || st.st_size<80) return false;
        const int owned=fcntl(source,F_DUPFD_CLOEXEC,0);
        if (owned<0) return false;
        fd_=owned; size_=uint64_t(st.st_size);
        std::array<uint8_t,80> header{};
        const auto field=[&](size_t i){uint64_t v=0; for(size_t j=0;j<8;++j) v|=uint64_t(header[i*8+j])<<(8*j); return v;};
        bool valid=read(0,header.data(),header.size()) && field(0)==80 && field(9)>=80 && field(9)<=size_;
        for(size_t i=1;valid && i<9;i+=2) valid=field(i)>=80 && field(i)<=size_ && field(i+1)<=size_-field(i);
        if(!valid) { close(fd_); fd_=-1; size_=0; }
        return valid;
    }
    uint64_t size() const { return size_; }
    bool read(uint64_t offset, uint8_t* dst, size_t size) const {
        if (fd_<0 || offset>size_ || size>size_-offset) return false;
        while(size) {
            const auto n=pread(fd_,dst,size,off_t(offset));
            if (n<0 && errno==EINTR) continue;
            if (n<=0) return false;
            dst+=n; size-=size_t(n); offset+=uint64_t(n);
        }
        return true;
    }
private:
    int fd_=-1;
    uint64_t size_=0;
};
} // namespace pjdv
