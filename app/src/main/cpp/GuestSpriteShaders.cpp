#include "GuestSpriteShaders.h"
#include <jni.h>
#include <array>
#include <mutex>

namespace {
std::mutex lock;
std::array<std::shared_ptr<const pjdv::SpriteShaders>,3> pairs;
bool loadWords(JNIEnv* env,jbyteArray bytes,std::vector<uint32_t>& words) {
    if (!bytes) return false;
    const auto count=env->GetArrayLength(bytes);
    if (count<20 || (count&3) || count>32768) return false;
    words.resize(size_t(count)/4);
    env->GetByteArrayRegion(bytes,0,count,reinterpret_cast<jbyte*>(words.data()));
    return !env->ExceptionCheck() && words.front()==0x07230203u;
}
}

std::shared_ptr<const pjdv::SpriteShaders> pjdv::guestSpriteShaders(unsigned kind) {
    std::lock_guard guard(lock);
    return kind<pairs.size()?pairs[kind]:nullptr;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_pjdv_android_NativePreview_cacheGuestShaderPair(
        JNIEnv* env,jobject,jint kind,jbyteArray vs,jbyteArray fs,jbyteArray constants) {
    if (kind<0 || unsigned(kind)>=pairs.size()) return false;
    if (!vs && !fs && !constants) {
        std::lock_guard guard(lock);
        pairs[kind].reset();
        return true;
    }
    auto next=std::make_shared<pjdv::SpriteShaders>();
    if (!loadWords(env,vs,next->vertex) || !loadWords(env,fs,next->fragment)) return false;
    if (!constants || env->GetArrayLength(constants)!=256) return false;
    next->fragmentConstants.resize(256);
    env->GetByteArrayRegion(constants,0,256,reinterpret_cast<jbyte*>(next->fragmentConstants.data()));
    if (env->ExceptionCheck()) return false;
    std::lock_guard guard(lock);
    pairs[kind]=std::move(next);
    return true;
}
