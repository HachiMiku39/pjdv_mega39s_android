"""Integrate the standalone title's display hooks into the pinned Eden checkout."""
import sys
import hashlib
import subprocess
from pathlib import Path
source = Path(sys.argv[1])
here = Path(__file__).parent

# The preview13 generator inlined the old replay code. Rebuild only those
# exact generated outputs from the pinned checkout. Never reset local edits.
def upgrade_previous_replay():
    generated = {
        "renderer_vulkan.cpp": "06e3d7b55ec8980391d3e89a2f50577a2d362c1fc2340d2b8190864258cc36f0",
        "vk_rasterizer.cpp": "6e94473dd222ec21448f17c67a3ec289c5e79b0c744506be6746b40cfbe008b9",
        "vk_present_manager.cpp": "5ff2c5b35b8abf95120ade1ae8168f15d8e55e0b9b493c6fcbf65ea1c9b6f8ed",
        "vk_present_manager.h": "8192be6a352f2eed77e928a2e0d116db47806c4499ea73a9c9be755a30750270",
    }
    pinned = "58c1e20ee58efa3900ba616207d460886214480b"
    for name, digest in generated.items():
        path = Path("src/video_core/renderer_vulkan") / name
        target = source / path
        if target.is_symlink() or hashlib.sha256(target.read_bytes()).hexdigest() != digest:
            continue
        original = subprocess.check_output(
            ["git", "-C", str(source), "show", f"{pinned}:{path.as_posix()}"])
        target.write_bytes(original)


upgrade_previous_replay()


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

# Later patches extend these blocks, so the entire original replacement no
# longer matches on a second build. Only accept a unique surviving marker.
def patch_if_missing(marker, path, original, replacement):
    text = (source / "src" / path).read_text()
    if marker not in replacement or text.count(marker) > 1:
        raise ValueError(f"Invalid display hook marker in {path}: {marker}")
    if marker not in text:
        patch(path, original, replacement)

copy("pjdv_display_policy.h", "common")
copy("pjdv_timing.h", "common")
renderer = "video_core/renderer_vulkan/renderer_vulkan.cpp"
rasterizer_cpp = "video_core/renderer_vulkan/vk_rasterizer.cpp"
gfx_pipe_h = "video_core/renderer_vulkan/vk_graphics_pipeline.h"
present_mgr_h = "video_core/renderer_vulkan/vk_present_manager.h"
present_mgr_cpp = "video_core/renderer_vulkan/vk_present_manager.cpp"
swap = "video_core/renderer_vulkan/vk_swapchain.cpp"
window = "android/app/src/main/jni/emu_window/emu_window.cpp"
native = "android/app/src/main/jni/native.cpp"
device = "video_core/vulkan_common/vulkan_device.cpp"

for name in (renderer, swap, window, native):
    target = source / "src" / name
    prefix = '#include "common/pjdv_display_policy.h"\n'
    if name == native:
        prefix += "#include <android/log.h>\n"
    if name in (swap, present_mgr_cpp):
        prefix += "#include <ctime>\n"
    sentinel = target.read_text().split("#include", 1)[0]
    if prefix not in target.read_text():
        target.write_text(target.read_text().replace(sentinel, sentinel+prefix, 1))

for path in (device, native, renderer, rasterizer_cpp, present_mgr_cpp, swap):
    target = source / "src" / path
    code = target.read_text()
    include = '#include "common/pjdv_timing.h"\n'
    if include not in code:
        target.write_text(code.replace("#include ", include + "#include ", 1))

# Ensure android/log.h is available in renderer and rasterizer for read-only probe logging.
for path in (renderer, rasterizer_cpp):
    target = source / "src" / path
    code = target.read_text()
    if "#include <android/log.h>" not in code:
        target.write_text(code.replace('#include "common/pjdv_timing.h"\n',
                                       '#include "common/pjdv_timing.h"\n#include <android/log.h>\n', 1))

patch(gfx_pipe_h,
      "    bool HasDynamicVertexInput() const noexcept { return key.state.dynamic_vertex_input; }",
      "    const GraphicsPipelineCacheKey& PjdvKey() const noexcept { return key; }\n"
      "    bool HasDynamicVertexInput() const noexcept { return key.state.dynamic_vertex_input; }")

patch_if_missing('PjdvTiming::drawProbeCount.fetch_add(1, std::memory_order_relaxed)', rasterizer_cpp,
      "        scheduler.Record([draw_params](vk::CommandBuffer cmdbuf) {",
      """        if (PjdvTiming::drawProbeState.load(std::memory_order_relaxed) == 2) {
            const auto n = PjdvTiming::drawProbeCount.fetch_add(1, std::memory_order_relaxed);
            if (n < 1500) {
                const auto& r = maxwell3d->regs;
                const auto& rt0 = r.rt[0];
                const auto& sc0 = r.scissor_test[0];
                const auto* pipe = pipeline_cache.CurrentGraphicsPipeline();
                const auto vs_h = pipe ? pipe->PjdvKey().unique_hashes[1] : 0ULL;
                const auto fs_h = pipe ? pipe->PjdvKey().unique_hashes[5] : 0ULL;
                const unsigned blends = r.blend.enable[0] ? 1U : 0U;
                __android_log_print(
                    ANDROID_LOG_INFO, "PJDVDraw",
                    "n=%u idx=%u rt=%010llx %ux%u fmt=%u d=%u b=%u v=%u inst=%u sc=%u,%u,%u,%u vs=%016llx fs=%016llx",
                    n, draw_params.is_indexed ? 1U : 0U,
                    static_cast<unsigned long long>(rt0.Address()),
                    rt0.width, rt0.height, static_cast<unsigned>(rt0.format),
                    r.depth_test_enable ? 1U : 0U, blends,
                    draw_params.num_vertices, draw_params.num_instances,
                    static_cast<unsigned>(sc0.min_x), static_cast<unsigned>(sc0.min_y),
                    static_cast<unsigned>(sc0.max_x), static_cast<unsigned>(sc0.max_y),
                    static_cast<unsigned long long>(vs_h),
                    static_cast<unsigned long long>(fs_h));
            }
        }
        scheduler.Record([draw_params](vk::CommandBuffer cmdbuf) {""")

patch(present_mgr_h, """struct Frame {
    u32 width;""", """struct Frame {
    std::uint64_t pjdv_source_id{};
    std::uint8_t pjdv_frame_kind{};
    bool pjdv_complete{};
    std::uint64_t pjdv_tick{};
    vk::Buffer pjdv_probe;
    u32 width;""")

patch(present_mgr_cpp, "    // Present\n    swapchain.Present(render_semaphore);",
      "    // Present\n"
      "    PjdvTiming::setCurrentPresentMeta(frame->pjdv_source_id,\n"
      "                                      static_cast<PjdvTiming::FrameKind>(frame->pjdv_frame_kind));\n"
      "    swapchain.Present(render_semaphore);")

patch_if_missing('static thread_local PjdvDisplay::PresentClock clock;', renderer, "    Frame* frame = present_manager.GetRenderFrame();", """    // Keep guest VI, timing, applet capture and screenshot work at the original cadence.
    static thread_local PjdvDisplay::PresentClock clock;
    if (!clock.allow(std::chrono::steady_clock::now(), PjdvDisplay::fps.load(std::memory_order_relaxed),
                     PjdvDisplay::generation.load(std::memory_order_relaxed))) {
        gpu.RendererFrameEndNotify();
        rasterizer.TickFrame();
        return;
    }
    Frame* frame = present_manager.GetRenderFrame();
    frame->pjdv_source_id = PjdvTiming::recordMainFrame();
    frame->pjdv_frame_kind = static_cast<std::uint8_t>(PjdvTiming::FrameKind::Main);
    {
        int expected = 2;
        if (PjdvTiming::drawProbeState.compare_exchange_strong(expected, 3, std::memory_order_relaxed)) {
            __android_log_print(ANDROID_LOG_INFO, "PJDVDraw", "END count=%u",
                                PjdvTiming::drawProbeCount.load(std::memory_order_relaxed));
        } else {
            expected = 1;
            if (PjdvTiming::drawProbeState.compare_exchange_strong(expected, 2, std::memory_order_relaxed)) {
                PjdvTiming::drawProbeCount.store(0, std::memory_order_relaxed);
                __android_log_print(ANDROID_LOG_INFO, "PJDVDraw", "BEGIN");
            }
        }
    }""")
if "PjdvDisplay::presents.fetch_add(" not in (source / "src" / swap).read_text():
    patch(swap, "switch (const VkResult result = present_queue.Present(present_info)) {", """const VkResult result = present_queue.Present(present_info);
    if (result == VK_SUCCESS || result == VK_SUBOPTIMAL_KHR)
        PjdvDisplay::presents.fetch_add(1, std::memory_order_relaxed);
    switch (result) {""")
patch(swap, "    swapchain = device.GetLogical().CreateSwapchainKHR(swapchain_ci);",
      "    swapchain = device.GetLogical().CreateSwapchainKHR(swapchain_ci);\n"
      "    PjdvTiming::onSwapchainCreated();")
patch(window, "float EmuWindow_Android::GetFrameRateHint() const {", """float EmuWindow_Android::GetFrameRateHint() const {
    if (const int rate = PjdvDisplay::fps.load(std::memory_order_relaxed); rate != 0)
        return static_cast<float>(rate);""")
patch_if_missing('JNIEXPORT jboolean JNICALL Java_org_pjdv_android_GameDisplayBackend_configure(', native, '} // extern "C"', '''JNIEXPORT jboolean JNICALL Java_org_pjdv_android_GameDisplayBackend_configure(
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
JNIEXPORT void JNICALL Java_org_pjdv_android_GameDisplayBackend_setFramePacing(JNIEnv*, jclass, jboolean enabled) {
    PjdvTiming::pacingEnabled.store(enabled == JNI_TRUE, std::memory_order_relaxed);
    PjdvTiming::pacedFrames.store(0, std::memory_order_relaxed);
    PjdvTiming::skippedPaceFrames.store(0, std::memory_order_relaxed);
    __android_log_print(ANDROID_LOG_INFO, "PJDVDisplay", "pacing=%d", enabled == JNI_TRUE ? 1 : 0);
}
JNIEXPORT void JNICALL Java_org_pjdv_android_GameDisplayBackend_setPhysicalRefreshHz(JNIEnv*, jclass, jfloat hz) {
    const std::uint64_t ns = (hz > 1.0f && hz <= 1000.0f)
        ? static_cast<std::uint64_t>(1e9 / static_cast<double>(hz) + 0.5) : 0ULL;
    PjdvTiming::physicalRefreshNs.store(ns, std::memory_order_relaxed);
    __android_log_print(ANDROID_LOG_INFO, "PJDVDisplay", "phys_hz=%.2f phys_ns=%llu",
                        static_cast<double>(hz), static_cast<unsigned long long>(ns));
}
JNIEXPORT void JNICALL Java_org_pjdv_android_GameDisplayBackend_armDrawProbe(JNIEnv*, jclass) {
    PjdvTiming::drawProbeCount.store(0, std::memory_order_relaxed);
    PjdvTiming::drawProbeState.store(1, std::memory_order_release);
    __android_log_print(ANDROID_LOG_INFO, "PJDVDraw", "ARMED");
}
JNIEXPORT jlongArray JNICALL Java_org_pjdv_android_GameDisplayBackend_timingCounters(JNIEnv* env, jclass) {
    const jlong values[12] = {
        static_cast<jlong>(PjdvTiming::mainFrames.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvTiming::extraNoteFrames.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvTiming::actualPresentCount.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvTiming::lastPresentNs.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvTiming::swapchainGen.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvTiming::enabledDevice.load(std::memory_order_relaxed) ? 1 : 0),
        static_cast<jlong>(PjdvTiming::failedAtomic.load(std::memory_order_relaxed) ? 1 : 0),
        static_cast<jlong>(PjdvTiming::active.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvTiming::droppedMetaCount.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvTiming::refreshDurationNs.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvTiming::pacedFrames.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvTiming::skippedPaceFrames.load(std::memory_order_relaxed)),
    };
    jlongArray result = env->NewLongArray(12);
    if (result) env->SetLongArrayRegion(result, 0, 12, values);
    return result;
}

} // extern "C"''')

# Resize an already bound Java Surface without acquiring another ANativeWindow reference.
patch(native, 'void Java_org_yuzu_yuzu_1emu_NativeLibrary_surfaceChanged',
      'JNIEXPORT void JNICALL Java_org_pjdv_android_GameDisplayBackend_refreshWindowSize(JNIEnv*, jclass) {\n'
      '    EmulationSession::GetInstance().SurfaceChanged();\n}\n'
      'void Java_org_yuzu_yuzu_1emu_NativeLibrary_surfaceChanged')

copy("pjdv_scene_profile.inc", "core/file_sys")
copy("pjdv_style_args.h", "core/file_sys")
copy("pjdv_style_session.h", "core/file_sys")
copy("pjdv_visual_style.inc", "core/file_sys")
copy("pjdv_stock_adp.inc", "core/file_sys")
layer = "core/file_sys/patch_manager.cpp"
patch(layer, '#include "core/file_sys/pjdv_effective_fonts.inc"', '#include "core/file_sys/pjdv_effective_fonts.inc"\n#include "core/file_sys/pjdv_scene_profile.inc"')
patch_if_missing('bool scene_requested = false;', layer, '''    if ((type != ContentRecordType::Program && type != ContentRecordType::Data &&''', '''    bool scene_requested = false;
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
patch_if_missing('if (auto verified = PjdvScene::overlay', layer, '''    layers.emplace_back(std::move(extracted));''', '''#ifdef __ANDROID__
    if (scene_requested) {
        if (auto verified = PjdvScene::overlay(title_id, extracted, layers))
            layers.emplace_back(std::move(verified));
        if (layers.empty() && layers_ext.empty()) return;
    }
#endif
    layers.emplace_back(std::move(extracted));''')

# Only a running base game may use the visual profile. DLC and metadata stay untouched.
patch(layer, '#include "core/file_sys/pjdv_scene_profile.inc"', """#include "core/file_sys/pjdv_scene_profile.inc"
#include "core/file_sys/pjdv_visual_style.inc" """.rstrip())
# Accept the previous preview14 QA checkout without duplicating its hook.
if 'PjdvStyle::MountReport report{visual.mode};' in (source / "src" / layer).read_text():
    patch(layer, 'PjdvStyle::MountReport report{visual.mode};', 'PjdvStyle::MountReport report{visual};')
patch(layer, '                       && PjdvScene::requested(title_id);', """                       && PjdvScene::requested(title_id);
    const auto visual = (title_id == PjdvScene::Base && type == ContentRecordType::Program)
        ? PjdvStyle::current() : PjdvStyle::Selection{};
    auto visualResult = PjdvStyle::Result::Off;
    scene_requested = scene_requested || visual.mode != 0;
    PjdvStyle::MountReport report{visual};""")
patch(layer, """        if (auto verified = PjdvScene::overlay(title_id, extracted, layers))
            layers.emplace_back(std::move(verified));""", """        if (visual.mode) {
            visualResult = PjdvStyle::mount(visual, extracted, layers);
            if (visualResult == PjdvStyle::Result::InvalidArgs) report.result = visualResult;
        }
        if (PjdvScene::requested(title_id)) {
            if (auto verified = PjdvScene::overlay(title_id, extracted, layers))
                layers.emplace_back(std::move(verified));
        }""")
packed_marker = """    LOG_INFO(Loader, "    RomFS: LayeredFS patches applied successfully");
    romfs = std::move(packed);"""
patch(layer, packed_marker, packed_marker + """
#ifdef __ANDROID__
    if (visual.mode) report.result = visualResult;
#endif""")

# Optional device-side actual presentation feedback. Ordinary gameplay does not
# add a present-time structure or query the driver's timing history.
patch(device, "    logical = vk::Device::Create(physical, queue_cis,", """    const bool pjdvTimingAvailable =
        surface != VK_NULL_HANDLE && supported_extensions.contains(VK_GOOGLE_DISPLAY_TIMING_EXTENSION_NAME);
    if (pjdvTimingAvailable) loaded_extensions.insert(VK_GOOGLE_DISPLAY_TIMING_EXTENSION_NAME);
    PjdvTiming::enabledDevice.store(pjdvTimingAvailable);
    logical = vk::Device::Create(physical, queue_cis,""")

patch(swap, """    const VkPresentInfoKHR present_info{
        .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
        .pNext = nullptr,""", """    const auto [frame_source_id, frame_kind] = PjdvTiming::takeCurrentPresentMeta();
    const unsigned capture = PjdvTiming::active.load(std::memory_order_acquire);
    const bool pacing = PjdvTiming::pacingEnabled.load(std::memory_order_relaxed) &&
                        PjdvDisplay::fps.load(std::memory_order_relaxed) == 60;
    const std::uint32_t sc_gen = PjdvTiming::swapchainGen.load(std::memory_order_relaxed);
    PFN_vkGetPastPresentationTimingGOOGLE timing = nullptr;
    static thread_local uint32_t next_id = 0;
    static thread_local PjdvTiming::PresentPacer pacer;
    VkPresentTimeGOOGLE requested{};
    VkPresentTimesInfoGOOGLE timing_info{};
    if ((capture || pacing) && PjdvTiming::enabledDevice.load(std::memory_order_relaxed)) {
        timing = reinterpret_cast<PFN_vkGetPastPresentationTimingGOOGLE>(
            device.GetDispatchLoader().vkGetDeviceProcAddr(*device.GetLogical(),
                                                            "vkGetPastPresentationTimingGOOGLE"));
        if (timing) {
            if (++next_id == 0) ++next_id;
            requested.presentID = next_id;
            if (pacing) {
                std::uint64_t refresh_ns = PjdvTiming::refreshDurationNs.load(std::memory_order_relaxed);
                if (refresh_ns == 0) {
                    const auto get_refresh = reinterpret_cast<PFN_vkGetRefreshCycleDurationGOOGLE>(
                        device.GetDispatchLoader().vkGetDeviceProcAddr(
                            *device.GetLogical(), "vkGetRefreshCycleDurationGOOGLE"));
                    if (get_refresh) {
                        VkRefreshCycleDurationGOOGLE rc{};
                        if (get_refresh(*device.GetLogical(), *swapchain, &rc) == VK_SUCCESS && rc.refreshDuration > 0) {
                            refresh_ns = rc.refreshDuration;
                            PjdvTiming::refreshDurationNs.store(refresh_ns, std::memory_order_relaxed);
                        }
                    }
                }
                const std::uint64_t phys_ns = PjdvTiming::physicalRefreshNs.load(std::memory_order_relaxed);
                // Prefer the Android physical display mode period when the Vulkan driver reports
                // only the app's requested 60 Hz frame rate (e.g. HyperOS on a 120 Hz panel).
                const std::uint64_t effective_ns =
                    (phys_ns > 0 && (refresh_ns == 0 || phys_ns * 10 < refresh_ns * 9))
                        ? phys_ns : refresh_ns;
                struct timespec ts{};
                clock_gettime(CLOCK_MONOTONIC, &ts);
                const std::uint64_t now_ns =
                    static_cast<std::uint64_t>(ts.tv_sec) * 1000000000ULL +
                    static_cast<std::uint64_t>(ts.tv_nsec);
                if (frame_kind == PjdvTiming::FrameKind::ExtraNote) {
                    requested.desiredPresentTime = pacer.nextDesiredExtra(now_ns, effective_ns);
                    if (requested.desiredPresentTime > 0) {
                        PjdvTiming::pacedFrames.fetch_add(1, std::memory_order_relaxed);
                    } else {
                        PjdvTiming::skippedPaceFrames.fetch_add(1, std::memory_order_relaxed);
                    }
                } else {
                    requested.desiredPresentTime = pacer.nextDesired(sc_gen, now_ns, effective_ns, 60);
                    if (requested.desiredPresentTime > 0) {
                        PjdvTiming::pacedFrames.fetch_add(1, std::memory_order_relaxed);
                    } else {
                        PjdvTiming::skippedPaceFrames.fetch_add(1, std::memory_order_relaxed);
                    }
                }
            }
            timing_info.sType = VK_STRUCTURE_TYPE_PRESENT_TIMES_INFO_GOOGLE;
            timing_info.swapchainCount = 1;
            timing_info.pTimes = &requested;
        }
    }
    const VkPresentInfoKHR present_info{
        .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
        .pNext = timing ? &timing_info : nullptr,""")

patch(swap, """    switch (result) {
    case VK_SUCCESS:
        break;
    case VK_SUBOPTIMAL_KHR:
        LOG_DEBUG(Render_Vulkan, "Suboptimal swapchain");""", """    if (timing && (result == VK_SUCCESS || result == VK_SUBOPTIMAL_KHR)) {
        if (capture) {
            PjdvTiming::onSubmit(capture, sc_gen, requested.presentID, frame_source_id, frame_kind);
        }
        VkPastPresentationTimingGOOGLE history[32]{};
        for (int batch = 0; batch < 4; ++batch) {
            uint32_t count = 32;
            const auto status = timing(*device.GetLogical(), *swapchain, &count, history);
            if (status != VK_SUCCESS && status != VK_INCOMPLETE) {
                if (capture) PjdvTiming::append(capture, 0); // partial or invalid history
                break;
            }
            for (uint32_t i = 0; i < count; ++i) {
                if (history[i].actualPresentTime) {
                    pacer.observeActual(sc_gen, history[i].actualPresentTime);
                    if (capture) {
                        PjdvTiming::appendWithMeta(capture, sc_gen, history[i].presentID,
                                                   history[i].actualPresentTime);
                    }
                }
            }
            if (status != VK_INCOMPLETE || count == 0) break;
        }
    }
    switch (result) {
    case VK_SUCCESS:
        break;
    case VK_SUBOPTIMAL_KHR:
        LOG_DEBUG(Render_Vulkan, "Suboptimal swapchain");""")

patch(native, "JNIEXPORT void JNICALL Java_org_pjdv_android_GameDisplayBackend_refreshWindowSize(",
      """JNIEXPORT void JNICALL Java_org_pjdv_android_GameDisplayBackend_beginTiming(JNIEnv*, jclass) {
    PjdvTiming::begin();
}
JNIEXPORT jlongArray JNICALL Java_org_pjdv_android_GameDisplayBackend_endTiming(JNIEnv* env, jclass) {
    const auto data = PjdvTiming::finish();
    const auto size = static_cast<jsize>(data.size());
    jlongArray result = env->NewLongArray(size);
    if (size && result) env->SetLongArrayRegion(result, 0, size, data.data());
    return result;
}
JNIEXPORT void JNICALL Java_org_pjdv_android_GameDisplayBackend_refreshWindowSize(""")

# Lightweight runtime pipeline-compile timing log (>= 15 ms only) to attribute spikes.
pipe_cache = "video_core/renderer_vulkan/vk_pipeline_cache.cpp"
pc_target = source / "src" / pipe_cache
pc_text = pc_target.read_text()
pc_prefix = "#ifdef __ANDROID__\n#include <android/log.h>\n#endif\n#include <chrono>\n"
if "#include <android/log.h>" not in pc_text:
    pc_target.write_text(pc_text.replace("#include ", pc_prefix + "#include ", 1))

patch(pipe_cache,
      """std::unique_ptr<GraphicsPipeline> PipelineCache::CreateGraphicsPipeline() {
    GraphicsEnvironments environments;
    GetGraphicsEnvironments(environments, graphics_key.unique_hashes);

    main_pools.ReleaseContents();
    auto pipeline{
        CreateGraphicsPipeline(main_pools, graphics_key, environments.Span(), nullptr, true)};""",
      """std::unique_ptr<GraphicsPipeline> PipelineCache::CreateGraphicsPipeline() {
    const auto pjdv_t0 = std::chrono::steady_clock::now();
    GraphicsEnvironments environments;
    GetGraphicsEnvironments(environments, graphics_key.unique_hashes);

    main_pools.ReleaseContents();
    auto pipeline{
        CreateGraphicsPipeline(main_pools, graphics_key, environments.Span(), nullptr, true)};
#ifdef __ANDROID__
    {
        const double pjdv_ms = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - pjdv_t0).count();
        if (pjdv_ms >= 15.0) {
            __android_log_print(ANDROID_LOG_INFO, "PJDVPipe",
                                "compile kind=gfx ms=%.2f hash=%016llx",
                                pjdv_ms, static_cast<unsigned long long>(graphics_key.Hash()));
        }
    }
#endif""")

patch(pipe_cache,
      """std::unique_ptr<ComputePipeline> PipelineCache::CreateComputePipeline(
    const ComputePipelineCacheKey& key, const ShaderInfo* shader) {
    const GPUVAddr program_base{kepler_compute->regs.code_loc.Address()};""",
      """std::unique_ptr<ComputePipeline> PipelineCache::CreateComputePipeline(
    const ComputePipelineCacheKey& key, const ShaderInfo* shader) {
    const auto pjdv_t0 = std::chrono::steady_clock::now();
    const GPUVAddr program_base{kepler_compute->regs.code_loc.Address()};""")

patch(pipe_cache,
      """    main_pools.ReleaseContents();
    auto pipeline{CreateComputePipeline(main_pools, key, env, nullptr, true)};""",
      """    main_pools.ReleaseContents();
    auto pipeline{CreateComputePipeline(main_pools, key, env, nullptr, true)};
#ifdef __ANDROID__
    {
        const double pjdv_ms = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - pjdv_t0).count();
        if (pjdv_ms >= 15.0) {
            __android_log_print(ANDROID_LOG_INFO, "PJDVPipe",
                                "compile kind=compute ms=%.2f hash=%016llx",
                                pjdv_ms, static_cast<unsigned long long>(key.Hash()));
        }
    }
#endif""")


# --- PJDV Note 120Hz read-only snapshot & 2D draw probe ---
copy("pjdv_note_120.h", "common")
nso_cpp = "core/loader/nso.cpp"
for path in (nso_cpp, native, renderer, rasterizer_cpp):
    target = source / "src" / path
    code = target.read_text()
    include = '#include "common/pjdv_note_120.h"\n'
    if include not in code:
        target.write_text(code.replace("#include ", include + "#include ", 1))

native_target = source / "src" / native
native_code = native_target.read_text()
if '#include "core/memory.h"' not in native_code:
    native_target.write_text(native_code.replace('#include "common/pjdv_note_120.h"\n',
                                                  '#include "common/pjdv_note_120.h"\n#include "core/memory.h"\n', 1))

patch(nso_cpp,
      "    // Load codeset for current process\n"
      "    process.LoadModule(std::move(codeset), load_base);",
      """    // Load codeset for current process
#ifdef __ANDROID__
    if (name == "main" && load_into_process) {
        static constexpr std::array<u8, 16> kJp109Prefix = {
            0x17, 0x92, 0x65, 0xbd, 0x41, 0xf7, 0x78, 0x1d,
            0xac, 0x97, 0x9e, 0x77, 0x70, 0x20, 0x11, 0x24,
        };
        const bool is_jp109 =
            std::equal(kJp109Prefix.begin(), kJp109Prefix.end(), nso_header.build_id.begin()) &&
            nso_header.build_id[16] == 0x1b && nso_header.build_id[17] == 0x44 &&
            nso_header.build_id[18] == 0x2b && nso_header.build_id[19] == 0xa1;
        PjdvNotes::setMainModule(is_jp109, static_cast<std::uint64_t>(load_base + module_start));
    }
#endif
    process.LoadModule(std::move(codeset), load_base);""")

patch(native,
      "        m_next_program_index = -1;\n"
      "    }\n\n"
      "    m_is_running = false;",
      "        m_next_program_index = -1;\n"
      "    }\n\n"
      "    m_is_running = false;\n"
      "    PjdvNotes::setGuestReader(nullptr, nullptr);\n"
      "    PjdvNotes::resetSnapshot();")

patch(native,
      "JNIEXPORT void JNICALL Java_org_pjdv_android_GameDisplayBackend_armDrawProbe(",
      """static bool PjdvReadGuestMemory(void*, std::uint64_t vaddr, void* dest, std::size_t size) {
    auto& session = EmulationSession::GetInstance();
    if (!session.IsRunning()) return false;
    auto& mem = session.System().ApplicationMemory();
    const Common::ProcessAddress addr{vaddr};
    if (!mem.IsValidVirtualAddressRange(addr, size)) return false;
    return mem.ReadBlock(addr, dest, size);
}
JNIEXPORT void JNICALL Java_org_pjdv_android_GameDisplayBackend_setNote120Hz(JNIEnv*, jclass, jboolean enabled) {
    if (enabled == JNI_TRUE) {
        PjdvNotes::setGuestReader(&PjdvReadGuestMemory, nullptr);
    }
    PjdvNotes::enabled.store(enabled == JNI_TRUE, std::memory_order_relaxed);
    __android_log_print(ANDROID_LOG_INFO, "PJDVNote", "enabled=%d", enabled == JNI_TRUE ? 1 : 0);
}
JNIEXPORT void JNICALL Java_org_pjdv_android_GameDisplayBackend_armNoteProbe(JNIEnv*, jclass) {
    PjdvNotes::setGuestReader(&PjdvReadGuestMemory, nullptr);
    PjdvNotes::probeDrawCount.store(0, std::memory_order_relaxed);
    PjdvNotes::probeState.store(1, std::memory_order_release);
    __android_log_print(ANDROID_LOG_INFO, "PJDVNote", "ARMED base=%016llx build_ok=%d",
                        static_cast<unsigned long long>(PjdvNotes::mainBase.load(std::memory_order_relaxed)),
                        PjdvNotes::buildIdMatch.load(std::memory_order_relaxed) ? 1 : 0);
}
JNIEXPORT jlongArray JNICALL Java_org_pjdv_android_GameDisplayBackend_noteCounters(JNIEnv* env, jclass) {
    const jlong values[10] = {
        static_cast<jlong>(PjdvNotes::sigStatus.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvNotes::activeNoteCount.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvNotes::validSnapshots.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvNotes::lastPaused.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvNotes::lastClockSeconds() * 1000.0f),
        static_cast<jlong>(PjdvNotes::mainBase.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvNotes::extraPresented.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvNotes::extraDropped.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvNotes::matchedQuadsTotal.load(std::memory_order_relaxed)),
        static_cast<jlong>(PjdvNotes::lastReplayStatus.load(std::memory_order_relaxed)),
    };
    jlongArray result = env->NewLongArray(10);
    if (result) env->SetLongArrayRegion(result, 0, 10, values);
    return result;
}
JNIEXPORT void JNICALL Java_org_pjdv_android_GameDisplayBackend_armDrawProbe(""")

patch(renderer,
      "    Frame* frame = present_manager.GetRenderFrame();",
      """    const auto pjdv_note_frame = PjdvNotes::frameSeq.fetch_add(1, std::memory_order_relaxed) + 1;
    {
        int expected = 2;
        if (PjdvNotes::probeState.compare_exchange_strong(expected, 3, std::memory_order_relaxed)) {
            PjdvNotes::Snapshot dbg{};
            const bool ok = PjdvNotes::sampleFromGuest(pjdv_note_frame, &dbg);
            __android_log_print(
                ANDROID_LOG_INFO, "PJDVNote",
                "END draws=%u ok=%d sig=%d build=%d base=%016llx clk=%.4f c2u=%.4f,%.4f count=%u paused=%u",
                PjdvNotes::probeDrawCount.load(std::memory_order_relaxed),
                ok ? 1 : 0, PjdvNotes::sigStatus.load(std::memory_order_relaxed),
                PjdvNotes::buildIdMatch.load(std::memory_order_relaxed) ? 1 : 0,
                static_cast<unsigned long long>(PjdvNotes::mainBase.load(std::memory_order_relaxed)),
                dbg.songSeconds, dbg.chartToUI[0], dbg.chartToUI[1], dbg.count, dbg.paused);
            if (ok) {
                for (unsigned i = 0; i < dbg.count && i < 16; ++i) {
                    const auto& n = dbg.notes[i];
                    __android_log_print(
                        ANDROID_LOG_INFO, "PJDVNote",
                        "note[%u] slot=%u seq=%u kind=%u rem=%.4f dur=%.4f center=%.2f,%.2f vel=%.2f,%.2f amp=%.2f btn=%u tgt=%u",
                        i, n.slot, n.sequence, n.kind, n.remaining, n.duration,
                        n.center[0], n.center[1], n.velocity[0], n.velocity[1], n.amplitude,
                        n.buttonAET, n.targetAET);
                }
            }
        } else {
            expected = 1;
            if (PjdvNotes::probeState.compare_exchange_strong(expected, 2, std::memory_order_relaxed)) {
                PjdvNotes::probeDrawCount.store(0, std::memory_order_relaxed);
                __android_log_print(ANDROID_LOG_INFO, "PJDVNote", "BEGIN");
            }
        }
    }
    Frame* frame = present_manager.GetRenderFrame();""")

patch_if_missing('PjdvNotes::probeDrawCount.fetch_add(1, std::memory_order_relaxed)', rasterizer_cpp,
      "        scheduler.Record([draw_params](vk::CommandBuffer cmdbuf) {",
      """        if (PjdvNotes::probeState.load(std::memory_order_relaxed) == 2) {
            const auto& r = maxwell3d->regs;
            const auto& rt0 = r.rt[0];
            if (rt0.width == 1280 && rt0.height == 720 && static_cast<unsigned>(rt0.format) == 213 &&
                !r.depth_test_enable && r.blend.enable[0]) {
                const auto n = PjdvNotes::probeDrawCount.fetch_add(1, std::memory_order_relaxed);
                if (n < 48) {
                    const auto* pipe = pipeline_cache.CurrentGraphicsPipeline();
                    const auto vs_h = pipe ? pipe->PjdvKey().unique_hashes[1] : 0ULL;
                    const auto fs_h = pipe ? pipe->PjdvKey().unique_hashes[5] : 0ULL;
                    const auto& vs0 = r.vertex_streams[0];
                    const auto& a0 = r.vertex_attrib_format[0];
                    const auto& a1 = r.vertex_attrib_format[1];
                    const auto& a2 = r.vertex_attrib_format[2];
                    const auto& a3 = r.vertex_attrib_format[3];
                    const auto& cbufs = maxwell3d->state.shader_stages[0].const_buffers;
                    const auto& ib = maxwell3d->draw_manager.draw_state.index_buffer;
                    __android_log_print(
                        ANDROID_LOG_INFO, "PJDVNoteDraw",
                        "n=%u vs=%016llx fs=%016llx idx=%u ifmt=%u v=%u bv=%u fi=%u s0=%010llx st=%u "
                        "a0=%u:%u:%u:%u a1=%u:%u:%u:%u a2=%u:%u:%u:%u a3=%u:%u:%u:%u "
                        "cb=%d:%010llx:%u/%d:%010llx:%u/%d:%010llx:%u",
                        n, static_cast<unsigned long long>(vs_h), static_cast<unsigned long long>(fs_h),
                        draw_params.is_indexed ? 1U : 0U, static_cast<unsigned>(ib.format),
                        draw_params.num_vertices, static_cast<unsigned>(draw_params.base_vertex),
                        static_cast<unsigned>(draw_params.first_index),
                        static_cast<unsigned long long>(vs0.Address()), static_cast<unsigned>(vs0.stride),
                        static_cast<unsigned>(a0.buffer.Value()), static_cast<unsigned>(a0.offset.Value()),
                        static_cast<unsigned>(a0.size.Value()), static_cast<unsigned>(a0.type.Value()),
                        static_cast<unsigned>(a1.buffer.Value()), static_cast<unsigned>(a1.offset.Value()),
                        static_cast<unsigned>(a1.size.Value()), static_cast<unsigned>(a1.type.Value()),
                        static_cast<unsigned>(a2.buffer.Value()), static_cast<unsigned>(a2.offset.Value()),
                        static_cast<unsigned>(a2.size.Value()), static_cast<unsigned>(a2.type.Value()),
                        static_cast<unsigned>(a3.buffer.Value()), static_cast<unsigned>(a3.offset.Value()),
                        static_cast<unsigned>(a3.size.Value()), static_cast<unsigned>(a3.type.Value()),
                        cbufs[0].enabled ? 1 : 0, static_cast<unsigned long long>(cbufs[0].address), cbufs[0].size,
                        cbufs[1].enabled ? 1 : 0, static_cast<unsigned long long>(cbufs[1].address), cbufs[1].size,
                        cbufs[2].enabled ? 1 : 0, static_cast<unsigned long long>(cbufs[2].address), cbufs[2].size);
                    if (n < 4) {
                        for (int ci = 0; ci < 3; ++ci) {
                            const auto& cb = cbufs[ci];
                            if (cb.enabled && cb.size >= 64 && gpu_memory->GpuToCpuAddress(cb.address, 64)) {
                                float m[16]{};
                                gpu_memory->ReadBlockUnsafe(cb.address, m, sizeof(m));
                                __android_log_print(
                                    ANDROID_LOG_INFO, "PJDVNoteDraw",
                                    "n=%u cb%d=[%.4f,%.4f,%.4f,%.4f | %.4f,%.4f,%.4f,%.4f | %.4f,%.4f,%.4f,%.4f | %.4f,%.4f,%.4f,%.4f]",
                                    n, ci, m[0], m[1], m[2], m[3], m[4], m[5], m[6], m[7],
                                    m[8], m[9], m[10], m[11], m[12], m[13], m[14], m[15]);
                            }
                        }
                    }
                    const u32 stride = static_cast<u32>(vs0.stride);
                    if (n < 24 && vs0.IsEnabled() && stride >= 16 && stride <= 128 && draw_params.num_vertices > 0) {
                        const u32 count = (std::min)(draw_params.num_vertices, 4U);
                        for (u32 vi = 0; vi < count; ++vi) {
                            u32 vidx = static_cast<u32>(draw_params.base_vertex) + vi;
                            if (draw_params.is_indexed) {
                                const size_t esz = ib.FormatSizeInBytes();
                                const GPUVAddr iaddr = ib.StartAddress() + (static_cast<GPUVAddr>(draw_params.first_index) + vi) * esz;
                                if (!gpu_memory->GpuToCpuAddress(iaddr, esz)) break;
                                u32 raw_idx = 0;
                                gpu_memory->ReadBlockUnsafe(iaddr, &raw_idx, esz);
                                vidx = static_cast<u32>(draw_params.base_vertex) + raw_idx;
                            }
                            const GPUVAddr vaddr = vs0.Address() + static_cast<GPUVAddr>(vidx) * stride;
                            if (!gpu_memory->GpuToCpuAddress(vaddr, stride)) break;
                            u8 raw[128]{};
                            gpu_memory->ReadBlockUnsafe(vaddr, raw, stride);
                            const u32 nf = (std::min)(stride / 4U, 8U);
                            float f[8]{};
                            std::memcpy(f, raw, nf * 4);
                            __android_log_print(
                                ANDROID_LOG_INFO, "PJDVNoteDraw",
                                "n=%u v%u(i=%u)=[%.3f,%.3f,%.3f,%.3f | %.4f,%.4f,%.4f,%.4f]",
                                n, vi, vidx, f[0], f[1], f[2], f[3], f[4], f[5], f[6], f[7]);
                        }
                    }
                }
            }
        }
        scheduler.Record([draw_params](vk::CommandBuffer cmdbuf) {""")


# --- PJDV Note 120Hz secondary Vulkan UI replay ---
copy("pjdv_ui_replay.h", "video_core/renderer_vulkan")
copy("pjdv_present.inc", "video_core/renderer_vulkan")
copy("pjdv_drop.inc", "video_core/renderer_vulkan")
for name in ("pjdv_sample.inc", "pjdv_check.inc", "pjdv_hud_guard.h"):
    copy(name, "video_core/renderer_vulkan")
gfx_pipe_cpp = "video_core/renderer_vulkan/vk_graphics_pipeline.cpp"
buf_cache_cpp = "video_core/renderer_vulkan/vk_buffer_cache.cpp"
tex_cache_h = "video_core/renderer_vulkan/vk_texture_cache.h"
tex_cache_cpp = "video_core/renderer_vulkan/vk_texture_cache.cpp"

for path in (gfx_pipe_cpp, buf_cache_cpp, rasterizer_cpp, renderer, present_mgr_cpp):
    target = source / "src" / path
    code = target.read_text()
    inc = '#include "video_core/renderer_vulkan/pjdv_ui_replay.h"\n'
    if path == present_mgr_cpp and "#include <ctime>" not in code:
        code = code.replace("#include ", "#include <ctime>\n#include ", 1)
    if inc not in code:
        target.write_text(code.replace("#include ", inc + "#include ", 1))

# Expose ColorFormat0 on Framebuffer so half_ui & half_rp match the exact Vulkan format.
patch(tex_cache_h,
      "    [[nodiscard]] VkExtent2D RenderArea() const noexcept {",
      "    [[nodiscard]] VkFormat ColorFormat0() const noexcept { return color_format0; }\n"
      "    [[nodiscard]] VkExtent2D RenderArea() const noexcept {")
patch(tex_cache_h,
      "    VkExtent2D render_area{};",
      "    VkFormat color_format0{VK_FORMAT_UNDEFINED};\n"
      "    VkExtent2D render_area{};")
patch(tex_cache_cpp,
      "        renderpass_key.color_formats[index] = color_buffer->format;",
      "        renderpass_key.color_formats[index] = color_buffer->format;\n"
      "        if (index == 0) {\n"
      "            color_format0 = MaxwellToVK::SurfaceFormat(runtime.device, FormatType::Optimal, true, color_buffer->format).format;\n"
      "        }")

# Capture pipeline bindings, push constants, and descriptor sets during UI replay window.
patch("video_core/renderer_vulkan/vk_update_descriptor.h",
      "    const DescriptorUpdateEntry* UpdateData() const noexcept {\n        return upload_start;\n    }",
      "    const DescriptorUpdateEntry* UpdateData() const noexcept {\n        return upload_start;\n    }\n"
      "    size_t PayloadCount() const noexcept {\n"
      "        return (payload_cursor && upload_start && payload_cursor >= upload_start)\n"
      "            ? static_cast<size_t>(payload_cursor - upload_start) : 0;\n"
      "    }")
patch(gfx_pipe_cpp,
      "    const void* const descriptor_data{guest_descriptor_queue.UpdateData()};\n"
      "    scheduler.Record([this, descriptor_data, bind_pipeline, rescaling_data = rescaling.Data(),",
      "    const void* const descriptor_data{guest_descriptor_queue.UpdateData()};\n"
      "    const size_t pjdv_desc_bytes{guest_descriptor_queue.PayloadCount() * sizeof(DescriptorUpdateEntry)};\n"
      "    scheduler.Record([this, descriptor_data, pjdv_desc_bytes, bind_pipeline, rescaling_data = rescaling.Data(),")
patch(gfx_pipe_cpp,
      """        if (uses_push_descriptor) {
            cmdbuf.PushDescriptorSetWithTemplateKHR(*descriptor_update_template, *pipeline_layout,
                                                    0, descriptor_data);
        } else {
            const VkDescriptorSet descriptor_set{descriptor_allocator.Commit()};
            const vk::Device& dev{device.GetLogical()};
            dev.UpdateDescriptorSet(descriptor_set, *descriptor_update_template, descriptor_data);
            cmdbuf.BindDescriptorSets(VK_PIPELINE_BIND_POINT_GRAPHICS, *pipeline_layout, 0,
                                      descriptor_set, nullptr);
        }""",
      """        VkDescriptorSet pjdv_dset{VK_NULL_HANDLE};
        if (uses_push_descriptor) {
            cmdbuf.PushDescriptorSetWithTemplateKHR(*descriptor_update_template, *pipeline_layout,
                                                    0, descriptor_data);
        } else {
            const VkDescriptorSet descriptor_set{descriptor_allocator.Commit()};
            pjdv_dset = descriptor_set;
            const vk::Device& dev{device.GetLogical()};
            dev.UpdateDescriptorSet(descriptor_set, *descriptor_update_template, descriptor_data);
            cmdbuf.BindDescriptorSets(VK_PIPELINE_BIND_POINT_GRAPHICS, *pipeline_layout, 0,
                                      descriptor_set, nullptr);
        }
        const f32 pjdv_down = is_rescaling ? Settings::values.resolution_info.down_factor : 1.0f;
        PjdvUiReplay::Get().OnPipeline(*pipeline, *pipeline_layout, pjdv_dset,
                                       *descriptor_update_template, descriptor_data, pjdv_desc_bytes,
                                       uses_push_descriptor,
                                       rescaling_data.data(), static_cast<std::uint32_t>(sizeof(rescaling_data)),
                                       RESCALING_LAYOUT_WORDS_OFFSET, update_rescaling,
                                       RESCALING_LAYOUT_DOWN_FACTOR_OFFSET, pjdv_down,
                                       uses_render_area, RENDERAREA_LAYOUT_OFFSET, render_area_data);""")

# Capture index and vertex buffers during UI replay window.
patch(buf_cache_cpp,
      "        cmdbuf.BindIndexBuffer(vk_buffer, vk_offset, vk_index_type);",
      "        cmdbuf.BindIndexBuffer(vk_buffer, vk_offset, vk_index_type);\n"
      "        PjdvUiReplay::Get().OnIndexBuffer(vk_buffer, vk_offset, vk_index_type);")
patch(buf_cache_cpp,
      "            cmdbuf.BindVertexBuffers2EXT(index, 1, &buffer, &vk_offset, &vk_size, &vk_stride);",
      "            cmdbuf.BindVertexBuffers2EXT(index, 1, &buffer, &vk_offset, &vk_size, &vk_stride);\n"
      "            PjdvUiReplay::Get().OnVertexBuffer(index, buffer, vk_offset, vk_size, vk_stride, true);")
patch(buf_cache_cpp,
      "            cmdbuf.BindVertexBuffer(index, buffer, offset);",
      "            cmdbuf.BindVertexBuffer(index, buffer, offset);\n"
      "            PjdvUiReplay::Get().OnVertexBuffer(index, buffer, offset, VK_WHOLE_SIZE, 0, false);")
patch(buf_cache_cpp,
      "            cmdbuf.BindVertexBuffers2EXT(bindings_.min_index, binding_count, buffer_handles_.data(), bindings_.offsets.data(), bindings_.sizes.data(), bindings_.strides.data());",
      "            cmdbuf.BindVertexBuffers2EXT(bindings_.min_index, binding_count, buffer_handles_.data(), bindings_.offsets.data(), bindings_.sizes.data(), bindings_.strides.data());\n"
      "            for (u32 bi = 0; bi < binding_count; ++bi) {\n"
      "                PjdvUiReplay::Get().OnVertexBuffer(bindings_.min_index + bi, buffer_handles_[bi], bindings_.offsets[bi], bindings_.sizes[bi], bindings_.strides[bi], true);\n"
      "            }")
patch(buf_cache_cpp,
      "            cmdbuf.BindVertexBuffers(bindings_.min_index, binding_count, buffer_handles_.data(), bindings_.offsets.data());",
      "            cmdbuf.BindVertexBuffers(bindings_.min_index, binding_count, buffer_handles_.data(), bindings_.offsets.data());\n"
      "            for (u32 bi = 0; bi < binding_count; ++bi) {\n"
      "                PjdvUiReplay::Get().OnVertexBuffer(bindings_.min_index + bi, buffer_handles_[bi], bindings_.offsets[bi], VK_WHOLE_SIZE, 0, false);\n"
      "            }")

# Capture viewport, scissor, blend constants during UI replay window.
patch(rasterizer_cpp,
      "            cmdbuf.SetViewport(0, viewports);",
      "            cmdbuf.SetViewport(0, viewports);\n"
      "            PjdvUiReplay::Get().OnViewport(viewport_list[0]);")
patch(rasterizer_cpp,
      "        const vk::Span<VkViewport> viewports(viewport_list.data(), num_viewports);\n"
      "        cmdbuf.SetViewport(0, viewports);",
      "        const vk::Span<VkViewport> viewports(viewport_list.data(), num_viewports);\n"
      "        cmdbuf.SetViewport(0, viewports);\n"
      "        PjdvUiReplay::Get().OnViewport(viewport_list[0]);")
patch(rasterizer_cpp,
      "            cmdbuf.SetScissor(0, scissors);",
      "            cmdbuf.SetScissor(0, scissors);\n"
      "            PjdvUiReplay::Get().OnScissor(scissor_list[0]);")
patch(rasterizer_cpp,
      "        const vk::Span<VkRect2D> scissors(scissor_list.data(), num_scissors);\n"
      "        cmdbuf.SetScissor(0, scissors);",
      "        const vk::Span<VkRect2D> scissors(scissor_list.data(), num_scissors);\n"
      "        cmdbuf.SetScissor(0, scissors);\n"
      "        PjdvUiReplay::Get().OnScissor(scissor_list[0]);")
patch(rasterizer_cpp,
      "cmdbuf.SetBlendConstants(blend_color.data());",
      "cmdbuf.SetBlendConstants(blend_color.data()); PjdvUiReplay::Get().OnBlendConstants(blend_color);")

# Hook clean background split (Draw [50]) and moving-note vertex rewrite ([51..93]) in Draw().
patch_if_missing('const bool pjdv_note_on = PjdvNotes::enabled.load(std::memory_order_relaxed);', rasterizer_cpp,
      """        scheduler.Record([draw_params](vk::CommandBuffer cmdbuf) {
            if (draw_params.is_indexed) {
                cmdbuf.DrawIndexed(draw_params.num_vertices, draw_params.num_instances,
                                   draw_params.first_index, draw_params.base_vertex,
                                   draw_params.base_instance);
            } else {
                cmdbuf.Draw(draw_params.num_vertices, draw_params.num_instances,
                            draw_params.base_vertex, draw_params.base_instance);
            }
        });""",
      """        auto& pjdv_rep = PjdvUiReplay::Get();
        const bool pjdv_note_on = PjdvNotes::enabled.load(std::memory_order_relaxed);
        bool pjdv_is_bg_split = false;
        bool pjdv_has_ovr = false;
        VkBuffer pjdv_ovr_vb{VK_NULL_HANDLE};
        VkDeviceSize pjdv_ovr_vb_off{0};
        VkBuffer pjdv_ovr_ib{VK_NULL_HANDLE};
        VkDeviceSize pjdv_ovr_ib_off{0};
        std::uint32_t pjdv_ovr_count{0};
        std::uint32_t pjdv_matched_q{0};
        const auto& pjdv_r = maxwell3d->regs;
        const auto& pjdv_rt0 = pjdv_r.rt[0];
        if (pjdv_note_on && pjdv_rep.device && pjdv_rt0.width == 1280 && pjdv_rt0.height == 720 &&
            static_cast<unsigned>(pjdv_rt0.format) == 213) {
            const auto* pjdv_pipe = pipeline_cache.CurrentGraphicsPipeline();
            const auto pjdv_vs = pjdv_pipe ? pjdv_pipe->PjdvKey().unique_hashes[1] : 0ULL;
            const auto pjdv_fs = pjdv_pipe ? pjdv_pipe->PjdvKey().unique_hashes[5] : 0ULL;
            if (pjdv_vs == PjdvUiReplay::kBgSplitVs &&
                (pjdv_fs == PjdvUiReplay::kBgSplitFs || pjdv_fs == PjdvUiReplay::kBgSplitFs2) &&
                !pjdv_r.depth_test_enable && !pjdv_r.blend.enable[0] && draw_params.num_vertices == 4) {
                const auto fseq = PjdvNotes::frameSeq.load(std::memory_order_relaxed);
                pjdv_rep.gpu_has_snapshot = PjdvNotes::sampleFromGuest(fseq, &pjdv_rep.gpu_snapshot);
                if (pjdv_rep.gpu_has_snapshot && pjdv_rep.gpu_snapshot.count > 0) {
                    pjdv_is_bg_split = true;
                    pjdv_rep.gpu_capturing = true;
                    pjdv_rep.gpu_target_rt = static_cast<std::uint64_t>(pjdv_rt0.Address());
                }
            } else if (pjdv_rep.gpu_capturing &&
                       static_cast<std::uint64_t>(pjdv_rt0.Address()) == pjdv_rep.gpu_target_rt &&
                       !pjdv_r.depth_test_enable && pjdv_r.blend.enable[0] &&
                       pjdv_rep.gpu_has_snapshot &&
                       pjdv_vs == PjdvUiReplay::kNoteVs &&
                       (pjdv_fs == PjdvUiReplay::kNoteFaceFs || pjdv_fs == PjdvUiReplay::kNoteShadowFs) &&
                       draw_params.is_indexed &&
                       maxwell3d->draw_manager.draw_state.index_buffer.format == Tegra::Engines::Maxwell3D::Regs::IndexFormat::UnsignedShort &&
                       pjdv_r.vertex_streams[0].IsEnabled() && pjdv_r.vertex_streams[0].stride == 24 &&
                       draw_params.num_vertices >= 6 && (draw_params.num_vertices % 6) == 0 &&
                       draw_params.num_vertices <= 252) {
                const auto& ib = maxwell3d->draw_manager.draw_state.index_buffer;
                const auto& vs0 = pjdv_r.vertex_streams[0];
                const u32 nq = draw_params.num_vertices / 6;
                const std::size_t slot = pjdv_rep.gpu_ring_idx;
                const VkDeviceSize need_vb = static_cast<VkDeviceSize>(nq) * 4 * 24;
                const VkDeviceSize need_ib = static_cast<VkDeviceSize>(draw_params.num_vertices) * 2;
                if (pjdv_rep.buffers_ready.load(std::memory_order_acquire) &&
                    (!pjdv_rep.slot_ticks[slot] || scheduler.IsFree(pjdv_rep.slot_ticks[slot])) &&
                    pjdv_rep.half_vb_map[slot] && pjdv_rep.half_ib_map[slot] &&
                    pjdv_rep.gpu_vb_cursor + need_vb <= PjdvUiReplay::kSlotVbBytes &&
                    pjdv_rep.gpu_ib_cursor + need_ib <= PjdvUiReplay::kSlotIbBytes) {
                    const GPUVAddr iaddr = ib.StartAddress() + static_cast<GPUVAddr>(draw_params.first_index) * 2;
                    if (gpu_memory->GpuToCpuAddress(iaddr, need_ib)) {
                        std::array<u16, 252> idxs{};
                        gpu_memory->ReadBlockUnsafe(iaddr, idxs.data(), need_ib);
                        std::uint8_t* vb_dst = pjdv_rep.half_vb_map[slot] + pjdv_rep.gpu_vb_cursor;
                        u16* ib_dst = reinterpret_cast<u16*>(pjdv_rep.half_ib_map[slot] + pjdv_rep.gpu_ib_cursor);
                        bool ok_all = true;
                        std::uint32_t matched_here = 0;
                        // Compute nominal half-step dt from physical panel Hz (fallback 120 Hz).
                        const std::uint64_t phys_ns = PjdvTiming::physicalRefreshNs.load(std::memory_order_relaxed);
                        const double half_dt = (phys_ns >= 7000000ULL && phys_ns <= 11500000ULL)
                            ? (static_cast<double>(phys_ns) * 1e-9) : (1.0 / 120.0);
                        for (u32 q = 0; q < nq; ++q) {
                            u16 unique_i[4]{};
                            int nu = 0;
                            u16 local_map[6]{};
                            for (int k = 0; k < 6; ++k) {
                                const u16 ri = idxs[q * 6 + k];
                                int found = -1;
                                for (int m = 0; m < nu; ++m) {
                                    if (unique_i[m] == ri) { found = m; break; }
                                }
                                if (found < 0) {
                                    if (nu >= 4) { ok_all = false; break; }
                                    found = nu;
                                    unique_i[nu++] = ri;
                                }
                                local_map[k] = static_cast<u16>(q * 4 + found);
                            }
                            if (!ok_all || nu != 4) { ok_all = false; break; }
                            float xs[4]{}, ys[4]{}, us[4]{}, vs[4]{};
                            std::uint8_t verts[4 * 24]{};
                            for (int m = 0; m < 4; ++m) {
                                const u32 vidx = static_cast<u32>(draw_params.base_vertex) + unique_i[m];
                                const GPUVAddr vaddr = vs0.Address() + static_cast<GPUVAddr>(vidx) * 24;
                                if (!gpu_memory->GpuToCpuAddress(vaddr, 24)) { ok_all = false; break; }
                                gpu_memory->ReadBlockUnsafe(vaddr, verts + m * 24, 24);
                                std::memcpy(&xs[m], verts + m * 24 + 0, 4);
                                std::memcpy(&ys[m], verts + m * 24 + 4, 4);
                                std::memcpy(&us[m], verts + m * 24 + 16, 4);
                                std::memcpy(&vs[m], verts + m * 24 + 20, 4);
                            }
                            if (!ok_all) break;
                            float delta[2]{};
                            if (PjdvNotes::resolveQuad(pjdv_rep.gpu_snapshot, xs, ys, us, vs, half_dt, delta)) {
                                for (int m = 0; m < 4; ++m) {
                                    float nx = xs[m] + delta[0];
                                    float ny = ys[m] + delta[1];
                                    std::memcpy(verts + m * 24 + 0, &nx, 4);
                                    std::memcpy(verts + m * 24 + 4, &ny, 4);
                                }
                                ++matched_here;
                            }
                            std::memcpy(vb_dst + q * 4 * 24, verts, 4 * 24);
                            for (int k = 0; k < 6; ++k) ib_dst[q * 6 + k] = local_map[k];
                        }
                        if (ok_all && matched_here > 0) {
                            pjdv_has_ovr = true;
                            pjdv_ovr_vb = *pjdv_rep.half_vb[slot];
                            pjdv_ovr_vb_off = pjdv_rep.gpu_vb_cursor;
                            pjdv_ovr_ib = *pjdv_rep.half_ib[slot];
                            pjdv_ovr_ib_off = pjdv_rep.gpu_ib_cursor;
                            pjdv_ovr_count = draw_params.num_vertices;
                            pjdv_matched_q = matched_here;
                            pjdv_rep.gpu_vb_cursor += need_vb;
                            pjdv_rep.gpu_ib_cursor += need_ib;
                            pjdv_rep.gpu_shifted_quads += matched_here;
                        }
                    }
                }
            }
        }
        const bool pjdv_record_draw = pjdv_note_on && pjdv_rep.gpu_capturing && !pjdv_is_bg_split &&
                                      static_cast<std::uint64_t>(pjdv_rt0.Address()) == pjdv_rep.gpu_target_rt &&
                                      !pjdv_r.depth_test_enable;
        const PjdvUiReplay::DrawArgs pjdv_args{
            draw_params.is_indexed, draw_params.num_vertices, draw_params.num_instances,
            draw_params.first_index, static_cast<std::int32_t>(draw_params.base_vertex), draw_params.base_instance};
        scheduler.Record([draw_params, pjdv_record_draw, pjdv_args, pjdv_has_ovr,
                          pjdv_ovr_vb, pjdv_ovr_vb_off, pjdv_ovr_ib, pjdv_ovr_ib_off,
                          pjdv_ovr_count, pjdv_matched_q](vk::CommandBuffer cmdbuf) {
            if (draw_params.is_indexed) {
                cmdbuf.DrawIndexed(draw_params.num_vertices, draw_params.num_instances,
                                   draw_params.first_index, draw_params.base_vertex,
                                   draw_params.base_instance);
            } else {
                cmdbuf.Draw(draw_params.num_vertices, draw_params.num_instances,
                            draw_params.base_vertex, draw_params.base_instance);
            }
            if (pjdv_record_draw) {
                PjdvUiReplay::Get().OnDraw(pjdv_args, pjdv_has_ovr, pjdv_ovr_vb, pjdv_ovr_vb_off,
                                           pjdv_ovr_ib, pjdv_ovr_ib_off, pjdv_ovr_count, pjdv_matched_q);
            }
        });
        if (pjdv_is_bg_split) {
            if (const auto* pjdv_fb = texture_cache.GetFramebuffer();
                pjdv_fb && pjdv_fb->NumColorBuffers() > 0 && pjdv_fb->ColorFormat0() != VK_FORMAT_UNDEFINED) {
                const VkImage pjdv_bg_img = pjdv_fb->Images()[0];
                const VkFormat pjdv_fmt = pjdv_fb->ColorFormat0();
                const VkExtent2D pjdv_ext = pjdv_fb->RenderArea();
                scheduler.RequestOutsideRenderPassOperationContext();
                scheduler.Record([pjdv_bg_img, pjdv_fmt, pjdv_ext](vk::CommandBuffer cmdbuf) {
                    PjdvUiReplay::Get().CopyBackground(cmdbuf, pjdv_bg_img, pjdv_fmt, pjdv_ext);
                });
            }
        }""")

# PresentManager: non-blocking TryGetRenderFrame(), TRANSFER_DST on Frame::image, late ExtraNote drop, lazy fence reset.
patch(present_mgr_h,
      "    /// Returns the last used presentation frame\n    Frame* GetRenderFrame();",
      "    /// Returns the last used presentation frame\n    Frame* GetRenderFrame();\n\n"
      "    /// Non-blocking frame acquisition for optional ExtraNote frames (returns nullptr if busy).\n"
      "    Frame* TryGetRenderFrame(u32 width, u32 height);")
patch(present_mgr_cpp,
      "    // Wait for the presentation to be finished so all frame resources are free\n"
      "    frame->present_done.Wait();\n"
      "    frame->present_done.Reset();\n\n"
      "    return frame;\n}",
      "    // Wait for the presentation to be finished so all frame resources are free\n"
      "    frame->present_done.Wait();\n\n"
      "    return frame;\n}\n\n"
      "Frame* PresentManager::TryGetRenderFrame(u32 width, u32 height) {\n"
      "    std::scoped_lock lock{free_mutex};\n"
      "    if (free_queue.empty()) return nullptr;\n"
      "    Frame* frame = free_queue.front();\n"
      "    if (frame->present_done.GetStatus() != VK_SUCCESS || !frame->image ||\n"
      "        !frame->image_view || !frame->framebuffer || frame->width != width || frame->height != height) return nullptr;\n"
      "    free_queue.pop_front();\n"
      "    return frame;\n}")
patch(present_mgr_cpp,
      "        .usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,",
      "        .usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,")
patch(present_mgr_cpp,
      "    // If the size of the incoming frames has changed, recreate the swapchain",
      """    if (frame->pjdv_frame_kind == static_cast<std::uint8_t>(PjdvTiming::FrameKind::ExtraNote)) {
        const std::uint64_t phys_ns = PjdvTiming::physicalRefreshNs.load(std::memory_order_relaxed);
        const std::uint64_t main_vsync = PjdvTiming::lastMainTargetVsyncNs.load(std::memory_order_relaxed);
        struct timespec pjdv_ts{};
        clock_gettime(CLOCK_MONOTONIC, &pjdv_ts);
        const std::uint64_t now_ns =
            static_cast<std::uint64_t>(pjdv_ts.tv_sec) * 1000000000ULL +
            static_cast<std::uint64_t>(pjdv_ts.tv_nsec);
        std::size_t qsize = 0;
        {
            std::scoped_lock ql{queue_mutex};
            qsize = present_queue.size();
        }
        #include "video_core/renderer_vulkan/pjdv_check.inc"
        // Drop late ExtraNote frames cleanly before touching the swapchain so Main always wins.
        if (!frame->pjdv_complete || phys_ns == 0 || main_vsync == 0 || now_ns + (phys_ns * 3 / 4) > main_vsync + phys_ns ||
            qsize >= 2) {
            #include "video_core/renderer_vulkan/pjdv_drop.inc"
        }
    }
    // If the size of the incoming frames has changed, recreate the swapchain""")
patch(present_mgr_cpp,
      "        switch (const VkResult result =\n                    device.GetGraphicsQueue().Submit(submit_info, *frame->present_done)) {",
      "        frame->present_done.Reset();\n"
      "        switch (const VkResult result =\n                    device.GetGraphicsQueue().Submit(submit_info, *frame->present_done)) {")

# RendererVulkan: initialize replay engine, emit optional ExtraNote half-frame right after Main.
patch(renderer,
      "    Report();",
      "    PjdvUiReplay::Get().device = &device;\n"
      "    PjdvUiReplay::Get().allocator = &memory_allocator;\n"
      "    Report();")
patch(renderer,
      "        void(device.GetLogical().WaitIdle());\n    }",
      "        void(device.GetLogical().WaitIdle());\n    }\n    PjdvUiReplay::Get().Shutdown();")
patch(renderer,
      """    scheduler.Flush(*frame->render_ready);

    present_manager.Present(frame);

    gpu.RendererFrameEndNotify();""",
      """    #include "video_core/renderer_vulkan/pjdv_present.inc"

    gpu.RendererFrameEndNotify();""")
patch(present_mgr_cpp,
      "    swapchain.Present(render_semaphore);\n}",
      """    swapchain.Present(render_semaphore);
    if (frame->pjdv_frame_kind == static_cast<std::uint8_t>(PjdvTiming::FrameKind::ExtraNote)) {
        PjdvNotes::extraPresented.fetch_add(1, std::memory_order_relaxed);
    }
}""")


# --- PJDV Track C (flying ribbon 120 Hz taper) + Track B (PJDVSpike logs >= 15 ms) ---
patch(rasterizer_cpp,
      """                        if (ok_all && matched_here > 0) {
                            pjdv_has_ovr = true;
                            pjdv_ovr_vb = *pjdv_rep.half_vb[slot];
                            pjdv_ovr_vb_off = pjdv_rep.gpu_vb_cursor;
                            pjdv_ovr_ib = *pjdv_rep.half_ib[slot];
                            pjdv_ovr_ib_off = pjdv_rep.gpu_ib_cursor;
                            pjdv_ovr_count = draw_params.num_vertices;
                            pjdv_matched_q = matched_here;
                            pjdv_rep.gpu_vb_cursor += need_vb;
                            pjdv_rep.gpu_ib_cursor += need_ib;
                            pjdv_rep.gpu_shifted_quads += matched_here;
                        }
                    }
                }
            }
        }""",
      """                        if (ok_all && matched_here > 0) {
                            pjdv_has_ovr = true;
                            pjdv_ovr_vb = *pjdv_rep.half_vb[slot];
                            pjdv_ovr_vb_off = pjdv_rep.gpu_vb_cursor;
                            pjdv_ovr_ib = *pjdv_rep.half_ib[slot];
                            pjdv_ovr_ib_off = pjdv_rep.gpu_ib_cursor;
                            pjdv_ovr_count = draw_params.num_vertices;
                            pjdv_matched_q = matched_here;
                            pjdv_rep.gpu_vb_cursor += need_vb;
                            pjdv_rep.gpu_ib_cursor += need_ib;
                            pjdv_rep.gpu_shifted_quads += matched_here;
                        }
                    }
                }
            } else if (pjdv_rep.gpu_capturing &&
                       static_cast<std::uint64_t>(pjdv_rt0.Address()) == pjdv_rep.gpu_target_rt &&
                       !pjdv_r.depth_test_enable && pjdv_r.blend.enable[0] &&
                       pjdv_rep.gpu_has_snapshot &&
                       pjdv_vs == PjdvUiReplay::kNoteVs &&
                       pjdv_fs == PjdvUiReplay::kNoteShadowFs &&
                       draw_params.is_indexed &&
                       maxwell3d->draw_manager.draw_state.index_buffer.format == Tegra::Engines::Maxwell3D::Regs::IndexFormat::UnsignedShort &&
                       pjdv_r.vertex_streams[0].IsEnabled() && pjdv_r.vertex_streams[0].stride == 24 &&
                       draw_params.num_vertices == 40) {
                const auto& ib = maxwell3d->draw_manager.draw_state.index_buffer;
                const auto& vs0 = pjdv_r.vertex_streams[0];
                const std::size_t slot = pjdv_rep.gpu_ring_idx;
                const VkDeviceSize need_vb = 40 * 24;
                const VkDeviceSize need_ib = 40 * 2;
                if (pjdv_rep.buffers_ready.load(std::memory_order_acquire) &&
                    (!pjdv_rep.slot_ticks[slot] || scheduler.IsFree(pjdv_rep.slot_ticks[slot])) &&
                    pjdv_rep.half_vb_map[slot] && pjdv_rep.half_ib_map[slot] &&
                    pjdv_rep.gpu_vb_cursor + need_vb <= PjdvUiReplay::kSlotVbBytes &&
                    pjdv_rep.gpu_ib_cursor + need_ib <= PjdvUiReplay::kSlotIbBytes) {
                    const GPUVAddr iaddr = ib.StartAddress() + static_cast<GPUVAddr>(draw_params.first_index) * 2;
                    if (gpu_memory->GpuToCpuAddress(iaddr, need_ib)) {
                        std::array<u16, 40> idxs{};
                        gpu_memory->ReadBlockUnsafe(iaddr, idxs.data(), need_ib);
                        u16 max_ri = 0;
                        for (u16 ri : idxs) if (ri > max_ri) max_ri = ri;
                        const u32 nverts = static_cast<u32>(max_ri) + 1;
                        if (nverts >= 4 && nverts <= 40) {
                            const GPUVAddr vbase = vs0.Address() + static_cast<GPUVAddr>(draw_params.base_vertex) * 24;
                            const std::size_t vbytes = nverts * 24;
                            if (gpu_memory->GpuToCpuAddress(vbase, vbytes)) {
                                std::array<std::uint8_t, 40 * 24> vbuf{};
                                gpu_memory->ReadBlockUnsafe(vbase, vbuf.data(), vbytes);
                                float x0{}, y0{}, x1{}, y1{}, delta[2]{};
                                std::memcpy(&x0, vbuf.data() + 0, 4);
                                std::memcpy(&y0, vbuf.data() + 4, 4);
                                std::memcpy(&x1, vbuf.data() + 24 + 0, 4);
                                std::memcpy(&y1, vbuf.data() + 24 + 4, 4);
                                const std::uint64_t phys_ns = PjdvTiming::physicalRefreshNs.load(std::memory_order_relaxed);
                                const double half_dt = (phys_ns >= 7000000ULL && phys_ns <= 11500000ULL)
                                    ? (static_cast<double>(phys_ns) * 1e-9) : (1.0 / 120.0);
                                if (PjdvNotes::resolveRibbonHead(pjdv_rep.gpu_snapshot, x0, y0, x1, y1, half_dt, delta)) {
                                    const u32 npairs = (std::max)(nverts / 2, 1U);
                                    for (u32 vi = 0; vi < nverts; ++vi) {
                                        const u32 pair = vi / 2;
                                        const float w = (npairs > 1)
                                            ? (1.0f - static_cast<float>(pair) / static_cast<float>(npairs - 1))
                                            : 1.0f;
                                        float vx{}, vy{};
                                        std::memcpy(&vx, vbuf.data() + vi * 24 + 0, 4);
                                        std::memcpy(&vy, vbuf.data() + vi * 24 + 4, 4);
                                        vx += delta[0] * w;
                                        vy += delta[1] * w;
                                        std::memcpy(vbuf.data() + vi * 24 + 0, &vx, 4);
                                        std::memcpy(vbuf.data() + vi * 24 + 4, &vy, 4);
                                    }
                                    std::memcpy(pjdv_rep.half_vb_map[slot] + pjdv_rep.gpu_vb_cursor, vbuf.data(), vbytes);
                                    std::memcpy(pjdv_rep.half_ib_map[slot] + pjdv_rep.gpu_ib_cursor, idxs.data(), need_ib);
                                    pjdv_has_ovr = true;
                                    pjdv_ovr_vb = *pjdv_rep.half_vb[slot];
                                    pjdv_ovr_vb_off = pjdv_rep.gpu_vb_cursor;
                                    pjdv_ovr_ib = *pjdv_rep.half_ib[slot];
                                    pjdv_ovr_ib_off = pjdv_rep.gpu_ib_cursor;
                                    pjdv_ovr_count = 40;
                                    pjdv_matched_q = 1;
                                    pjdv_rep.gpu_vb_cursor += need_vb;
                                    pjdv_rep.gpu_ib_cursor += need_ib;
                                    pjdv_rep.gpu_shifted_quads += 1;
                                    PjdvNotes::matchedRibbonsTotal.fetch_add(1, std::memory_order_relaxed);
                                }
                            }
                        }
                    }
                }
            }
        }""")

# Track B: lightweight >= 15 ms spike attribution logs (PJDVSpike).
sched_cpp = "video_core/renderer_vulkan/vk_scheduler.cpp"
sc_target = source / "src" / sched_cpp
sc_text = sc_target.read_text()
sc_prefix = "#ifdef __ANDROID__\n#include <android/log.h>\n#endif\n#include <chrono>\n"
if "#include <android/log.h>" not in sc_text:
    sc_target.write_text(sc_text.replace("#include ", sc_prefix + "#include ", 1))

patch(sched_cpp,
      "void Scheduler::Finish(VkSemaphore signal_semaphore, VkSemaphore wait_semaphore) {\n"
      "    // When finishing, we need to wait for the submission to have executed on the device.\n"
      "    const u64 presubmit_tick = CurrentTick();\n"
      "    SubmitExecution(signal_semaphore, wait_semaphore);\n"
      "    Wait(presubmit_tick);\n"
      "    AllocateNewContext();\n"
      "}",
      "void Scheduler::Finish(VkSemaphore signal_semaphore, VkSemaphore wait_semaphore) {\n"
      "    // When finishing, we need to wait for the submission to have executed on the device.\n"
      "    const auto pjdv_t0 = std::chrono::steady_clock::now();\n"
      "    const u64 presubmit_tick = CurrentTick();\n"
      "    SubmitExecution(signal_semaphore, wait_semaphore);\n"
      "    Wait(presubmit_tick);\n"
      "    AllocateNewContext();\n"
      "#ifdef __ANDROID__\n"
      "    const double pjdv_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - pjdv_t0).count();\n"
      "    if (pjdv_ms >= 15.0) {\n"
      "        __android_log_print(ANDROID_LOG_INFO, \"PJDVSpike\", \"kind=sched_finish ms=%.2f\", pjdv_ms);\n"
      "    }\n"
      "#endif\n"
      "}")

patch(sched_cpp,
      "void Scheduler::WaitWorker() {\n"
      "    DispatchWork();",
      "void Scheduler::WaitWorker() {\n"
      "    const auto pjdv_t0 = std::chrono::steady_clock::now();\n"
      "    DispatchWork();")
patch(sched_cpp,
      "    // Now wait for execution to finish.\n"
      "    std::scoped_lock el{execution_mutex};\n"
      "}",
      "    // Now wait for execution to finish.\n"
      "    std::scoped_lock el{execution_mutex};\n"
      "#ifdef __ANDROID__\n"
      "    const double pjdv_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - pjdv_t0).count();\n"
      "    if (pjdv_ms >= 15.0) {\n"
      "        __android_log_print(ANDROID_LOG_INFO, \"PJDVSpike\", \"kind=sched_wait_worker ms=%.2f\", pjdv_ms);\n"
      "    }\n"
      "#endif\n"
      "}")

tc_target = source / "src" / tex_cache_cpp
tc_text = tc_target.read_text()
tc_prefix = "#ifdef __ANDROID__\n#include <android/log.h>\n#endif\n#include <chrono>\n"
if "#include <android/log.h>" not in tc_text:
    tc_target.write_text(tc_text.replace("#include ", tc_prefix + "#include ", 1))

patch(tex_cache_cpp,
      "void Image::UploadMemory(const StagingBufferRef& map, std::span<const BufferImageCopy> copies) {\n"
      "    UploadMemory(map.buffer, map.offset, copies);\n"
      "}",
      "void Image::UploadMemory(const StagingBufferRef& map, std::span<const BufferImageCopy> copies) {\n"
      "    const auto pjdv_t0 = std::chrono::steady_clock::now();\n"
      "    UploadMemory(map.buffer, map.offset, copies);\n"
      "#ifdef __ANDROID__\n"
      "    const double pjdv_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - pjdv_t0).count();\n"
      "    if (pjdv_ms >= 15.0) {\n"
      "        __android_log_print(ANDROID_LOG_INFO, \"PJDVSpike\", \"kind=tex_upload ms=%.2f copies=%zu w=%u h=%u\", pjdv_ms, copies.size(), info.size.width, info.size.height);\n"
      "    }\n"
      "#endif\n"
      "}")

patch(renderer,
      "    SCOPE_EXIT {\n        render_window.OnFrameDisplayed();\n    };",
      "    const auto pjdv_comp_t0 = std::chrono::steady_clock::now();\n"
      "    SCOPE_EXIT {\n"
      "        const double pjdv_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - pjdv_comp_t0).count();\n"
      "        if (pjdv_ms >= 25.0) {\n"
      "            __android_log_print(ANDROID_LOG_INFO, \"PJDVSpike\", \"kind=composite ms=%.2f\", pjdv_ms);\n"
      "        }\n"
      "        render_window.OnFrameDisplayed();\n"
      "    };")

# Match the two known Future Tone skin programs before SPIR-V emission. The pipeline
# key is independent of the live preference, including when warming from disk.
copy("pjdv_skin.h", "video_core/renderer_vulkan")
patch(pipe_cache, '#include "shader_recompiler/backend/spirv/emit_spirv.h"',
      '''#include "shader_recompiler/backend/spirv/emit_spirv.h"
#include "shader_recompiler/frontend/ir/ir_emitter.h"
#include "video_core/renderer_vulkan/pjdv_skin.h"''')
skin_fill = """        ConvertLegacyToGeneric(program, runtime_info);
        if (index == 5 && PjdvSkin::matches(key.unique_hashes[index])) {
            namespace IR = Shader::IR;
            unsigned channels = 0;
            for (auto* block : program.post_order_blocks) {
                for (auto& inst : block->Instructions()) {
                    if (inst.GetOpcode() != IR::Opcode::SetFragColor || inst.Arg(0).U32() != 0 ||
                        inst.Arg(1).U32() >= 3) continue;
                    IR::IREmitter ir{*block, IR::Block::InstructionList::s_iterator_to(inst)};
                    const IR::F32 x{inst.Arg(2)};
                    const auto l = ir.FPSaturate(x);
                    const auto w = ir.FPSaturate(ir.FPFma(l, ir.Imm32(-PjdvSkin::shoulder), ir.Imm32(1.f)));
                    const auto base = ir.FPFma(ir.FPMul(l, ir.Imm32(PjdvSkin::gain)), ir.FPMul(w, w), x);
                    const auto ramp = ir.FPSaturate(ir.FPFma(l, ir.Imm32(-PjdvSkin::bounceShoulder), ir.Imm32(1.f)));
                    const auto bounce = ir.FPMul(l, ir.Imm32(PjdvSkin::bounceGain[inst.Arg(1).U32()]));
                    inst.SetArg(2, ir.FPFma(bounce, ir.FPMul(ramp, ramp), base));
                    ++channels;
                }
            }
            static std::atomic<bool> logged{};
            if (channels && !logged.exchange(true)) {
                __android_log_print(ANDROID_LOG_INFO, "PJDVStyle", "skin shader compiled channels=%u", channels);
            }
        }"""
# Migrate only the exact previous preview14 shader block. A near-match must
# fail closed instead of inserting the correction twice in an existing tree.
skin_source = (source / "src" / pipe_cache).read_text()
if "PjdvSkin::matches(" in skin_source:
    previous = skin_fill[:skin_fill.index("                    const auto base = ir.FPFma(")] + (
        "                    inst.SetArg(2, ir.FPFma(ir.FPMul(l, ir.Imm32(PjdvSkin::gain)), ir.FPMul(w, w), x));"
    ) + skin_fill[skin_fill.index("\n                    ++channels;"):]
    patch(pipe_cache, previous, skin_fill)
else:
    patch(pipe_cache, "        ConvertLegacyToGeneric(program, runtime_info);", skin_fill)

# Never wait beyond this extra frame's deadline, nor spin on a busy GPU.
patch("video_core/renderer_vulkan/vk_master_semaphore.h",
      "    /// Returns the current logical tick.",
      """    bool PjdvTryComplete(u64 tick, u64 budget_ns) {
        if (IsFree(tick)) return true;
        if (!semaphore || !budget_ns) return false;
        return semaphore.Wait(tick, budget_ns);
    }

    /// Returns the current logical tick.""")
