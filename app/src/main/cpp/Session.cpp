#include "Renderer.h"
#include "GuestFrameMailbox.h"
#include "GuestPresentationBridge.h"
#include "GuestSpriteGpuDraw.h"
#include <jni.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <memory>
#include <mutex>
#include <sstream>
#include <thread>
#include <unordered_map>

namespace {
using Clock=std::chrono::steady_clock;
using namespace std::chrono_literals;
using Window=std::shared_ptr<ANativeWindow>;
struct Target {
    Window window;
    int64_t generation=0;
    uint32_t width=0, height=0;
};
bool same(const Target& a,const Target& b) {
    return a.generation==b.generation && a.width==b.width && a.height==b.height && a.window==b.window;
}

std::string quote(const std::string& value) {
    std::string out="\"";
    for (const unsigned char c:value) {
        if (c=='"' || c=='\\') out.push_back('\\');
        if (c>=32 && c<127) out.push_back(static_cast<char>(c));
        else out.push_back('?');
    }
    return out+'"';
}
struct Diagnostics {
    std::string state="waiting", gpu, api, message;
    uint32_t driver=0,vendor=0,device=0,width=0,height=0;
    CacheProgress pipeline;
    uint64_t pipelineErrorSerial=0;
    int32_t pipelineErrorCode=0;
    std::string pipelineErrorStep;
    uint64_t frames=0, gameFrames=0, guestClearFrames=0;
    int64_t generation=0;
    bool validation=false;
    std::string json() const {
        std::ostringstream out;
        out<<"{\"state\":"<<quote(state)<<",\"gpu\":"<<quote(gpu)<<",\"api\":"<<quote(api)
           <<",\"driver\":"<<driver<<",\"vendor\":"<<vendor<<",\"device\":"<<device
           <<",\"width\":"<<width<<",\"height\":"<<height<<",\"generation\":"<<generation
           <<",\"frames\":"<<frames<<",\"gameFrames\":"<<gameFrames<<",\"guestClearFrames\":"<<guestClearFrames<<",\"validation\":"<<(validation?"true":"false")
           <<",\"pipelineCacheState\":"<<quote(pipeline.state)<<",\"pipelineCacheBytes\":"<<pipeline.bytes
           <<",\"pipelineWarmupBusy\":"<<(pipeline.busy?"true":"false")
           <<",\"pipelineErrorSerial\":"<<pipelineErrorSerial<<",\"pipelineErrorCode\":"<<pipelineErrorCode
           <<",\"pipelineErrorStep\":"<<quote(pipelineErrorStep)
           <<",\"pipelineWarmupDone\":"<<pipeline.done<<",\"pipelineWarmupTotal\":"<<pipeline.total
           <<",\"message\":"<<quote(message)<<"}";
        return out.str();
    }
};

class Session {
public:
    Session(std::string dir, std::string version, bool automatic):
        cacheDir(std::move(dir)), appVersion(std::move(version)), automatic(automatic) {}
    uint64_t beginGuestOutput() {
        std::lock_guard guard(mutex);
        if (stopping || guestMailbox.run()) return 0;
        uint64_t id=guestMailbox.begin();
        diag.gameFrames=diag.guestClearFrames=0;
        ++revision; events.notify_one();
        return id;
    }
    bool stageIsolated(uint64_t run,uint32_t index,std::shared_ptr<const pjdv::GuestSpriteGeometry::Sample> d) {
        std::lock_guard guard(mutex);
        if(!run || run!=guestMailbox.run() || stopping || isolatedSample || index>=2 || !d)return false;
        isolatedSample=std::move(d);isolatedIndex=index;
        ++revision;events.notify_one();return true;
    }
    bool prepareGuestOutput(GuestFrameMailbox::Key key, GuestWindowImages::Encode encode) {
        std::lock_guard guard(mutex);
        return !stopping && guestMailbox.prepare(key,std::move(encode));
    }
    bool completeClear(GuestFrameMailbox::Key key,std::array<float,4> rgba,GuestDisplayReceipt done={}) {
        std::lock_guard guard(mutex);
        guestMailbox.discard(key);
        if(stopping || !guestMailbox.prepare(key,GuestWindowImages::completeClear(rgba),true) ||
           !guestMailbox.present(key,std::move(done)))return false;
        ++revision;events.notify_one();return true;
    }
    bool presentGuestOutput(GuestFrameMailbox::Key key,GuestDisplayReceipt done={}) {
        std::lock_guard guard(mutex);
        if (stopping || !guestMailbox.present(key,std::move(done))) return false;
        ++revision; events.notify_one();return true;
    }
    void endGuestOutput(uint64_t id) {
        std::lock_guard guard(mutex);
        if (!id || id!=guestMailbox.run()) return;
        guestMailbox.end(id);
        isolatedSample.reset();
        ++revision; events.notify_one();
    }
    void configureCache(int action, const std::string& fingerprint, bool manage) {
        std::lock_guard lock(mutex);
        if (stopping) return;
        if (action == 1 || action == 2) pendingCacheAction=action;
        else if (action == 3) {
            if (fingerprint == sourceManifest) return;
            sourceManifest=fingerprint;
        } else if (action == 4) {
            if (automatic == manage) return;
            automatic=manage;
        } else if (action==5) {
            prepareRequested=true;
        } else return;
        ++revision;
        events.notify_one();
    }
    void update(Target next) {
        std::lock_guard lock(mutex);
        if (stopping || next.generation<target.generation) return;
        // A late size callback cannot revive an already retired TextureView.
        if (next.window && next.generation==target.generation && !target.window && target.generation>0) return;
        if (!same(next,target)) { target=std::move(next); ++revision; events.notify_one(); }
    }
    void running(bool value) {
        std::lock_guard lock(mutex);
        if (runningFlag!=value) { runningFlag=value; ++revision; events.notify_one(); }
    }
    void stop() {
        std::lock_guard lock(mutex);
        stopping=true; target.window.reset(); ++revision; events.notify_one();
    }
    bool retired(int64_t generation) {
        std::lock_guard lock(mutex);
        return !(target.window && target.generation==generation) && busyGeneration!=generation;
    }
    std::string status() {
        std::lock_guard lock(mutex); return diag.json();
    }
    void run() {
        std::unique_lock lock(mutex);
        bool localAuto = automatic, suppressed = false, forceWarm = false;
        std::string localManifest = sourceManifest;
        bool warmed=false;
        uint64_t rendererRun=0;
        const auto newRenderer = [&] {
            auto nextRenderer=std::make_unique<Renderer>(cacheDir, appVersion + "|" + localManifest,
                    localAuto, forceWarm, suppressed, [this](const CacheProgress& next,
                            const VkPhysicalDeviceProperties& props, bool validation) {
                        std::lock_guard guard(mutex);
                        if (props.apiVersion) updateGpu(props, validation);
                        diag.pipeline=next;
                        __android_log_print(ANDROID_LOG_INFO, "PJDVCache",
                            "state=%s done=%u total=%u busy=%d bytes=%zu",
                            next.state.c_str(), next.done, next.total, next.busy, next.bytes);
                    });
            nextRenderer->transitionGuestCache(rendererRun!=0);
            return nextRenderer;
        };
        auto renderer=newRenderer();
        // Device loss can first surface while draining an obsolete swapchain.
        // Keep the logical session, but never bind the new surface to that device.
        const auto detachSurface = [&] {
            const auto drain = renderer->detach();
            if (drain != VK_SUCCESS) {
                __android_log_print(ANDROID_LOG_WARN, "PJDVPreview",
                    "Surface retirement returned %d; recreating Vulkan device", static_cast<int>(drain));
                renderer = newRenderer();
            }
        };
        Target active;
        auto last=Clock::now();
        float seconds=0;
        while (!stopping) {
            const auto serial=revision;
            if (rendererRun != guestMailbox.run()) {
                rendererRun = guestMailbox.run();
                lock.unlock();
                renderer->retireGuestWindow();
                renderer->transitionGuestCache(rendererRun!=0);
                lock.lock();
                continue;
            }
            const bool prepare=prepareRequested;
            prepareRequested=false;
            const int action=pendingCacheAction;
            pendingCacheAction=0;
            const bool changed=localManifest != sourceManifest, policyChanged=localAuto != automatic;
            localAuto=automatic;
            localManifest=sourceManifest;
            if (action || changed || policyChanged) {
                lock.unlock();
                if (action) {
                    renderer->clearCache();
                    suppressed=action==1;
                }
                if (action==2 || changed) {
                    forceWarm=action==2;
                    renderer.reset();
                    active={};
                    warmed=false;
                    renderer=newRenderer();
                    lock.lock();
                    busyGeneration=0;
                    diag.width=diag.height=0;
                    diag.pipeline={};
                    if (suppressed) diag.pipeline.state="cleared";
                } else {
                    if (policyChanged) renderer->autoCache(localAuto);
                    lock.lock();
                }
                if (prepare || action==2 || (changed && localAuto)) prepareRequested=true;
                continue;
            }
            if (active.window && !same(active,target)) {
                // Leave busyGeneration claimed through all GPU teardown. The UI
                // may release this SurfaceTexture once retired() acknowledges it.
                lock.unlock(); detachSurface(); active={}; lock.lock();
                busyGeneration=0;
                diag.width=diag.height=0;
                last=Clock::now();
                continue;
            }
            if (!target.window || !target.width || !target.height) {
                if (!warmed && !suppressed && (prepare || forceWarm)) {
                    warmed=true;
                    lock.unlock();
                    try {
                        renderer->prepareScene();
                    } catch (const VkFailure& e) {
                        renderer=newRenderer();
                        lock.lock();
                        recordError(e);
                        if (e.result==VK_ERROR_DEVICE_LOST) {
                            warmed=false;
                            prepareRequested=true;
                            state("recovering",e.what());
                            events.wait_for(lock,500ms,[&]{return revision!=serial;});
                        } else state("unsupported",e.what());
                        continue;
                    }
                    lock.lock();
                    continue;
                }
                state("waiting");
                events.wait(lock,[&]{return revision!=serial;});
                last=Clock::now();
                continue;
            }
            try {
                if (!active.window) {
                    active=target; busyGeneration=active.generation; diag.generation=active.generation;
                    lock.unlock();
                    renderer->attach(active.window.get(),active.width,active.height);
                    lock.lock();
                    forceWarm=false;
                    warmed=true;
                    diag.width=renderer->extent.width; diag.height=renderer->extent.height;
                    state("ready"); last=Clock::now();
                    continue;
                }
                if (rendererRun) {
                    if(!renderer->pollGuestDisplayRead()){
                        events.wait_for(lock,2ms,[&]{return revision!=serial;});continue;
                    }
                    if(isolatedSample){
                        auto sample=std::move(isolatedSample);auto slot=isolatedIndex;
                        lock.unlock();
                        try {
                            bool wrote=renderer->submitIsolatedGuestDraw(slot,pjdv::guestSpriteDraw(std::move(sample)));
                            __android_log_print(ANDROID_LOG_INFO,"PJDVGuestGPU","isolatedSpriteDrawSubmitted=%d",wrote);
                        } catch(const GuestWindowError& ex){
                            __android_log_print(ANDROID_LOG_WARN,"PJDVGuestGPU","isolated sprite draw failed: %s (%d)",ex.what(),ex.status);
                            if(ex.status==VK_ERROR_DEVICE_LOST)throw VkFailure(ex.what(),ex.status);
                        } catch(const std::exception& ex){
                            __android_log_print(ANDROID_LOG_WARN,"PJDVGuestGPU","isolated sprite sample unavailable: %s",ex.what());
                        }
                        lock.lock();continue;
                    }
                    if (guestMailbox.ready.empty()) {
                        events.wait(lock,[&]{return revision!=serial;});
                        continue;
                    }
                    auto job=std::move(guestMailbox.ready.front());
                    guestMailbox.ready.pop_front();
                    lock.unlock();
                    if (!job.ticket) job.ticket=renderer->submitGuestWindowTexture(job.key.index,job.encode);
                    lock.lock();
                    if (job.key.run!=guestMailbox.run() || stopping) continue;
                    if (!job.ticket) continue;
                    // Serialize the last identity check with session replacement. WSI waits are bounded.
                    if (renderer->presentGuestWindowTexture(job.ticket,job.displayDone)) {
                        if(job.clearOnly){
                            if(++diag.guestClearFrames==1)__android_log_print(ANDROID_LOG_INFO,"PJDVGuestGPU","firstGuestClearPresented run=%llu slot=%u",static_cast<unsigned long long>(job.key.run),job.key.index);
                            continue;
                        }
                        ++diag.gameFrames;
                        if (diag.gameFrames == 1)
                            __android_log_print(ANDROID_LOG_INFO,"PJDVGuestGPU","firstGameImagePresented run=%llu slot=%u",
                                                static_cast<unsigned long long>(job.key.run), job.key.index);
                    } else {
                        guestMailbox.ready.push_front(std::move(job));
                        events.wait_for(lock,2ms,[&]{return revision!=serial;});
                    }
                    continue;
                }
                if (!runningFlag) {
                    state("paused");
                    events.wait(lock,[&]{return revision!=serial;});
                    last=Clock::now();
                    continue;
                }
                const auto start=Clock::now();
                seconds=std::fmod(seconds+std::chrono::duration<float>(start-last).count(),3600.f);
                last=start;
                lock.unlock();
                const bool submitted=renderer->draw(seconds);
                lock.lock();
                if (submitted) {
                    ++diag.frames; state("rendering");
                    if (diag.frames%120==0) {
                        __android_log_print(ANDROID_LOG_INFO,"PJDVPreview","state=rendering generation=%lld frames=%llu",
                            static_cast<long long>(diag.generation),static_cast<unsigned long long>(diag.frames));
                    }
                }
                events.wait_until(lock,start+16666667ns,[&]{return revision!=serial;});
            } catch (const VkFailure& e) {
                if (lock.owns_lock()) lock.unlock();
                if (rendererRun) renderer->retireGuestWindow();
                const bool displayChanged=e.result==VK_SUBOPTIMAL_KHR || e.result==VK_ERROR_OUT_OF_DATE_KHR ||
                                          e.result==VK_ERROR_SURFACE_LOST_KHR;
                const bool reselect = std::string(e.what()).find("Reselect presentation queue") == 0;
                const bool temporary=displayChanged || reselect || e.result==VK_ERROR_DEVICE_LOST ||
                    e.result==VK_ERROR_NATIVE_WINDOW_IN_USE_KHR;
                // A lost device invalidates every GPU handle. The logical
                // session, timing and requested surface survive the replacement.
                if (displayChanged) detachSurface();
                else renderer=newRenderer();
                active={}; lock.lock(); busyGeneration=0; diag.width=diag.height=0;
                if (!displayChanged && !reselect) recordError(e);
                state(temporary?"recovering":"unsupported",e.what());
                if (temporary) {
                    const auto delay=e.result==VK_ERROR_DEVICE_LOST?500ms:100ms;
                    events.wait_for(lock,delay,[&]{return revision!=serial;});
                } else {
                    events.wait(lock,[&]{return revision!=serial;});
                }
                last=Clock::now();
            }
        }
        lock.unlock();
        renderer->transitionGuestCache(false);
        renderer.reset(); active={}; lock.lock();
        busyGeneration=0; state("stopped");
    }
private:
    // Caller holds the session mutex; offscreen preparation can identify the driver before a window exists.
    void updateGpu(const VkPhysicalDeviceProperties& props, bool validation) {
        diag.gpu=props.deviceName; diag.driver=props.driverVersion; diag.vendor=props.vendorID;
        diag.device=props.deviceID; diag.validation=validation;
        diag.api=std::to_string(VK_VERSION_MAJOR(props.apiVersion))+"."+
                 std::to_string(VK_VERSION_MINOR(props.apiVersion))+"."+
                 std::to_string(VK_VERSION_PATCH(props.apiVersion));
    }

    void recordError(const VkFailure& e) {
        std::string text=e.what();
        const char* step="other";
        if (text.find("ShaderModule")!=text.npos) step="shader_module";
        else if (text.find("PipelineCache")!=text.npos) step="pipeline_cache";
        else if (text.find("GraphicsPipelines")!=text.npos) step="graphics_pipeline";
        else if (e.result==VK_ERROR_DEVICE_LOST || text.find("Device")!=text.npos) step="device";
        diag.pipeline.busy=false;
        ++diag.pipelineErrorSerial;
        diag.pipelineErrorStep=step;
        diag.pipelineErrorCode=e.result;
    }
    // state is called with mutex held. Avoid logging each frame.
    void state(const std::string& value,const std::string& message={}) {
        if (diag.state==value && diag.message==message) return;
        diag.state=value; diag.message=message;
        __android_log_print(ANDROID_LOG_INFO,"PJDVPreview","state=%s generation=%lld frames=%llu %s",
            value.c_str(),static_cast<long long>(diag.generation),static_cast<unsigned long long>(diag.frames),
            message.c_str());
    }
    const std::string cacheDir, appVersion;
    std::string sourceManifest="host-only";
    bool automatic;
    int pendingCacheAction=0;
    bool prepareRequested=false;
    std::mutex mutex;
    std::condition_variable events;
    uint64_t revision=0;
    int64_t busyGeneration=0;
    GuestFrameMailbox guestMailbox;
    std::shared_ptr<const pjdv::GuestSpriteGeometry::Sample> isolatedSample;
    uint32_t isolatedIndex{};
    bool runningFlag=false,stopping=false;
    Target target;
    Diagnostics diag;
};

// The registry retains a closing session until its worker has stopped all
// presentation. Java can poll the retirement acknowledgement after destroy().
std::mutex registryMutex;
std::unordered_map<jlong,std::shared_ptr<Session>> sessions;
jlong nextId=0;
std::shared_ptr<Session> lookup(jlong id) {
    std::lock_guard lock(registryMutex);
    auto i=sessions.find(id); return i==sessions.end()?nullptr:i->second;
}
}

extern "C" uint64_t pjdvBeginGuestOutput(uint64_t id) {
    auto session=lookup(id); return session ? session->beginGuestOutput() : 0;
}
extern "C" void pjdvEndGuestOutput(uint64_t id,uint64_t run) {
    if (auto session=lookup(id)) session->endGuestOutput(run);
}
extern "C" void pjdvGuestOutputClear(uint64_t id,uint64_t run,uint64_t window,uint64_t texture,uint32_t index,const float *rgba){
    if(!rgba)return;
    if(auto session=lookup(id))session->completeClear({run,window,texture,index},{rgba[0],rgba[1],rgba[2],rgba[3]});
}
extern "C" void pjdvGuestOutputPresent(uint64_t id,uint64_t run,uint64_t window,uint64_t texture,uint32_t index) {
    if (auto session=lookup(id)) session->presentGuestOutput({run,window,texture,index});
}
bool pjdvPresentGuestViOutput(uint64_t id,uint64_t run,uint64_t window,uint64_t texture,uint32_t index,
                              const float* clear,GuestDisplayReceipt done) {
    auto s=lookup(id);
    if(!s || !done)return false;
    GuestFrameMailbox::Key key{run,window,texture,index};
    return clear ? s->completeClear(key,{clear[0],clear[1],clear[2],clear[3]},std::move(done))
                 : s->presentGuestOutput(key,std::move(done));
}
bool pjdv::pjdvStageSpriteDraw(uint64_t id,uint64_t run,uint32_t index,std::shared_ptr<const pjdv::GuestSpriteGeometry::Sample> d){
    auto s=lookup(id);return s && s->stageIsolated(run,index,std::move(d));
}
bool pjdvPrepareGuestOutput(uint64_t id,GuestFrameMailbox::Key key,GuestWindowImages::Encode encode) {
    auto session=lookup(id); return session && session->prepareGuestOutput(key,std::move(encode));
}

namespace {
std::string fromJava(JNIEnv* env, jstring input) {
    if (!input) return {};
    const char* chars=env->GetStringUTFChars(input,nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(input,chars);
    return out;
}
}

extern "C" JNIEXPORT jlong JNICALL Java_org_pjdv_android_NativePreview_create(JNIEnv* env,jobject,
        jstring cacheDir,jstring version,jboolean automatic) {
    std::lock_guard lock(registryMutex);
    const jlong id=++nextId;
    try {
        auto session=std::make_shared<Session>(fromJava(env,cacheDir),fromJava(env,version),automatic);
        sessions.emplace(id,session);
        std::thread([session,id]{
            session->run();
            std::lock_guard finished(registryMutex);
            sessions.erase(id);
        }).detach();
        return id;
    } catch (const std::exception& e) {
        sessions.erase(id);
        __android_log_print(ANDROID_LOG_ERROR,"PJDVPreview","Cannot start preview worker: %s",e.what());
        return 0;
    }
}
extern "C" JNIEXPORT void JNICALL Java_org_pjdv_android_NativePreview_surface(JNIEnv* env,jobject,jlong id,
    jlong generation,jobject surface,jint width,jint height) {
    if (auto session=lookup(id)) {
        Window window;
        if (surface) {
            ANativeWindow* native=ANativeWindow_fromSurface(env,surface);
            if (!native) return;
            window=Window(native,ANativeWindow_release);
        }
        session->update({std::move(window),generation,static_cast<uint32_t>(std::max(0,width)),
                         static_cast<uint32_t>(std::max(0,height))});
    }
}
extern "C" JNIEXPORT jboolean JNICALL Java_org_pjdv_android_NativePreview_retired(JNIEnv*,jobject,jlong id,jlong gen) {
    auto session=lookup(id); return !session || session->retired(gen);
}
extern "C" JNIEXPORT void JNICALL Java_org_pjdv_android_NativePreview_running(JNIEnv*,jobject,jlong id,jboolean enabled) {
    if (auto session=lookup(id)) session->running(enabled);
}
extern "C" JNIEXPORT jstring JNICALL Java_org_pjdv_android_NativePreview_status(JNIEnv* env,jobject,jlong id) {
    auto session=lookup(id);
    return env->NewStringUTF(session?session->status().c_str():"{\"state\":\"stopped\"}");
}
extern "C" JNIEXPORT void JNICALL Java_org_pjdv_android_NativePreview_destroy(JNIEnv*,jobject,jlong id) {
    if (auto session=lookup(id)) session->stop();
}

extern "C" JNIEXPORT void JNICALL Java_org_pjdv_android_NativePreview_cacheAction(JNIEnv* env,jobject,jlong id,
        jint action,jstring fingerprint,jboolean automatic) {
    if (auto session=lookup(id)) session->configureCache(action,fromJava(env,fingerprint),automatic);
}
