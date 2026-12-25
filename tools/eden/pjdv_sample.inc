// Source and replay are the same size and 4-byte swapchain format. Capture just
// 1,152 bytes, owned by this presentation slot. No frame readback or device wait.
if (!extra->pjdv_probe) {
    extra->pjdv_probe = CreateWrappedBuffer(memory_allocator, 2 * PjdvHud::bytes, MemoryUsage::Download);
}
scheduler.Record([frame, extra](vk::CommandBuffer cmd) {
    if (!extra->pjdv_complete) return;
    std::array<VkBufferImageCopy, PjdvHud::strips> rows{};
    const VkMemoryBarrier before{
        .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER, .pNext = nullptr,
        .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT, .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
    };
    cmd.PipelineBarrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, before);
    for (unsigned index = 0; index < 2; ++index) {
        for (unsigned i = 0; i < rows.size(); ++i) {
            const auto& xy = PjdvHud::offsets[i];
            rows[i] = {
                .bufferOffset = index * PjdvHud::bytes + i * PjdvHud::width * 4,
                .bufferRowLength = 0, .bufferImageHeight = 0,
                .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                .imageOffset = {int(frame->width * xy[0] / 1000), int(frame->height * xy[1] / 1000), 0},
                .imageExtent = {PjdvHud::width, 1, 1},
            };
        }
        cmd.CopyImageToBuffer(index ? *extra->image : *frame->image,
                              VK_IMAGE_LAYOUT_GENERAL, *extra->pjdv_probe, rows);
    }
    const VkMemoryBarrier after{
        .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER, .pNext = nullptr,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask = VK_ACCESS_HOST_READ_BIT,
    };
    cmd.PipelineBarrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, after);
});
