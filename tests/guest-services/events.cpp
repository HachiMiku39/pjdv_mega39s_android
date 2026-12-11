#include "../../app/src/main/cpp/GuestEvents.hpp"
#include <cassert>

int main() {
    using Events = pjdv::GuestEvents;
    Events handles;
    auto focus = Events::create(true);
    auto gpuError = Events::create(false);
    uint32_t f = handles.copyReadable(focus), copy = handles.copyReadable(focus);
    uint32_t error = handles.copyReadable(gpuError), index = 99;
    assert(f && copy && error && copy != f);
    uint32_t ordered[] = {error, copy, f};
    assert(handles.poll(ordered,3,index)==Events::Wait::Ready && index==1);
    assert(handles.reset(f,true)==0 && handles.reset(copy,true)==Events::invalidState);
    assert(handles.poll(ordered,3,index)==Events::Wait::Unsignaled);
    assert(handles.reset(error,false)==0 && handles.close(f));
    Events::signal(focus);
    assert(handles.poll(ordered,2,index)==Events::Wait::Ready && index==1);
    assert(handles.poll(ordered,3,index)==Events::Wait::InvalidHandle);
    assert(handles.reset(f,false)==Events::invalidHandle && !handles.close(f));
    Events::signal(gpuError);
    assert(handles.poll(ordered,2,index)==Events::Wait::Ready && index==0);
    assert(handles.copyReadable(focus)!=f);
    uint32_t foreign = 0x100;
    assert(handles.poll(&foreign,1,index)==Events::Wait::ForeignHandle);
    Events fresh;
    assert(fresh.poll(&f,1,index)==Events::Wait::InvalidHandle);
    for (int n=0; n<256; ++n) assert(fresh.copyReadable(focus)!=0);
    assert(fresh.copyReadable(focus)==0);
}
