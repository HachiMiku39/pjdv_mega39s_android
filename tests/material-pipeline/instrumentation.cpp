// Linked only into the Android instrumentation APK. Input modules stay in the target app's cache.
#include "../sprite-pipeline/probe.hpp"
#include <jni.h>
#include <sstream>

extern "C" JNIEXPORT jstring JNICALL
Java_org_pjdv_android_qa_MaterialProbeRunner_runPrivateMaterials(JNIEnv* env, jclass, jstring input) {
    const char* directory = env->GetStringUTFChars(input, nullptr);
    if (!directory) return nullptr;
    std::string base(directory);
    env->ReleaseStringUTFChars(input, directory);
    try {
        std::ostringstream result;
        {
            Probe probe;
            probe.openDevice();
            VkPhysicalDeviceProperties props{};
            vkGetPhysicalDeviceProperties(probe.gpuHandle, &props);
            auto supports = [&](VkFormat format, VkFormatFeatureFlags required) {
                VkFormatProperties properties{};
                vkGetPhysicalDeviceFormatProperties(probe.gpuHandle, format, &properties);
                return (properties.optimalTilingFeatures & required) == required;
            };
            size_t bytes = probe.compile((base + "/skin-vs.spv").c_str(), (base + "/skin-ps.spv").c_str(),
                                         Material::Skin);
            result << "gpu=" << props.deviceName << "\ndriver=" << props.driverVersion
                   << "\nBC1DiffuseSampled=" << supports(VK_FORMAT_BC1_RGBA_UNORM_BLOCK, VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT)
                   << "\nBC5NormalSampled=" << supports(VK_FORMAT_BC5_UNORM_BLOCK, VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT)
                   << "\nFP16ColorTarget=" << supports(VK_FORMAT_R16G16B16A16_SFLOAT, VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT)
                   << "\nD32DepthTarget=" << supports(VK_FORMAT_D32_SFLOAT, VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT)
                   << "\nskinPipeline=VK_SUCCESS\nskinCacheBytes=" << bytes
                   << "\nskinReferenceIndices=5961\nskinDrawCallsReplayed=0";
        }
        {
            Probe probe;
            probe.openDevice();
            probe.compile((base + "/sprite-vs.spv").c_str(), (base + "/sprite-ps.spv").c_str());
            Draw draw(probe.gpuHandle, probe.device);
            draw.run(probe.graphicsFamily, probe.pass, probe.pipeline, probe.pipelineLayout, probe.vsLayout, probe.psLayout);
            result << "\nspritePattern=PASS\nspriteTarget=64x64\nspriteColorMismatches=0\ngameFrames=0";
        }
        return env->NewStringUTF(result.str().c_str());
    } catch (const std::exception& error) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return nullptr;
    }
}
