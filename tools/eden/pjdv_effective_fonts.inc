// Android adapter for the updated, fully layered PJDV program RomFS.
#include <atomic>
#include <mutex>
#include <jni.h>
#include "common/android/android_common.h"
#include "common/android/id_cache.h"
#include "core/file_sys/romfs.h"
#include "core/file_sys/vfs/vfs_layered.h"
#include "core/file_sys/vfs/vfs_real.h"

namespace PjdvFont {
std::atomic<bool> enabled{};
std::once_flag setup;
jclass bridge{};
jmethodID verify{}, mounted{};
thread_local FileSys::VirtualDir winning;
thread_local FileSys::VirtualFile source;
struct ClearView { ~ClearView(){source.reset();winning.reset();} };

FileSys::VirtualFile apply(FileSys::VirtualFile original) {
    if (!original || !enabled.load(std::memory_order_acquire)) return original;
    auto* env=Common::Android::GetEnvForThread();
    if (!env || winning) return original;
    ClearView release;
    winning=FileSys::ExtractRomFS(original);
    if (!winning) return original;
    auto local=static_cast<jstring>(env->CallStaticObjectMethod(bridge,verify));
    if(env->ExceptionCheck()){env->ExceptionClear();return original;}
    if(!local)return original;
    const std::string path=Common::Android::GetJString(env,local);
    env->DeleteLocalRef(local);
    if(path.empty())return original;
    struct Mount {
        FileSys::RealVfsFilesystem files;
        FileSys::VirtualFile packed;
    };
    auto m=std::make_shared<Mount>();
    auto overlay=m->files.OpenDirectory(path,FileSys::OpenMode::Read);
    if(!overlay || overlay->GetSubdirectories().empty())return original;
    auto merged=FileSys::LayeredVfsDirectory::MakeLayeredDirectory({overlay,winning});
    m->packed=FileSys::CreateRomFS(std::move(merged));
    if(!m->packed)return original;
    env->CallStaticVoidMethod(bridge,mounted);
    if(env->ExceptionCheck()){env->ExceptionClear();return original;}
    LOG_INFO(Loader,"PJDV scoped font mounted after effective source verification");
    // RealVfsFile retains its filesystem by reference. The alias owns both the
    // filesystem and packed result until the guest releases this RomFS.
    return FileSys::VirtualFile(m,m->packed.get());
}
}

extern "C" JNIEXPORT void JNICALL Java_org_pjdv_android_EdenEffectiveFonts_enableResolver(
    JNIEnv* env,jclass cls,jboolean requested) {
    if(requested){
        std::call_once(PjdvFont::setup,[&] {
            PjdvFont::bridge=static_cast<jclass>(env->NewGlobalRef(cls));
            PjdvFont::verify=env->GetStaticMethodID(cls,"verifyWinning","()Ljava/lang/String;");
            PjdvFont::mounted=env->GetStaticMethodID(cls,"mounted","()V");
        });
    }
    PjdvFont::enabled.store(requested && PjdvFont::bridge && PjdvFont::verify && PjdvFont::mounted,
                            std::memory_order_release);
}
extern "C" JNIEXPORT jlong JNICALL Java_org_pjdv_android_EdenEffectiveFonts_selectSource(
    JNIEnv* env,jclass,jstring relative) {
    PjdvFont::source.reset();
    if(!relative || !PjdvFont::winning)return -1;
    auto path=Common::Android::GetJString(env,relative);
    if(path.empty() || path.size()>240 || path.front()=='/' || path.find("..")!=path.npos ||
       path.find('\\')!=path.npos || !path.starts_with("rom"))return -1;
    auto file=PjdvFont::winning->GetFileRelative(path);
    if(!file || !file->IsReadable() || !file->GetSize() || file->GetSize()>(64u<<20))return -1;
    PjdvFont::source=std::move(file);
    return static_cast<jlong>(PjdvFont::source->GetSize());
}
extern "C" JNIEXPORT jint JNICALL Java_org_pjdv_android_EdenEffectiveFonts_readSource(
    JNIEnv* env,jclass,jlong offset,jbyteArray buffer,jint start,jint length) {
    if(!PjdvFont::source || !buffer || offset<0 || start<0 || length<0 || length>65536 ||
       start>env->GetArrayLength(buffer)-length)return -1;
    const size_t size=PjdvFont::source->GetSize();
    if(static_cast<uint64_t>(offset)>size || size_t(length)>size-size_t(offset))return -1;
    std::array<u8,65536> data;
    if(PjdvFont::source->Read(data.data(),size_t(length),size_t(offset))!=size_t(length))return -1;
    env->SetByteArrayRegion(buffer,start,length,reinterpret_cast<const jbyte*>(data.data()));
    return env->ExceptionCheck() ? -1 : length;
}
