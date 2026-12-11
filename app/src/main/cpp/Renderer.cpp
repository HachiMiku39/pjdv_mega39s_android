#include "Renderer.h"
#include "cache-fingerprint.h"
#include <android/log.h>
#include <algorithm>
#include <cstring>
#include <limits>

namespace {
constexpr VkExtent2D sceneSize{1280,720};
constexpr VkFormat sceneFormat = VK_FORMAT_R8G8B8A8_UNORM;
constexpr uint64_t shortWait = 16000000;
constexpr uint32_t vertexCode[] =
#include "fullscreen.vert.h"
;
constexpr uint32_t sceneCode[] =
#include "scene.frag.h"
;
constexpr uint32_t presentCode[] =
#include "present.frag.h"
;

void check(VkResult value, const char* op) {
    if (value != VK_SUCCESS) throw VkFailure(op, value);
}
#define VK_TRY(call) check((call), #call)

template<class T, class F> std::vector<T> enumerate(F query) {
    for (;;) {
        uint32_t count=0;
        VK_TRY(query(&count,static_cast<T*>(nullptr)));
        std::vector<T> values(count);
        if (!count) return values;
        VkResult result=query(&count,values.data());
        if (result==VK_INCOMPLETE) continue;
        VK_TRY(result);
        values.resize(count);
        return values;
    }
}
bool has(const std::vector<VkExtensionProperties>& extensions, const char* name) {
    return std::any_of(extensions.begin(),extensions.end(),[&](const auto& ext){
        return std::strcmp(ext.extensionName,name)==0;
    });
}
VKAPI_ATTR VkBool32 VKAPI_CALL debugMessage(VkDebugUtilsMessageSeverityFlagBitsEXT severity,
    VkDebugUtilsMessageTypeFlagsEXT, const VkDebugUtilsMessengerCallbackDataEXT* data, void*) {
    __android_log_print(severity >= VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT ? ANDROID_LOG_ERROR : ANDROID_LOG_WARN,
                        "PJDVValidation","%s",data->pMessage);
    return VK_FALSE;
}

VkShaderModule shader(VkDevice device, const uint32_t* words, size_t bytes) {
    VkShaderModuleCreateInfo info{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
    info.pCode=words;
    info.codeSize=bytes;
    VkShaderModule result{};
    VK_TRY(vkCreateShaderModule(device,&info,nullptr,&result));
    return result;
}
std::array<float,4> rotation(VkSurfaceTransformFlagBitsKHR transform) {
    switch (transform) {
        case VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR: return {0,-1,1,0};
        case VK_SURFACE_TRANSFORM_ROTATE_180_BIT_KHR: return {-1,0,0,-1};
        case VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR: return {0,1,-1,0};
        case VK_SURFACE_TRANSFORM_HORIZONTAL_MIRROR_BIT_KHR: return {-1,0,0,1};
        case VK_SURFACE_TRANSFORM_HORIZONTAL_MIRROR_ROTATE_90_BIT_KHR: return {0,-1,-1,0};
        case VK_SURFACE_TRANSFORM_HORIZONTAL_MIRROR_ROTATE_180_BIT_KHR: return {1,0,0,-1};
        case VK_SURFACE_TRANSFORM_HORIZONTAL_MIRROR_ROTATE_270_BIT_KHR: return {0,1,1,0};
        default: return {1,0,0,1};
    }
}
}
VkFailure::VkFailure(const char* operation,VkResult code):
    std::runtime_error(std::string(operation)+" (VkResult "+std::to_string(code)+")"),result(code) {}

Renderer::Renderer(std::string cacheDir, std::string source, bool automatic, bool manual, bool suppress,
        CacheUpdate progress):
        disk(std::move(cacheDir)), sourceIdentity(std::move(source)), automatic(automatic),
        manual(manual), suppressed(suppress), progress(std::move(progress)) {
    if (suppress) cacheStatus.state = "cleared";
}

void Renderer::openCache() {
    std::string uuid;
    constexpr char hex[] = "0123456789abcdef";
    for (uint8_t b : properties.pipelineCacheUUID) {
        uuid.push_back(hex[b >> 4]);
        uuid.push_back(hex[b & 15]);
    }
    std::string key = sourceIdentity + "|" PJDV_HOST_FINGERPRINT "|" + uuid + "|" +
        std::to_string(properties.vendorID) + "|" + std::to_string(properties.deviceID) + "|" +
        std::to_string(properties.driverVersion) + "|" + std::to_string(properties.apiVersion);
    auto data = disk.load(key, properties, cacheStatus.state);
    VkPipelineCacheCreateInfo ci{VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO};
    ci.initialDataSize = data.size();
    ci.pInitialData = data.empty() ? nullptr : data.data();
    auto result = vkCreatePipelineCache(device, &ci, nullptr, &cache);
    if (result == VK_ERROR_DEVICE_LOST) check(result, "vkCreatePipelineCache");
    // Core Vulkan has no INVALID_PIPELINE_CACHE_DATA result. Some drivers reject
    // otherwise compatible serialized data. Only retry an ambiguous data/validation
    // rejection; an out-of-memory or lost-device result is not a bad cache file.
    const bool rejectedData = result == VK_ERROR_UNKNOWN || result == VK_ERROR_VALIDATION_FAILED_EXT;
    if (rejectedData && !data.empty()) {
        cacheStatus.state = "mismatch";
        ci.initialDataSize = 0;
        ci.pInitialData = nullptr;
        result = vkCreatePipelineCache(device, &ci, nullptr, &cache);
    } else if (result == VK_SUCCESS) {
        cacheStatus.bytes = data.size();
    }
    if (result == VK_ERROR_DEVICE_LOST) check(result, "vkCreatePipelineCache");
    if (result != VK_SUCCESS) { cache = {}; cacheStatus.state = "unavailable"; }
    progress(cacheStatus, properties, validation);
}

void Renderer::persistCache() {
    if (guestActive || !dirty || (!automatic && !manual) || suppressed || !cache) return;
    size_t size = 0;
    if (vkGetPipelineCacheData(device, cache, &size, nullptr) != VK_SUCCESS ||
        size < 32 || size > PipelineDiskCache::maxBlob) return;
    std::vector<uint8_t> bytes(size);
    if (vkGetPipelineCacheData(device, cache, &size, bytes.data()) != VK_SUCCESS || size>bytes.size()) return;
    bytes.resize(size);
    if (disk.save(bytes, properties)) {
        cacheStatus.bytes = size;
        if (manual || cacheStatus.state == "mismatch" || cacheStatus.state == "corrupt")
            cacheStatus.state = "rebuilt";
        dirty = false;
        manual = false;
    } else cacheStatus.state = "unavailable";
    progress(cacheStatus, properties, validation);
}

void Renderer::clearCache() {
    suppressed = true;
    manual = false;
    dirty = false;
    if (cache) vkDestroyPipelineCache(device, cache, nullptr);
    cache = {};
    cacheStatus.bytes = 0;
    cacheStatus.state = disk.clear() ? "cleared" : "unavailable";
    progress(cacheStatus, properties, validation);
}

void Renderer::autoCache(bool value) {
    automatic = value;
    if (value) persistCache();
}

void Renderer::transitionGuestCache(bool entering) {
    if (guestActive) {
        guestActive=false;
        persistCache();
    }
    guestActive=entering;
}

void Renderer::createInstance() {
    auto extensions=enumerate<VkExtensionProperties>([](auto* n,auto* data) {
        return vkEnumerateInstanceExtensionProperties(nullptr,n,data);
    });
    std::vector<const char*> wanted{VK_KHR_SURFACE_EXTENSION_NAME,VK_KHR_ANDROID_SURFACE_EXTENSION_NAME};
    std::vector<const char*> layers;
    VkDebugUtilsMessengerCreateInfoEXT debug{VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT};
    debug.messageSeverity=VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT|VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT;
    debug.messageType=VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT|VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT|VK_DEBUG_UTILS_MESSAGE_TYPE_PERFORMANCE_BIT_EXT;
    debug.pfnUserCallback=debugMessage;
#ifndef NDEBUG
    const auto known=enumerate<VkLayerProperties>(vkEnumerateInstanceLayerProperties);
    for (const auto& layer:known) {
        if (!std::strcmp(layer.layerName,"VK_LAYER_KHRONOS_validation")) {
            layers.push_back("VK_LAYER_KHRONOS_validation");
            break;
        }
    }
#endif
    const bool enableDebug=!layers.empty() && has(extensions,VK_EXT_DEBUG_UTILS_EXTENSION_NAME);
    if (enableDebug) wanted.push_back(VK_EXT_DEBUG_UTILS_EXTENSION_NAME);
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName="PJDV Android native preview";
    app.apiVersion=VK_API_VERSION_1_0;
    VkInstanceCreateInfo info{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    info.pApplicationInfo=&app;
    info.enabledExtensionCount=wanted.size(); info.ppEnabledExtensionNames=wanted.data();
    info.enabledLayerCount=layers.size(); info.ppEnabledLayerNames=layers.data();
    info.pNext=enableDebug?&debug:nullptr;
    VK_TRY(vkCreateInstance(&info,nullptr,&instance));
    validation=!layers.empty();
    if (enableDebug) {
        auto create=reinterpret_cast<PFN_vkCreateDebugUtilsMessengerEXT>(vkGetInstanceProcAddr(instance,"vkCreateDebugUtilsMessengerEXT"));
        if (create) VK_TRY(create(instance,&debug,nullptr,&messenger));
    }
}

void Renderer::createDevice() {
    const auto devices=enumerate<VkPhysicalDevice>([&](auto* n,auto* data) {
        return vkEnumeratePhysicalDevices(instance,n,data);
    });
    for (auto candidate:devices) {
        const auto extensions=enumerate<VkExtensionProperties>([&](auto* n,auto* data){
            return vkEnumerateDeviceExtensionProperties(candidate,nullptr,n,data);
        });
        if (!has(extensions,VK_KHR_SWAPCHAIN_EXTENSION_NAME)) continue;
        VkFormatProperties formatProps{};
        vkGetPhysicalDeviceFormatProperties(candidate,sceneFormat,&formatProps);
        const auto flags=VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT|VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT|VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
        if ((formatProps.optimalTilingFeatures&flags)!=flags) continue;
        uint32_t count=0;
        vkGetPhysicalDeviceQueueFamilyProperties(candidate,&count,nullptr);
        std::vector<VkQueueFamilyProperties> families(count);
        vkGetPhysicalDeviceQueueFamilyProperties(candidate,&count,families.data());
        for (uint32_t i=0;i<count;i++) {
            VkBool32 canPresent=VK_TRUE;
            if (surface) VK_TRY(vkGetPhysicalDeviceSurfaceSupportKHR(candidate,i,surface,&canPresent));
            if (canPresent && (families[i].queueFlags&VK_QUEUE_GRAPHICS_BIT)) {
                gpu=candidate; family=i; break;
            }
        }
        if (gpu) break;
    }
    if (!gpu) throw VkFailure("No graphics/present queue with RGBA8 scene support",VK_ERROR_FEATURE_NOT_PRESENT);
    chosenOffscreen=!surface;
    vkGetPhysicalDeviceProperties(gpu,&properties);
    progress(cacheStatus, properties, validation);
    const float priority=1;
    VkDeviceQueueCreateInfo queues{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    queues.queueFamilyIndex=family; queues.queueCount=1; queues.pQueuePriorities=&priority;
    const char* extension=VK_KHR_SWAPCHAIN_EXTENSION_NAME;
    VkDeviceCreateInfo info{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    info.queueCreateInfoCount=1; info.pQueueCreateInfos=&queues;
    info.enabledExtensionCount=1; info.ppEnabledExtensionNames=&extension;
    VkPhysicalDeviceFeatures supported{},enabled{};
    vkGetPhysicalDeviceFeatures(gpu,&supported);
    enabled.textureCompressionBC=supported.textureCompressionBC;
    info.pEnabledFeatures=&enabled;
    guestBcEnabled=enabled.textureCompressionBC;
    VK_TRY(vkCreateDevice(gpu,&info,nullptr,&device));
    vkGetDeviceQueue(device,family,0,&queue);
    VkCommandPoolCreateInfo poolInfo{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    poolInfo.flags=VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT; poolInfo.queueFamilyIndex=family;
    VK_TRY(vkCreateCommandPool(device,&poolInfo,nullptr,&pool));
    VkCommandBufferAllocateInfo alloc{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    alloc.commandPool=pool; alloc.level=VK_COMMAND_BUFFER_LEVEL_PRIMARY; alloc.commandBufferCount=1;
    VK_TRY(vkAllocateCommandBuffers(device,&alloc,&command));
    if (!suppressed) openCache();
    createScene();
}

VkImageView Renderer::createView(VkImage image,VkFormat format) {
    VkImageViewCreateInfo info{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    info.viewType=VK_IMAGE_VIEW_TYPE_2D; info.image=image; info.format=format;
    info.subresourceRange={VK_IMAGE_ASPECT_COLOR_BIT,0,1,0,1};
    VkImageView view{};
    VK_TRY(vkCreateImageView(device,&info,nullptr,&view));
    return view;
}
VkFramebuffer Renderer::createFrame(VkRenderPass pass,VkImageView view,VkExtent2D size) {
    VkFramebufferCreateInfo info{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
    info.renderPass=pass; info.attachmentCount=1; info.pAttachments=&view;
    info.width=size.width; info.height=size.height; info.layers=1;
    VkFramebuffer frame{};
    VK_TRY(vkCreateFramebuffer(device,&info,nullptr,&frame));
    return frame;
}
VkRenderPass Renderer::createPass(VkFormat format,VkImageLayout final) {
    VkAttachmentDescription att{};
    att.format=format; att.samples=VK_SAMPLE_COUNT_1_BIT;
    att.loadOp=VK_ATTACHMENT_LOAD_OP_CLEAR; att.storeOp=VK_ATTACHMENT_STORE_OP_STORE;
    att.stencilLoadOp=VK_ATTACHMENT_LOAD_OP_DONT_CARE; att.stencilStoreOp=VK_ATTACHMENT_STORE_OP_DONT_CARE;
    att.initialLayout=VK_IMAGE_LAYOUT_UNDEFINED; att.finalLayout=final;
    VkAttachmentReference ref{0,VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
    VkSubpassDescription sub{};
    sub.pipelineBindPoint=VK_PIPELINE_BIND_POINT_GRAPHICS;
    sub.colorAttachmentCount=1; sub.pColorAttachments=&ref;
    VkSubpassDependency dep[2]{};
    dep[0].srcSubpass=VK_SUBPASS_EXTERNAL; dep[0].dstSubpass=0;
    dep[0].srcStageMask=VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    dep[0].dstStageMask=VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    dep[0].dstAccessMask=VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
    dep[1].srcSubpass=0; dep[1].dstSubpass=VK_SUBPASS_EXTERNAL;
    dep[1].srcStageMask=VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    dep[1].srcAccessMask=VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
    dep[1].dstStageMask=VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT; dep[1].dstAccessMask=VK_ACCESS_SHADER_READ_BIT;
    VkRenderPassCreateInfo info{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
    info.attachmentCount=1; info.pAttachments=&att; info.subpassCount=1; info.pSubpasses=&sub;
    info.dependencyCount=final==VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL?2:1; info.pDependencies=dep;
    VkRenderPass pass{};
    VK_TRY(vkCreateRenderPass(device,&info,nullptr,&pass));
    return pass;
}

void Renderer::createScene() {
    VkImageCreateInfo image{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    image.imageType=VK_IMAGE_TYPE_2D; image.format=sceneFormat;
    image.extent={sceneSize.width,sceneSize.height,1}; image.mipLevels=1; image.arrayLayers=1;
    image.samples=VK_SAMPLE_COUNT_1_BIT; image.tiling=VK_IMAGE_TILING_OPTIMAL;
    image.usage=VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT|VK_IMAGE_USAGE_SAMPLED_BIT;
    VK_TRY(vkCreateImage(device,&image,nullptr,&scene));
    VkMemoryRequirements requirements{};
    vkGetImageMemoryRequirements(device,scene,&requirements);
    VkPhysicalDeviceMemoryProperties props{};
    vkGetPhysicalDeviceMemoryProperties(gpu,&props);
    uint32_t type=0;
    while (type<props.memoryTypeCount &&
        (!(requirements.memoryTypeBits & (1u<<type)) ||
         !(props.memoryTypes[type].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT))) ++type;
    if (type==props.memoryTypeCount) throw VkFailure("No scene image memory",VK_ERROR_FEATURE_NOT_PRESENT);
    VkMemoryAllocateInfo alloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    alloc.allocationSize=requirements.size; alloc.memoryTypeIndex=type;
    VK_TRY(vkAllocateMemory(device,&alloc,nullptr,&memory));
    VK_TRY(vkBindImageMemory(device,scene,memory,0));
    sceneView=createView(scene,sceneFormat);
    VkSamplerCreateInfo samp{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
    samp.magFilter=samp.minFilter=VK_FILTER_LINEAR;
    samp.addressModeU=samp.addressModeV=samp.addressModeW=VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    VK_TRY(vkCreateSampler(device,&samp,nullptr,&sampler));
    VkDescriptorSetLayoutBinding binding{0,VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,1,VK_SHADER_STAGE_FRAGMENT_BIT,nullptr};
    VkDescriptorSetLayoutCreateInfo desc{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
    desc.bindingCount=1; desc.pBindings=&binding;
    VK_TRY(vkCreateDescriptorSetLayout(device,&desc,nullptr,&descriptors));
    VkDescriptorPoolSize size{VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,1};
    VkDescriptorPoolCreateInfo dpi{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
    dpi.maxSets=1; dpi.poolSizeCount=1; dpi.pPoolSizes=&size;
    VK_TRY(vkCreateDescriptorPool(device,&dpi,nullptr,&descriptorPool));
    VkDescriptorSetAllocateInfo dsa{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
    dsa.descriptorPool=descriptorPool; dsa.descriptorSetCount=1; dsa.pSetLayouts=&descriptors;
    VK_TRY(vkAllocateDescriptorSets(device,&dsa,&set));
    bindPresentationView(sceneView);
    VkPushConstantRange constants{VK_SHADER_STAGE_VERTEX_BIT|VK_SHADER_STAGE_FRAGMENT_BIT,0,sizeof(float)*5};
    VkPipelineLayoutCreateInfo pli{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    pli.setLayoutCount=1; pli.pSetLayouts=&descriptors; pli.pushConstantRangeCount=1; pli.pPushConstantRanges=&constants;
    VK_TRY(vkCreatePipelineLayout(device,&pli,nullptr,&layout));
    scenePass=createPass(sceneFormat,VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    sceneFramebuffer=createFrame(scenePass,sceneView,sceneSize);
    scenePipeline=createPipeline(scenePass,false);
}

VkPipeline Renderer::createPipeline(VkRenderPass pass,bool present) {
    cacheStatus.busy = true;
    progress(cacheStatus, properties, validation);
    VkShaderModule vs=shader(device,vertexCode,sizeof(vertexCode));
    VkShaderModule fs{};
    try {
        fs=present?shader(device,presentCode,sizeof(presentCode)):shader(device,sceneCode,sizeof(sceneCode));
    } catch (...) { vkDestroyShaderModule(device,vs,nullptr); throw; }
    VkPipelineShaderStageCreateInfo stages[2]{};
    for (auto& stage:stages) { stage.sType=VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO; stage.pName="main"; }
    stages[0].stage=VK_SHADER_STAGE_VERTEX_BIT; stages[0].module=vs;
    stages[1].stage=VK_SHADER_STAGE_FRAGMENT_BIT; stages[1].module=fs;
    VkPipelineVertexInputStateCreateInfo vertices{VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
    VkPipelineInputAssemblyStateCreateInfo ia{VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO};
    ia.topology=VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
    VkPipelineViewportStateCreateInfo vp{VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO};
    vp.viewportCount=vp.scissorCount=1;
    VkPipelineRasterizationStateCreateInfo rs{VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO};
    rs.polygonMode=VK_POLYGON_MODE_FILL; rs.cullMode=VK_CULL_MODE_NONE; rs.lineWidth=1;
    VkPipelineMultisampleStateCreateInfo ms{VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO};
    ms.rasterizationSamples=VK_SAMPLE_COUNT_1_BIT;
    VkPipelineColorBlendAttachmentState blend{};
    blend.colorWriteMask=VK_COLOR_COMPONENT_R_BIT|VK_COLOR_COMPONENT_G_BIT|VK_COLOR_COMPONENT_B_BIT|VK_COLOR_COMPONENT_A_BIT;
    VkPipelineColorBlendStateCreateInfo cb{VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO};
    cb.attachmentCount=1; cb.pAttachments=&blend;
    VkDynamicState dynamics[]{VK_DYNAMIC_STATE_VIEWPORT,VK_DYNAMIC_STATE_SCISSOR};
    VkPipelineDynamicStateCreateInfo ds{VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO};
    ds.dynamicStateCount=2; ds.pDynamicStates=dynamics;
    VkGraphicsPipelineCreateInfo pipe{VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
    pipe.stageCount=2; pipe.pStages=stages; pipe.pVertexInputState=&vertices; pipe.pInputAssemblyState=&ia;
    pipe.pViewportState=&vp; pipe.pRasterizationState=&rs; pipe.pMultisampleState=&ms;
    pipe.pColorBlendState=&cb; pipe.pDynamicState=&ds; pipe.layout=layout; pipe.renderPass=pass;
    VkPipeline result{};
    VkResult status=vkCreateGraphicsPipelines(device,cache,1,&pipe,nullptr,&result);
    vkDestroyShaderModule(device,vs,nullptr); vkDestroyShaderModule(device,fs,nullptr);
    check(status,"vkCreateGraphicsPipelines");
    cacheStatus.busy = false;
    cacheStatus.done = present ? static_cast<unsigned>(outputVariants.size()) + 2u : 1u;
    if (cache) dirty = true;
    progress(cacheStatus, properties, validation);
    return result;
}

void Renderer::createChain(uint32_t width,uint32_t height) {
    VkSurfaceCapabilitiesKHR caps{};
    VK_TRY(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(gpu,surface,&caps));
    auto formats=enumerate<VkSurfaceFormatKHR>([&](auto* n,auto* data){
        return vkGetPhysicalDeviceSurfaceFormatsKHR(gpu,surface,n,data);
    });
    if (formats.empty()) throw VkFailure("No display format",VK_ERROR_FORMAT_NOT_SUPPORTED);
    VkSurfaceFormatKHR format=formats.front();
    for (const auto& f:formats) {
        if (f.colorSpace==VK_COLOR_SPACE_SRGB_NONLINEAR_KHR &&
            (f.format==VK_FORMAT_R8G8B8A8_UNORM || f.format==VK_FORMAT_B8G8R8A8_UNORM)) {
            format=f; break;
        }
    }
    if (format.format==VK_FORMAT_UNDEFINED) format.format=VK_FORMAT_R8G8B8A8_UNORM;
    auto transform=caps.currentTransform;
    orientation=rotation(transform);
    const bool quarterTurn=orientation[0]==0;
    VkExtent2D desired=caps.currentExtent;
    if (desired.width==std::numeric_limits<uint32_t>::max()) desired={width,height};
    if (!desired.width || !desired.height || !caps.maxImageExtent.width || !caps.maxImageExtent.height)
        throw VkFailure("Waiting for visible surface",VK_ERROR_OUT_OF_DATE_KHR);
    if (quarterTurn) std::swap(desired.width,desired.height);
    extent={std::clamp(desired.width,caps.minImageExtent.width,caps.maxImageExtent.width),
            std::clamp(desired.height,caps.minImageExtent.height,caps.maxImageExtent.height)};
    const float ratio=quarterTurn?720.f/1280.f:1280.f/720.f;
    const float vw=std::min(float(extent.width),extent.height*ratio), vh=vw/ratio;
    viewport={(extent.width-vw)*.5f,(extent.height-vh)*.5f,vw,vh,0.f,1.f};
    VkSwapchainCreateInfoKHR swap{VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR};
    swap.surface=surface; swap.minImageCount=caps.minImageCount+1;
    if (caps.maxImageCount) swap.minImageCount=std::min(swap.minImageCount,caps.maxImageCount);
    swap.imageFormat=format.format; swap.imageColorSpace=format.colorSpace; swap.imageExtent=extent;
    swap.imageArrayLayers=1; swap.imageUsage=VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    swap.imageSharingMode=VK_SHARING_MODE_EXCLUSIVE; swap.preTransform=transform;
    for (auto mode:{VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR,
                    VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR,VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR}) {
        if (caps.supportedCompositeAlpha&mode) { swap.compositeAlpha=mode; break; }
    }
    swap.presentMode=VK_PRESENT_MODE_FIFO_KHR; swap.clipped=VK_TRUE;
    VK_TRY(vkCreateSwapchainKHR(device,&swap,nullptr,&chain));
    auto images=enumerate<VkImage>([&](auto* n,auto* data){return vkGetSwapchainImagesKHR(device,chain,n,data);});
    prepareOutput(format.format);
    persistCache();
    views.reserve(images.size()); framebuffers.reserve(images.size()); presented.reserve(images.size());
    VkSemaphoreCreateInfo sem{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    for (const auto image:images) {
        views.push_back(createView(image,format.format));
        framebuffers.push_back(createFrame(outputPass,views.back(),extent));
        VkSemaphore signal{};
        VK_TRY(vkCreateSemaphore(device,&sem,nullptr,&signal)); presented.push_back(signal);
    }
    VK_TRY(vkCreateSemaphore(device,&sem,nullptr,&acquired));
    VkFenceCreateInfo fence{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    fence.flags=VK_FENCE_CREATE_SIGNALED_BIT;
    VK_TRY(vkCreateFence(device,&fence,nullptr,&done));
    __android_log_print(ANDROID_LOG_INFO,"PJDVPreview","GPU=%s api=%u.%u.%u vendor=%04x device=%04x driver=%u validation=%s view=%ux%u buffer=%ux%u transform=%u images=%zu",
        properties.deviceName,VK_VERSION_MAJOR(properties.apiVersion),VK_VERSION_MINOR(properties.apiVersion),
        VK_VERSION_PATCH(properties.apiVersion),properties.vendorID,properties.deviceID,properties.driverVersion,
        validation?"on":"unavailable/off",width,height,extent.width,extent.height,transform,images.size());
}

void Renderer::prepareOutput(VkFormat format) {
    for (const auto& variant:outputVariants) {
        if (variant.format==format) {
            outputPass=variant.pass;
            outputPipeline=variant.pipeline;
            return;
        }
    }
    cacheStatus.total=static_cast<unsigned>(outputVariants.size())+2u;
    VkRenderPass pass=createPass(format, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
    VkPipeline pipeline{};
    try { pipeline=createPipeline(pass,true); }
    catch (...) { vkDestroyRenderPass(device,pass,nullptr); throw; }
    outputVariants.push_back({format,pass,pipeline});
    outputPass=pass;
    outputPipeline=pipeline;
}

void Renderer::prepareScene() {
    if (!instance) createInstance();
    if (!device) createDevice();
    // A render-pass-compatible pipeline does not require actual swapchain images.
    // RGBA8 is the preferred mobile target. Attach adds the actual format if needed.
    prepareOutput(sceneFormat);
    persistCache();
}

void Renderer::attach(ANativeWindow* window,uint32_t width,uint32_t height) {
    if (!instance) createInstance();
    VkAndroidSurfaceCreateInfoKHR info{VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR};
    info.window=window;
    VK_TRY(vkCreateAndroidSurfaceKHR(instance,&info,nullptr,&surface));
    if (!device) createDevice();
    VkBool32 supported=VK_FALSE;
    VK_TRY(vkGetPhysicalDeviceSurfaceSupportKHR(gpu,family,surface,&supported));
    if (!supported) throw VkFailure(chosenOffscreen ? "Reselect presentation queue" :
            "Graphics queue does not support new surface", VK_ERROR_FEATURE_NOT_PRESENT);
    chosenOffscreen=false;
    createChain(width,height);
}

void Renderer::bindPresentationView(VkImageView view) {
    if (view == sampledView) return;
    VkDescriptorImageInfo sampled{sampler, view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    VkWriteDescriptorSet write{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
    write.dstSet = set;
    write.descriptorCount = 1;
    write.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    write.pImageInfo = &sampled;
    vkUpdateDescriptorSets(device, 1, &write, 0, nullptr);
    sampledView = view;
}

GuestWindowImages::Ticket Renderer::submitGuestWindowTexture(uint32_t index, GuestWindowImages::Encode encode) {
    if (!device || !encode || index >= 2) return {};
    try {
        if (!guestWindow) guestWindow = std::make_unique<GuestWindowImages>(gpu, device, queue, family, guestBcEnabled);
        return guestWindow->submit(index,std::move(encode),cache,&dirty);
    } catch (const GuestWindowError& failure) { throw VkFailure(failure.what(),failure.status); }
}

bool Renderer::submitIsolatedGuestDraw(uint32_t index,GuestWindowImages::Encode encode) {
    if (!device || !encode || index>=2)return false;
    if(!isolatedDrawTarget)isolatedDrawTarget=std::make_unique<GuestWindowImages>(gpu,device,queue,family,guestBcEnabled);
    auto ticket=isolatedDrawTarget->submit(index,std::move(encode),cache,&dirty);
    if(!ticket)return false;
    // Never sample this incomplete layer through the live window's compositor.
    isolatedDrawTarget->consumed(ticket);
    return true;
}
void Renderer::retireGuestWindow() {
    isolatedDrawTarget.reset();
    if (!guestWindow) return;
    // The guest pool owns submitted image views. Retire all uses before rebinding the descriptor.
    guestWindow.reset();
    sampledView = {};
}

bool Renderer::presentGuestWindowTexture(GuestWindowImages::Ticket ticket,GuestDisplayReceipt receipt) {
    if (!guestWindow || !chain || !pollGuestDisplayRead()) return false;
    VkImageView view = guestWindow->readyView(device, queue, ticket);
    if (!view || !drawFrame(0.f, &ticket, view)) return false;
    guestDisplayRead=std::move(receipt);
    return true;
}
bool Renderer::pollGuestDisplayRead() {
    if (!guestDisplayRead) return true;
    const auto status=vkGetFenceStatus(device,done);
    if (status==VK_NOT_READY) return false;
    check(status,"guest compositor fence");
    guestDisplayRead->store(true,std::memory_order_release);
    guestDisplayRead.reset();
    return true;
}

bool Renderer::draw(float seconds) { return drawFrame(seconds, nullptr, sceneView); }

bool Renderer::drawFrame(float seconds, const GuestWindowImages::Ticket* guest, VkImageView source) {
    if (!chain || !source) return false;
    auto busy=vkWaitForFences(device,1,&done,VK_TRUE,shortWait);
    if (busy==VK_TIMEOUT) return false;
    check(busy,"vkWaitForFences");
    // This descriptor set is reused only after the last consumer fence has signalled.
    bindPresentationView(source);
    uint32_t index{};
    auto acquire=vkAcquireNextImageKHR(device,chain,shortWait,acquired,VK_NULL_HANDLE,&index);
    if (acquire==VK_TIMEOUT || acquire==VK_NOT_READY) return false;
    if (acquire!=VK_SUBOPTIMAL_KHR) check(acquire,"vkAcquireNextImageKHR");
    VK_TRY(vkResetCommandBuffer(command,0));
    VkCommandBufferBeginInfo start{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    start.flags=VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    VK_TRY(vkBeginCommandBuffer(command,&start));
    VkClearValue clear{};
    clear.color.float32[3]=1.f;
    const auto drawPass=[&](VkRenderPass pass,VkFramebuffer frame,VkPipeline pipeline,VkExtent2D size,
                            VkViewport vp,const std::array<float,4>& transform,bool isOutput) {
        VkRenderPassBeginInfo begin{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO};
        begin.renderPass=pass; begin.framebuffer=frame; begin.renderArea.extent=size;
        begin.clearValueCount=1; begin.pClearValues=&clear;
        vkCmdBeginRenderPass(command,&begin,VK_SUBPASS_CONTENTS_INLINE);
        vkCmdSetViewport(command,0,1,&vp); vkCmdSetScissor(command,0,1,&begin.renderArea);
        vkCmdBindPipeline(command,VK_PIPELINE_BIND_POINT_GRAPHICS,pipeline);
        float constants[]{transform[0],transform[1],transform[2],transform[3],seconds};
        vkCmdPushConstants(command,layout,VK_SHADER_STAGE_VERTEX_BIT|VK_SHADER_STAGE_FRAGMENT_BIT,
                           0,sizeof(constants),constants);
        if (isOutput) vkCmdBindDescriptorSets(command,VK_PIPELINE_BIND_POINT_GRAPHICS,layout,0,1,&set,0,nullptr);
        vkCmdDraw(command,3,1,0,0);
        vkCmdEndRenderPass(command);
    };
    if (!guest) drawPass(scenePass,sceneFramebuffer,scenePipeline,sceneSize,{0,0,1280,720,0,1},{1,0,0,1},false);
    drawPass(outputPass,framebuffers[index],outputPipeline,extent,viewport,orientation,true);
    VK_TRY(vkEndCommandBuffer(command));
    VK_TRY(vkResetFences(device,1,&done));
    const VkPipelineStageFlags stage=VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    submit.waitSemaphoreCount=1; submit.pWaitSemaphores=&acquired; submit.pWaitDstStageMask=&stage;
    submit.commandBufferCount=1; submit.pCommandBuffers=&command;
    // Presentation may outlive the submit fence. Reacquisition of THIS image
    // (and waiting its acquire semaphore) makes reuse of its signal semaphore safe.
    submit.signalSemaphoreCount=1; submit.pSignalSemaphores=&presented[index];
    VK_TRY(vkQueueSubmit(queue,1,&submit,done));
    if (guest) guestWindow->consumed(*guest);
    VkPresentInfoKHR present{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
    present.waitSemaphoreCount=1; present.pWaitSemaphores=&presented[index];
    present.swapchainCount=1; present.pSwapchains=&chain; present.pImageIndices=&index;
    VK_TRY(vkQueuePresentKHR(queue,&present));
    if (acquire==VK_SUBOPTIMAL_KHR) throw VkFailure("Acquired suboptimal image",acquire);
    return true;
}

VkResult Renderer::detach() {
    VkResult drain = VK_SUCCESS;
    if (device) {
        // Run exclusively on the worker. Drain both drawing and queued presents
        // before retiring the native window, including interrupted frame attempts.
        drain = vkDeviceWaitIdle(device);
        if (drain==VK_SUCCESS && guestDisplayRead) guestDisplayRead->store(true,std::memory_order_release);
        guestDisplayRead.reset();
        if (done) vkDestroyFence(device,done,nullptr);
        if (acquired) vkDestroySemaphore(device,acquired,nullptr);
        for (auto semaphore:presented) vkDestroySemaphore(device,semaphore,nullptr);
        for (auto frame:framebuffers) vkDestroyFramebuffer(device,frame,nullptr);
        for (auto view:views) vkDestroyImageView(device,view,nullptr);
        if (chain) vkDestroySwapchainKHR(device,chain,nullptr);
    }
    done={}; acquired={}; presented.clear(); framebuffers.clear(); views.clear();
    chain={}; extent={};
    if (surface) vkDestroySurfaceKHR(instance,surface,nullptr);
    surface={};
    return drain;
}
void Renderer::reset() {
    detach();
    isolatedDrawTarget.reset();
    guestWindow.reset();
    sampledView = {};
    if (device) {
        if (cache) vkDestroyPipelineCache(device,cache,nullptr);
        for (const auto& variant : outputVariants) {
            vkDestroyPipeline(device,variant.pipeline,nullptr);
            vkDestroyRenderPass(device,variant.pass,nullptr);
        }
        outputVariants.clear();
        outputPipeline={}; outputPass={};
        vkDestroyPipeline(device,scenePipeline,nullptr);
        vkDestroyFramebuffer(device,sceneFramebuffer,nullptr);
        vkDestroyRenderPass(device,scenePass,nullptr);
        vkDestroyPipelineLayout(device,layout,nullptr);
        vkDestroyDescriptorPool(device,descriptorPool,nullptr);
        vkDestroyDescriptorSetLayout(device,descriptors,nullptr);
        vkDestroySampler(device,sampler,nullptr);
        vkDestroyImageView(device,sceneView,nullptr);
        vkDestroyImage(device,scene,nullptr);
        vkFreeMemory(device,memory,nullptr);
        vkDestroyCommandPool(device,pool,nullptr);
        vkDestroyDevice(device,nullptr);
    }
    if (messenger) {
        auto destroy=reinterpret_cast<PFN_vkDestroyDebugUtilsMessengerEXT>(vkGetInstanceProcAddr(instance,"vkDestroyDebugUtilsMessengerEXT"));
        if (destroy) destroy(instance,messenger,nullptr);
    }
    if (instance) vkDestroyInstance(instance,nullptr);
    instance={}; device={}; gpu={}; messenger={};
}
Renderer::~Renderer() { reset(); }
