// Secondary Vulkan UI/note replay engine for 120 Hz moving-note synthesis on JP 1.0.9.
// Captures the clean 1280x720 background after Draw [50] and replays the 2D UI draws [51..93]
// into a private image with verified +1/120 s moving-note vertex deltas.
// Never mutates guest memory, main-frame output, timing, judgement, audio, or saves.
#pragma once
#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <vector>
#include <android/log.h>

#include "common/pjdv_note_120.h"
#include "video_core/renderer_vulkan/pjdv_hud_guard.h"
#include "video_core/vulkan_common/vulkan_device.h"
#include "video_core/vulkan_common/vulkan_memory_allocator.h"
#include "video_core/vulkan_common/vulkan_wrapper.h"

namespace PjdvUiReplay {

inline constexpr std::uint64_t kBgSplitVs = 0x006a20a70eb1598aULL;
inline constexpr std::uint64_t kBgSplitFs = 0x6e2cdb3c81d439d9ULL;
inline constexpr std::uint64_t kBgSplitFs2 = 0x7749759ed1298735ULL;
inline constexpr std::uint64_t kNoteVs = 0x63f4ef23e55ec336ULL;
inline constexpr std::uint64_t kNoteFaceFs = 0x5625c8821c382c02ULL;
inline constexpr std::uint64_t kNoteShadowFs = 0x0995d4af3e1fcc80ULL;
inline constexpr std::size_t kMaxRecordedDraws = 128;
inline constexpr std::size_t kRingSlots = 4;
inline constexpr VkDeviceSize kSlotVbBytes = 64 * 1024;
inline constexpr VkDeviceSize kSlotIbBytes = 16 * 1024;

struct DrawArgs {
    bool is_indexed{};
    std::uint32_t num_vertices{};
    std::uint32_t num_instances{};
    std::uint32_t first_index{};
    std::int32_t base_vertex{};
    std::uint32_t base_instance{};
};

struct VertexBind {
    VkBuffer buffer{VK_NULL_HANDLE};
    VkDeviceSize offset{};
    VkDeviceSize size{VK_WHOLE_SIZE};
    VkDeviceSize stride{};
};

struct RecordedDraw {
    VkPipeline pipeline{VK_NULL_HANDLE};
    VkPipelineLayout layout{VK_NULL_HANDLE};
    VkDescriptorSet dset{VK_NULL_HANDLE};
    VkDescriptorUpdateTemplate tmpl{VK_NULL_HANDLE};
    std::size_t push_desc_offset{0};
    std::size_t push_desc_bytes{0};
    bool uses_push_desc{false};
    std::array<std::uint32_t, 8> rescaling_data{};
    std::uint32_t rescaling_data_bytes{};
    bool has_rescaling_data{};
    bool update_rescaling{};
    float scale_down_factor{1.0f};
    bool uses_render_area{};
    std::array<float, 4> render_area_data{};
    VkViewport viewport{};
    bool has_viewport{};
    VkRect2D scissor{};
    bool has_scissor{};
    std::array<float, 4> blend_constants{};
    bool has_blend_constants{};
    VkBuffer index_buffer{VK_NULL_HANDLE};
    VkDeviceSize index_offset{};
    VkIndexType index_type{VK_INDEX_TYPE_UINT16};
    std::array<VertexBind, 4> vbs{};
    std::uint32_t vb_mask{};
    bool use_ext_vb2{};
    DrawArgs args{};
    // Override buffers when moving-note vertices were shifted for +1/120 s.
    bool has_override{};
    VkBuffer override_vb{VK_NULL_HANDLE};
    VkDeviceSize override_vb_off{};
    VkBuffer override_ib{VK_NULL_HANDLE};
    VkDeviceSize override_ib_off{};
    std::uint32_t override_count{};
};

struct Engine {
    const Vulkan::Device* device{nullptr};
    Vulkan::MemoryAllocator* allocator{nullptr};
    Vulkan::vk::Image bg_copy;
    Vulkan::vk::Image half_ui;
    Vulkan::vk::ImageView half_ui_view;
    Vulkan::vk::RenderPass half_rp;
    Vulkan::vk::Framebuffer half_fb;
    VkFormat ui_format{VK_FORMAT_UNDEFINED};
    VkExtent2D ui_extent{};

    std::array<Vulkan::vk::Buffer, kRingSlots> half_vb;
    std::array<Vulkan::vk::Buffer, kRingSlots> half_ib;
    std::array<std::uint8_t*, kRingSlots> half_vb_map{};
    std::array<std::uint8_t*, kRingSlots> half_ib_map{};
    std::size_t ring_idx{0};
    VkDeviceSize vb_cursor{0};
    VkDeviceSize ib_cursor{0};

    // Active recording state (accessed ONLY on the Vulkan scheduler command-buffer thread).
    bool capturing{false};
    bool bg_ready{false};
    bool incomplete{false};
    std::atomic<bool> buffers_ready{false};
    std::array<std::uint64_t, kRingSlots> slot_ticks{};

    void DiscardCapture() {
        capturing = false;
        bg_ready = false;
        incomplete = false;
        draws.clear();
        desc_arena.clear();
        shifted_quads = 0;
    }
    bool logged_push_desc{false};
    bool logged_first_replay{false};
    bool logged_blit_filter{false};
    bool use_cubic_blit{false};
    std::uint32_t shifted_quads{0};
    std::uint32_t rescaling_words_offset{0};
    std::uint32_t rescaling_down_offset{0};
    std::uint32_t render_area_offset{0};

    RecordedDraw cur{};
    std::vector<RecordedDraw> draws;
    // Per-frame owned copy of push-descriptor payloads (immune to ring-buffer wraparound).
    std::vector<std::uint8_t> desc_arena;
    // GPU-thread scratch tag for matching UI RT address (read on GPU thread only).
    bool gpu_capturing{false};
    std::uint64_t gpu_target_rt{0};
    PjdvNotes::Snapshot gpu_snapshot{};
    bool gpu_has_snapshot{false};
    std::size_t gpu_ring_idx{0};
    VkDeviceSize gpu_vb_cursor{0};
    VkDeviceSize gpu_ib_cursor{0};
    std::uint32_t gpu_shifted_quads{0};

    bool EnsureTargets(VkFormat format, VkExtent2D extent) {
        if (!device || !allocator || format == VK_FORMAT_UNDEFINED || extent.width == 0 || extent.height == 0) {
            return false;
        }
        if (bg_copy && half_ui && half_rp && half_fb && ui_format == format &&
            ui_extent.width == extent.width && ui_extent.height == extent.height) {
            return true;
        }
        const auto& dev = device->GetLogical();
        dev.WaitIdle();
        half_fb = {};
        half_rp = {};
        half_ui_view = {};

        auto make_img = [&]() {
            return allocator->CreateImage({
                .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
                .pNext = nullptr,
                .flags = 0,
                .imageType = VK_IMAGE_TYPE_2D,
                .format = format,
                .extent = {extent.width, extent.height, 1},
                .mipLevels = 1,
                .arrayLayers = 1,
                .samples = VK_SAMPLE_COUNT_1_BIT,
                .tiling = VK_IMAGE_TILING_OPTIMAL,
                .usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT |
                         VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
                .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
                .queueFamilyIndexCount = 0,
                .pQueueFamilyIndices = nullptr,
                .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
            });
        };
        bg_copy = make_img();
        half_ui = make_img();
        half_ui_view = dev.CreateImageView({
            .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
            .pNext = nullptr,
            .flags = 0,
            .image = *half_ui,
            .viewType = VK_IMAGE_VIEW_TYPE_2D,
            .format = format,
            .components = {VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY,
                           VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY},
            .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
        });
        const VkAttachmentDescription att{
            .flags = 0,
            .format = format,
            .samples = VK_SAMPLE_COUNT_1_BIT,
            .loadOp = VK_ATTACHMENT_LOAD_OP_LOAD,
            .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
            .stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE,
            .stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE,
            .initialLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            .finalLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        };
        const VkAttachmentReference cref{0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
        const VkSubpassDescription subpass{
            .flags = 0,
            .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS,
            .inputAttachmentCount = 0,
            .pInputAttachments = nullptr,
            .colorAttachmentCount = 1,
            .pColorAttachments = &cref,
            .pResolveAttachments = nullptr,
            .pDepthStencilAttachment = nullptr,
            .preserveAttachmentCount = 0,
            .pPreserveAttachments = nullptr,
        };
        half_rp = dev.CreateRenderPass({
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO,
            .pNext = nullptr,
            .flags = 0,
            .attachmentCount = 1,
            .pAttachments = &att,
            .subpassCount = 1,
            .pSubpasses = &subpass,
            .dependencyCount = 0,
            .pDependencies = nullptr,
        });
        const VkImageView view = *half_ui_view;
        half_fb = dev.CreateFramebuffer({
            .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO,
            .pNext = nullptr,
            .flags = 0,
            .renderPass = *half_rp,
            .attachmentCount = 1,
            .pAttachments = &view,
            .width = extent.width,
            .height = extent.height,
            .layers = 1,
        });
        if (!half_vb[0]) {
            for (std::size_t i = 0; i < kRingSlots; ++i) {
                half_vb[i] = allocator->CreateBuffer({
                    .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
                    .pNext = nullptr,
                    .flags = 0,
                    .size = kSlotVbBytes,
                    .usage = VK_BUFFER_USAGE_VERTEX_BUFFER_BIT,
                    .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
                    .queueFamilyIndexCount = 0,
                    .pQueueFamilyIndices = nullptr,
                }, Vulkan::MemoryUsage::Upload);
                half_ib[i] = allocator->CreateBuffer({
                    .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
                    .pNext = nullptr,
                    .flags = 0,
                    .size = kSlotIbBytes,
                    .usage = VK_BUFFER_USAGE_INDEX_BUFFER_BIT,
                    .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
                    .queueFamilyIndexCount = 0,
                    .pQueueFamilyIndices = nullptr,
                }, Vulkan::MemoryUsage::Upload);
                half_vb_map[i] = half_vb[i].Mapped().data();
                half_ib_map[i] = half_ib[i].Mapped().data();
            }
        }
        buffers_ready.store(true, std::memory_order_release);
        ui_format = format;
        ui_extent = extent;
        use_cubic_blit = false;
        if (device->IsExtFilterCubicSupported()) {
            const VkFormatProperties props = device->GetPhysical().GetFormatProperties(format);
            if ((props.optimalTilingFeatures & VK_FORMAT_FEATURE_BLIT_SRC_BIT) &&
                (props.optimalTilingFeatures & VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_CUBIC_BIT_EXT)) {
                use_cubic_blit = true;
            }
        }
        if (!logged_blit_filter) {
            logged_blit_filter = true;
            __android_log_print(ANDROID_LOG_INFO, "PJDVNote", "replay blit_filter=%s",
                                use_cubic_blit ? "cubic_ext" : "linear");
        }
        __android_log_print(ANDROID_LOG_INFO, "PJDVNote", "replay targets ready %ux%u fmt=%d",
                            extent.width, extent.height, static_cast<int>(format));
        return true;
    }

    static VkImageMemoryBarrier Barrier(VkImage img, VkAccessFlags src, VkAccessFlags dst,
                                        VkImageLayout oldL, VkImageLayout newL) {
        return VkImageMemoryBarrier{
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .pNext = nullptr,
            .srcAccessMask = src,
            .dstAccessMask = dst,
            .oldLayout = oldL,
            .newLayout = newL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .image = img,
            .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
        };
    }

    void CopyBackground(Vulkan::vk::CommandBuffer cmdbuf, VkImage src_img, VkFormat fmt, VkExtent2D ext) {
        DiscardCapture();
        if (!EnsureTargets(fmt, ext)) {
            capturing = false;
            bg_ready = false;
            PjdvNotes::lastReplayStatus.store(-2, std::memory_order_relaxed);
            return;
        }
        const std::array pre{
            Barrier(src_img, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL),
            Barrier(*bg_copy, VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL),
        };
        cmdbuf.PipelineBarrier(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                               VK_PIPELINE_STAGE_TRANSFER_BIT, {}, {}, {}, pre);
        const VkImageCopy copy{
            .srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
            .srcOffset = {0, 0, 0},
            .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
            .dstOffset = {0, 0, 0},
            .extent = {ext.width, ext.height, 1},
        };
        cmdbuf.CopyImage(src_img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                         *bg_copy, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
        const std::array post{
            Barrier(src_img, VK_ACCESS_TRANSFER_READ_BIT,
                    VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL),
            Barrier(*bg_copy, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL),
        };
        cmdbuf.PipelineBarrier(VK_PIPELINE_STAGE_TRANSFER_BIT,
                               VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                               {}, {}, {}, post);
        draws.clear();
        desc_arena.clear();
        capturing = true;
        bg_ready = true;
        shifted_quads = 0;
        cur = {};
        cur.viewport = VkViewport{0.0f, 0.0f, static_cast<float>(ext.width), static_cast<float>(ext.height), 0.0f, 1.0f};
        cur.has_viewport = true;
        cur.scissor = VkRect2D{{0, 0}, ext};
        cur.has_scissor = true;
    }

    void OnPipeline(VkPipeline pipe, VkPipelineLayout layout, VkDescriptorSet dset,
                    VkDescriptorUpdateTemplate tmpl, const void* push_desc,
                    std::size_t push_desc_len, bool uses_push,
                    const void* rescaling_words, std::uint32_t rescaling_bytes,
                    std::uint32_t words_off, bool upd_rescaling, std::uint32_t down_off,
                    float down_factor, bool uses_ra, std::uint32_t ra_off,
                    const std::array<float, 4>& ra_data) {
        if (!capturing) return;
        cur.pipeline = pipe;
        cur.layout = layout;
        cur.dset = dset;
        cur.tmpl = tmpl;
        cur.uses_push_desc = uses_push;
        cur.push_desc_offset = 0;
        cur.push_desc_bytes = 0;
        if (uses_push && push_desc && push_desc_len > 0 && desc_arena.size() + push_desc_len <= 256 * 1024) {
            cur.push_desc_offset = desc_arena.size();
            cur.push_desc_bytes = push_desc_len;
            const auto* bytes = static_cast<const std::uint8_t*>(push_desc);
            desc_arena.insert(desc_arena.end(), bytes, bytes + push_desc_len);
        }
        if (uses_push && (!push_desc_len || !cur.push_desc_bytes)) incomplete = true;
        cur.rescaling_data = {};
        cur.rescaling_data_bytes = (std::min)(rescaling_bytes, static_cast<std::uint32_t>(sizeof(cur.rescaling_data)));
        cur.has_rescaling_data = (rescaling_words != nullptr && cur.rescaling_data_bytes > 0);
        if (cur.has_rescaling_data) {
            std::memcpy(cur.rescaling_data.data(), rescaling_words, cur.rescaling_data_bytes);
        }
        cur.update_rescaling = upd_rescaling;
        cur.scale_down_factor = down_factor;
        cur.uses_render_area = uses_ra;
        cur.render_area_data = ra_data;
        rescaling_words_offset = words_off;
        rescaling_down_offset = down_off;
        render_area_offset = ra_off;
        if (uses_push && !logged_push_desc) {
            logged_push_desc = true;
            __android_log_print(ANDROID_LOG_INFO, "PJDVNote", "pipeline uses_push_descriptor=1");
        }
    }

    void OnIndexBuffer(VkBuffer buf, VkDeviceSize off, VkIndexType type) {
        if (!capturing) return;
        cur.index_buffer = buf;
        cur.index_offset = off;
        cur.index_type = type;
    }

    void OnVertexBuffer(std::uint32_t idx, VkBuffer buf, VkDeviceSize off,
                        VkDeviceSize size, VkDeviceSize stride, bool ext2) {
        if (!capturing || idx >= cur.vbs.size()) return;
        cur.vbs[idx] = {buf, off, size, stride};
        cur.vb_mask |= (1U << idx);
        cur.use_ext_vb2 = ext2;
    }

    void OnViewport(const VkViewport& vp) {
        if (!capturing) return;
        cur.viewport = vp;
        cur.has_viewport = true;
    }

    void OnScissor(const VkRect2D& sc) {
        if (!capturing) return;
        cur.scissor = sc;
        cur.has_scissor = true;
    }

    void OnBlendConstants(const std::array<float, 4>& bc) {
        if (!capturing) return;
        cur.blend_constants = bc;
        cur.has_blend_constants = true;
    }

    void OnDraw(const DrawArgs& args, bool has_ovr, VkBuffer ovr_vb, VkDeviceSize ovr_vb_off,
                VkBuffer ovr_ib, VkDeviceSize ovr_ib_off, std::uint32_t ovr_count,
                std::uint32_t matched_q) {
        if (!capturing) return;
        if (draws.size() >= kMaxRecordedDraws || !cur.pipeline || !cur.layout ||
            (!has_ovr && args.is_indexed && !cur.index_buffer)) {
            incomplete = true;
            return;
        }
        RecordedDraw rec = cur;
        rec.args = args;
        rec.has_override = has_ovr;
        rec.override_vb = ovr_vb;
        rec.override_vb_off = ovr_vb_off;
        rec.override_ib = ovr_ib;
        rec.override_ib_off = ovr_ib_off;
        rec.override_count = ovr_count;
        if (has_ovr) shifted_quads += matched_q;
        draws.push_back(rec);
    }

    // Replays the captured UI draws onto half_ui and blits to dst_img (assumed UNDEFINED -> GENERAL).
    // Returns true if an ExtraNote frame was actually produced.
    bool EmitHalfFrame(Vulkan::vk::CommandBuffer cmdbuf, VkImage dst_img, VkExtent2D dst_ext) {
        const bool ready = capturing && bg_ready && !incomplete && !draws.empty() && shifted_quads > 0 &&
                           half_ui && bg_copy && half_rp && half_fb;
        const std::uint32_t draw_count = static_cast<std::uint32_t>(draws.size());
        const std::uint32_t q_count = shifted_quads;
        PjdvNotes::lastCapturedDraws.store(draw_count, std::memory_order_relaxed);
        PjdvNotes::lastMatchedQuads.store(q_count, std::memory_order_relaxed);
        if (!ready) {
            capturing = false;
            bg_ready = false;
            draws.clear();
            shifted_quads = 0;
            PjdvNotes::lastReplayStatus.store(q_count == 0 ? 0 : -3, std::memory_order_relaxed);
            return false;
        }
        PjdvNotes::matchedQuadsTotal.fetch_add(q_count, std::memory_order_relaxed);

        const auto pre_copy = Barrier(*half_ui, VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                                      VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        cmdbuf.PipelineBarrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                               {}, {}, {}, std::array{pre_copy});
        const VkImageCopy copy{
            .srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
            .srcOffset = {0, 0, 0},
            .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
            .dstOffset = {0, 0, 0},
            .extent = {ui_extent.width, ui_extent.height, 1},
        };
        cmdbuf.CopyImage(*bg_copy, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                         *half_ui, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
        const auto to_att = Barrier(*half_ui, VK_ACCESS_TRANSFER_WRITE_BIT,
                                    VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        cmdbuf.PipelineBarrier(VK_PIPELINE_STAGE_TRANSFER_BIT,
                               VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                               {}, {}, {}, std::array{to_att});

        const VkRenderPassBeginInfo rp_begin{
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            .pNext = nullptr,
            .renderPass = *half_rp,
            .framebuffer = *half_fb,
            .renderArea = {{0, 0}, ui_extent},
            .clearValueCount = 0,
            .pClearValues = nullptr,
        };
        cmdbuf.BeginRenderPass(rp_begin, VK_SUBPASS_CONTENTS_INLINE);

        VkPipeline last_pipe = VK_NULL_HANDLE;
        for (const auto& d : draws) {
            if (!d.pipeline || !d.layout) continue;
            if (d.pipeline != last_pipe) {
                cmdbuf.BindPipeline(VK_PIPELINE_BIND_POINT_GRAPHICS, d.pipeline);
                last_pipe = d.pipeline;
            }
            if (d.has_rescaling_data) {
                cmdbuf.PushConstants(d.layout, VK_SHADER_STAGE_ALL_GRAPHICS,
                                     rescaling_words_offset, d.rescaling_data_bytes,
                                     d.rescaling_data.data());
            }
            if (d.update_rescaling) {
                cmdbuf.PushConstants(d.layout, VK_SHADER_STAGE_ALL_GRAPHICS,
                                     rescaling_down_offset, sizeof(d.scale_down_factor),
                                     &d.scale_down_factor);
            }
            if (d.uses_render_area) {
                cmdbuf.PushConstants(d.layout, VK_SHADER_STAGE_ALL_GRAPHICS,
                                     render_area_offset, sizeof(d.render_area_data),
                                     d.render_area_data.data());
            }
            if (d.uses_push_desc) {
                if (d.tmpl && d.push_desc_bytes > 0 &&
                    d.push_desc_offset + d.push_desc_bytes <= desc_arena.size()) {
                    cmdbuf.PushDescriptorSetWithTemplateKHR(d.tmpl, d.layout, 0,
                                                            desc_arena.data() + d.push_desc_offset);
                }
            } else if (d.dset) {
                cmdbuf.BindDescriptorSets(VK_PIPELINE_BIND_POINT_GRAPHICS, d.layout, 0, d.dset, nullptr);
            }
            if (d.has_viewport) cmdbuf.SetViewport(0, std::array{d.viewport});
            if (d.has_scissor) cmdbuf.SetScissor(0, std::array{d.scissor});
            if (d.has_blend_constants) cmdbuf.SetBlendConstants(d.blend_constants.data());

            if (d.has_override) {
                const VkDeviceSize off = d.override_vb_off;
                const VkDeviceSize sz = VK_WHOLE_SIZE;
                const VkDeviceSize st = 24;
                if (d.use_ext_vb2) {
                    cmdbuf.BindVertexBuffers2EXT(0, 1, &d.override_vb, &off, &sz, &st);
                } else {
                    cmdbuf.BindVertexBuffer(0, d.override_vb, off);
                }
                cmdbuf.BindIndexBuffer(d.override_ib, d.override_ib_off, VK_INDEX_TYPE_UINT16);
                cmdbuf.DrawIndexed(d.override_count, 1, 0, 0, 0);
            } else {
                for (std::uint32_t i = 0; i < d.vbs.size(); ++i) {
                    if ((d.vb_mask & (1U << i)) == 0 || !d.vbs[i].buffer) continue;
                    const auto& vb = d.vbs[i];
                    if (d.use_ext_vb2) {
                        cmdbuf.BindVertexBuffers2EXT(i, 1, &vb.buffer, &vb.offset, &vb.size, &vb.stride);
                    } else {
                        cmdbuf.BindVertexBuffer(i, vb.buffer, vb.offset);
                    }
                }
                if (d.args.is_indexed && d.index_buffer) {
                    cmdbuf.BindIndexBuffer(d.index_buffer, d.index_offset, d.index_type);
                    cmdbuf.DrawIndexed(d.args.num_vertices, d.args.num_instances,
                                       d.args.first_index, d.args.base_vertex, d.args.base_instance);
                } else {
                    cmdbuf.Draw(d.args.num_vertices, d.args.num_instances,
                                d.args.base_vertex, d.args.base_instance);
                }
            }
        }
        cmdbuf.EndRenderPass(); // transitions half_ui -> TRANSFER_SRC_OPTIMAL

        const std::array blit_pre{
            Barrier(*half_ui, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL),
            Barrier(dst_img, 0, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL),
        };
        cmdbuf.PipelineBarrier(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                               {}, {}, {}, blit_pre);
        const VkImageBlit blit{
            .srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
            // Flip Y to match Eden's BlitScreen orientation on Android swapchain.
            .srcOffsets = {{0, static_cast<int32_t>(ui_extent.height), 0}, {static_cast<int32_t>(ui_extent.width), 0, 1}},
            .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
            .dstOffsets = {{0, 0, 0}, {static_cast<int32_t>(dst_ext.width), static_cast<int32_t>(dst_ext.height), 1}},
        };
        cmdbuf.BlitImage(*half_ui, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                         dst_img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, blit,
                         use_cubic_blit ? VK_FILTER_CUBIC_EXT : VK_FILTER_LINEAR);
        const auto dst_post = Barrier(dst_img, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                                      VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL);
        cmdbuf.PipelineBarrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                               {}, {}, {}, std::array{dst_post});

        if (!logged_first_replay) {
            logged_first_replay = true;
            __android_log_print(ANDROID_LOG_INFO, "PJDVNote",
                                "FIRST REPLAY OK draws=%u shifted_quads=%u dst=%ux%u",
                                draw_count, q_count, dst_ext.width, dst_ext.height);
        }
        capturing = false;
        bg_ready = false;
        draws.clear();
        shifted_quads = 0;
        PjdvNotes::lastReplayStatus.store(1, std::memory_order_relaxed);
        return true;
    }

    void Shutdown() {
        buffers_ready.store(false, std::memory_order_release);
        slot_ticks.fill(0);
        half_fb = {};
        half_rp = {};
        half_ui_view = {};
        half_ui = {};
        bg_copy = {};
        for (std::size_t i = 0; i < kRingSlots; ++i) {
            half_vb[i] = {};
            half_ib[i] = {};
            half_vb_map[i] = nullptr;
            half_ib_map[i] = nullptr;
        }
        draws.clear();
        desc_arena.clear();
        capturing = false;
        bg_ready = false;
        gpu_capturing = false;
        gpu_target_rt = 0;
        ui_format = VK_FORMAT_UNDEFINED;
        ui_extent = {};
        device = nullptr;
        allocator = nullptr;
    }

    // Resets GPU-thread draw capture state at the start of a new frame.
    void ResetGpuFrame() {
        gpu_capturing = false;
        gpu_target_rt = 0;
        gpu_has_snapshot = false;
        gpu_shifted_quads = 0;
        gpu_vb_cursor = 0;
        gpu_ib_cursor = 0;
        gpu_ring_idx = (gpu_ring_idx + 1) % kRingSlots;
    }
};

inline Engine& Get() {
    static Engine instance;
    return instance;
}

} // namespace PjdvUiReplay
