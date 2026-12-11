"""Integrate the standalone title's display hooks into the pinned Eden checkout."""
import sys
from pathlib import Path
source = Path(sys.argv[1])
here = Path(__file__).parent

def copy(name, directory):
    content = (here / name).read_bytes()
    output = source / "src" / directory / name
    if not output.exists() or output.read_bytes() != content:
        output.write_bytes(content)

def patch(path, original, replacement):
    target = source / "src" / path
    text = target.read_text()
    if replacement in text:
        return
    if text.count(original) != 1:
        raise ValueError(f"Unexpected upstream source: {path}: {original}")
    target.write_text(text.replace(original, replacement))

copy("pjdv_display_policy.h", "common")
renderer = "video_core/renderer_vulkan/renderer_vulkan.cpp"
swap = "video_core/renderer_vulkan/vk_swapchain.cpp"
window = "android/app/src/main/jni/emu_window/emu_window.cpp"
native = "android/app/src/main/jni/native.cpp"
for name in (renderer, swap, window, native):
    target = source / "src" / name
    prefix = '#include "common/pjdv_display_policy.h"\n'
    if name == native:
        prefix += "#include <android/log.h>\n"
    sentinel = target.read_text().split("#include", 1)[0]
    if prefix not in target.read_text():
        target.write_text(target.read_text().replace(sentinel, sentinel+prefix, 1))

patch(renderer, "    Frame* frame = present_manager.GetRenderFrame();", """    // Keep guest VI, timing, applet capture and screenshot work at the original cadence.
    static thread_local PjdvDisplay::PresentClock clock;
    if (!clock.allow(std::chrono::steady_clock::now(), PjdvDisplay::fps.load(std::memory_order_relaxed),
                     PjdvDisplay::generation.load(std::memory_order_relaxed))) {
        gpu.RendererFrameEndNotify();
        rasterizer.TickFrame();
        return;
    }
    Frame* frame = present_manager.GetRenderFrame();""")
patch(swap, "switch (const VkResult result = present_queue.Present(present_info)) {", """const VkResult result = present_queue.Present(present_info);
    if (result == VK_SUCCESS || result == VK_SUBOPTIMAL_KHR)
        PjdvDisplay::presents.fetch_add(1, std::memory_order_relaxed);
    switch (result) {""")
patch(window, "float EmuWindow_Android::GetFrameRateHint() const {", """float EmuWindow_Android::GetFrameRateHint() const {
    if (const int rate = PjdvDisplay::fps.load(std::memory_order_relaxed); rate != 0)
        return static_cast<float>(rate);""")
patch(native, '} // extern "C"', '''JNIEXPORT jboolean JNICALL Java_org_pjdv_android_GameDisplayBackend_configure(
    JNIEnv*, jclass, jint height, jint fps) {
    if ((height != 0 && height != 720 && height != 1080) || (fps != 30 && fps != 60))
        return JNI_FALSE;
    PjdvDisplay::height.store(height);
    PjdvDisplay::fps.store(fps);
    PjdvDisplay::generation.fetch_add(1);
    __android_log_print(ANDROID_LOG_INFO, "PJDVDisplay", "mode scene_target=%d present_target=%d guest_speed=100", height, fps);
    return JNI_TRUE;
}
JNIEXPORT jlong JNICALL Java_org_pjdv_android_GameDisplayBackend_presentCount(JNIEnv*, jclass) {
    return static_cast<jlong>(PjdvDisplay::presents.load(std::memory_order_relaxed));
}

} // extern "C"''')

# Resize an already bound Java Surface without acquiring another ANativeWindow reference.
patch(native, 'void Java_org_yuzu_yuzu_1emu_NativeLibrary_surfaceChanged',
      'JNIEXPORT void JNICALL Java_org_pjdv_android_GameDisplayBackend_refreshWindowSize(JNIEnv*, jclass) {\n'
      '    EmulationSession::GetInstance().SurfaceChanged();\n}\n'
      'void Java_org_yuzu_yuzu_1emu_NativeLibrary_surfaceChanged')

copy("pjdv_scene_profile.inc", "core/file_sys")
copy("pjdv_stock_adp.inc", "core/file_sys")
layer = "core/file_sys/patch_manager.cpp"
patch(layer, '#include "core/file_sys/pjdv_effective_fonts.inc"', '#include "core/file_sys/pjdv_effective_fonts.inc"\n#include "core/file_sys/pjdv_scene_profile.inc"')
patch(layer, '''    if ((type != ContentRecordType::Program && type != ContentRecordType::Data &&''', '''    bool scene_requested = false;
#ifdef __ANDROID__
    scene_requested = (type == ContentRecordType::Program || type == ContentRecordType::Data)
                       && PjdvScene::requested(title_id);
#endif
    if ((type != ContentRecordType::Program && type != ContentRecordType::Data &&''')
patch(layer, '(load_dir == nullptr && sdmc_load_dir == nullptr)) {', '(!scene_requested && load_dir == nullptr && sdmc_load_dir == nullptr)) {')
patch(layer, '''    std::vector<VirtualDir> patch_dirs = load_dir->GetSubdirectories();
    if (std::find(disabled.cbegin(), disabled.cend(), "SDMC") == disabled.cend())''', '''    std::vector<VirtualDir> patch_dirs;
    if (load_dir) patch_dirs = load_dir->GetSubdirectories();
    if (sdmc_load_dir && std::find(disabled.cbegin(), disabled.cend(), "SDMC") == disabled.cend())''')
patch(layer, '''    if (layers.empty() && layers_ext.empty())''', '''    if (!scene_requested && layers.empty() && layers_ext.empty())''')
patch(layer, '''    layers.emplace_back(std::move(extracted));''', '''#ifdef __ANDROID__
    if (scene_requested) {
        if (auto verified = PjdvScene::overlay(title_id, extracted, layers))
            layers.emplace_back(std::move(verified));
        if (layers.empty() && layers_ext.empty()) return;
    }
#endif
    layers.emplace_back(std::move(extracted));''')
