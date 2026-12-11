// Linked only into the isolated test APK. Drain real calls before reporting a
// synthetic loss so the emulator's actual device can be shut down cleanly.
#include <vulkan/vulkan.h>
#include <android/log.h>

#define TRACE(...) __android_log_print(ANDROID_LOG_INFO, "PJDVFaultQA", __VA_ARGS__)
static unsigned devices, swaps, frames;
static bool rejectedAcquire, rejectedPresent, rejectedDrain, rejectedFence;

extern "C" {
VkResult __real_vkCreateDevice(VkPhysicalDevice, const VkDeviceCreateInfo*, const VkAllocationCallbacks*, VkDevice*);
VkResult __wrap_vkCreateDevice(VkPhysicalDevice gpu, const VkDeviceCreateInfo* info, const VkAllocationCallbacks* alloc, VkDevice* device) {
    const VkResult r = __real_vkCreateDevice(gpu, info, alloc, device);
    if (r == VK_SUCCESS) TRACE("create device=%u", ++devices);
    return r;
}
VkResult __real_vkCreateSwapchainKHR(VkDevice, const VkSwapchainCreateInfoKHR*, const VkAllocationCallbacks*, VkSwapchainKHR*);
VkResult __wrap_vkCreateSwapchainKHR(VkDevice device, const VkSwapchainCreateInfoKHR* info, const VkAllocationCallbacks* alloc, VkSwapchainKHR* swap) {
    const VkResult r = __real_vkCreateSwapchainKHR(device, info, alloc, swap);
    if (r == VK_SUCCESS) TRACE("create swap=%u device=%u", ++swaps, devices);
    return r;
}
VkResult __real_vkAcquireNextImageKHR(VkDevice, VkSwapchainKHR, uint64_t, VkSemaphore, VkFence, uint32_t*);
VkResult __wrap_vkAcquireNextImageKHR(VkDevice device, VkSwapchainKHR swap, uint64_t wait, VkSemaphore sem, VkFence fence, uint32_t* image) {
    if (!rejectedAcquire && frames >= 5) {
        rejectedAcquire = true;
        TRACE("inject acquire OUT_OF_DATE");
        return VK_ERROR_OUT_OF_DATE_KHR;
    }
    return __real_vkAcquireNextImageKHR(device, swap, wait, sem, fence, image);
}
VkResult __real_vkQueuePresentKHR(VkQueue, const VkPresentInfoKHR*);
VkResult __wrap_vkQueuePresentKHR(VkQueue queue, const VkPresentInfoKHR* info) {
    const VkResult r = __real_vkQueuePresentKHR(queue, info);
    if (r == VK_SUCCESS) {
        ++frames;
        if (!rejectedPresent && frames >= 15) {
            rejectedPresent = true;
            TRACE("inject present OUT_OF_DATE");
            return VK_ERROR_OUT_OF_DATE_KHR;
        }
        if (frames == 40) TRACE("presented=40 devices=%u swaps=%u", devices, swaps);
    }
    return r;
}
VkResult __real_vkDeviceWaitIdle(VkDevice);
VkResult __wrap_vkDeviceWaitIdle(VkDevice device) {
    const VkResult r = __real_vkDeviceWaitIdle(device);
    if (r == VK_SUCCESS && rejectedPresent && !rejectedDrain) {
        rejectedDrain = true;
        TRACE("inject drain DEVICE_LOST");
        return VK_ERROR_DEVICE_LOST;
    }
    return r;
}
VkResult __real_vkWaitForFences(VkDevice, uint32_t, const VkFence*, VkBool32, uint64_t);
VkResult __wrap_vkWaitForFences(VkDevice device, uint32_t count, const VkFence* fences, VkBool32 all, uint64_t timeout) {
    const VkResult r = __real_vkWaitForFences(device, count, fences, all, timeout);
    if (r == VK_SUCCESS && !rejectedFence && frames >= 25) {
        rejectedFence = true;
        TRACE("inject fence DEVICE_LOST");
        return VK_ERROR_DEVICE_LOST;
    }
    return r;
}
}
