// The rendering submit already signalled this binary semaphore. Wait even
// when skipping the swapchain, and fence reuse of the output and semaphore.
const VkSemaphore ready = *frame->render_ready;
const VkPipelineStageFlags wait_stage = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
const VkSubmitInfo retire{
    .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
    .pNext = nullptr,
    .waitSemaphoreCount = 1,
    .pWaitSemaphores = &ready,
    .pWaitDstStageMask = &wait_stage,
    .commandBufferCount = 0,
    .pCommandBuffers = nullptr,
    .signalSemaphoreCount = 0,
    .pSignalSemaphores = nullptr,
};
std::scoped_lock submit_lock{scheduler.submit_mutex};
frame->present_done.Reset();
const VkResult retired = device.GetGraphicsQueue().Submit(retire, *frame->present_done);
if (retired == VK_ERROR_DEVICE_LOST) device.ReportLoss();
vk::Check(retired);
PjdvNotes::extraDropped.fetch_add(1, std::memory_order_relaxed);
return;
