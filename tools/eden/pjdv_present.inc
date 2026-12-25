// Encode replay before flushing the Main tick. All vertex data, descriptors and
// texture views captured by the game are still owned by that tick.
auto& replay = PjdvUiReplay::Get();
Frame* extra = nullptr;
if (frame->width >= 128 && frame->height >= 64 && PjdvNotes::enabled.load(std::memory_order_relaxed) && replay.gpu_capturing &&
    replay.gpu_shifted_quads != 0) {
    extra = present_manager.TryGetRenderFrame(frame->width, frame->height);
    if (extra) {
        extra->pjdv_source_id = frame->pjdv_source_id;
        extra->pjdv_frame_kind = static_cast<std::uint8_t>(PjdvTiming::FrameKind::ExtraNote);
        scheduler.RequestOutsideRenderPassOperationContext();
        scheduler.Record([extra](vk::CommandBuffer cmdbuf) {
            // The scheduler worker publishes this field before enqueuing Present.
            extra->pjdv_complete = PjdvUiReplay::Get().EmitHalfFrame(
                cmdbuf, *extra->image, VkExtent2D{extra->width, extra->height});
        });
        #include "video_core/renderer_vulkan/pjdv_sample.inc"
        scheduler.InvalidateState();
    } else {
        PjdvNotes::extraDropped.fetch_add(1, std::memory_order_relaxed);
    }
}
if (!extra && replay.gpu_capturing) {
    scheduler.Record([](vk::CommandBuffer) { PjdvUiReplay::Get().DiscardCapture(); });
}
const auto tick = scheduler.Flush(*frame->render_ready);
if (extra) { replay.slot_ticks[replay.gpu_ring_idx] = tick; extra->pjdv_tick = tick; }
present_manager.Present(frame);
if (extra) {
    // This semaphore belongs exclusively to the second present. A late or
    // incomplete replay still consumes it before the slot can be recycled.
    scheduler.Flush(*extra->render_ready);
    PjdvTiming::recordExtraNoteFrame();
    present_manager.Present(extra);
}
replay.ResetGpuFrame();
