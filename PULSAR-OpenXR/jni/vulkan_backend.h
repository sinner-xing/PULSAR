#pragma once
#include <vulkan/vulkan.h>
#include "runtime_state.h"

namespace pulsar_xr {
constexpr const char* instanceExtensions[] = {VK_KHR_SURFACE_EXTENSION_NAME,
                                              VK_KHR_ANDROID_SURFACE_EXTENSION_NAME};
constexpr const char* deviceExtensions[] = {VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME,
                                            VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME,
                                            VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME};

struct VulkanImage;
class VulkanCompositor : public ICompositor {
public:
    virtual const std::vector<int64_t>& formats() const = 0;
    virtual XrResult allocate(PulsarSwapchain&) = 0;
    virtual XrResult acquire(PulsarSwapchain&, uint32_t) = 0;
    virtual XrResult wait(PulsarSwapchain&, uint32_t, XrDuration) = 0;
    virtual XrResult release(PulsarSwapchain&, uint32_t) = 0;
};
std::unique_ptr<VulkanCompositor> CreateVulkanCompositor(const XrGraphicsBindingVulkanKHR&);
VkImage clientImage(const VulkanImage&);
} // namespace pulsar_xr
