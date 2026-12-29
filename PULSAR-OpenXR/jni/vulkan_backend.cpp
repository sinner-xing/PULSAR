#include <EGL/egl.h>
#include <android/hardware_buffer.h>
#include <jni.h>
#include <unistd.h>
#include <algorithm>
#include <chrono>
#include <stdexcept>
#include <thread>
#include "vulkan_backend.h"
#include "pulsar_log.h"
#include "atw_math.h"
#include "plsr_tracker.h"
#include "cv10_optics_xr.h"

namespace pulsar_xr {
namespace {
void check(VkResult result, const char* operation) {
    if (result != VK_SUCCESS)
        throw std::runtime_error(std::string(operation) + " VkResult=" + std::to_string(result));
}
#define VK_CALL(expr) check((expr), #expr)
template <typename T> T proc(VkDevice device, const char* name) {
    auto fn = reinterpret_cast<T>(vkGetDeviceProcAddr(device, name));
    if (!fn) throw std::runtime_error(std::string("Missing ") + name);
    return fn;
}
struct Queue {
    VkDevice device{};
    VkQueue queue{};
    uint32_t family{};
    PFN_vkGetAndroidHardwareBufferPropertiesANDROID properties{};
    PFN_vkGetSemaphoreFdKHR exportFd{};
    PFN_vkImportSemaphoreFdKHR importFd{};
    void init(VkDevice d, uint32_t f, uint32_t index) {
        device = d;
        family = f;
        vkGetDeviceQueue(device, family, index, &queue);
        if (!queue) throw std::runtime_error("Missing Vulkan graphics queue");
        properties = proc<PFN_vkGetAndroidHardwareBufferPropertiesANDROID>(
            d, "vkGetAndroidHardwareBufferPropertiesANDROID");
        exportFd = proc<PFN_vkGetSemaphoreFdKHR>(d, "vkGetSemaphoreFdKHR");
        importFd = proc<PFN_vkImportSemaphoreFdKHR>(d, "vkImportSemaphoreFdKHR");
    }
};

struct Devices {
    XrGraphicsBindingVulkanKHR binding;
    Queue app, comp;
    std::vector<int64_t> formats;
    explicit Devices(const XrGraphicsBindingVulkanKHR& b) : binding(b) { binding.next = nullptr; }
    ~Devices() {
        if (comp.device) vkDestroyDevice(comp.device, nullptr);
    }
    void init() {
        auto gpu = binding.physicalDevice;
        uint32_t n = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(gpu, &n, nullptr);
        std::vector<VkQueueFamilyProperties> families(n);
        vkGetPhysicalDeviceQueueFamilyProperties(gpu, &n, families.data());
        auto f = binding.queueFamilyIndex;
        if (f >= n || !(families[f].queueFlags & VK_QUEUE_GRAPHICS_BIT) ||
            binding.queueIndex >= families[f].queueCount)
            throw std::runtime_error("Invalid Vulkan graphics queue");
        VkPhysicalDeviceExternalSemaphoreInfo syncInfo{};
        syncInfo.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_SEMAPHORE_INFO;
        syncInfo.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
        VkExternalSemaphoreProperties sync{};
        sync.sType = VK_STRUCTURE_TYPE_EXTERNAL_SEMAPHORE_PROPERTIES;
        vkGetPhysicalDeviceExternalSemaphoreProperties(gpu, &syncInfo, &sync);
        constexpr auto neededSync =
            VK_EXTERNAL_SEMAPHORE_FEATURE_IMPORTABLE_BIT | VK_EXTERNAL_SEMAPHORE_FEATURE_EXPORTABLE_BIT;
        if ((sync.externalSemaphoreFeatures & neededSync) != neededSync)
            throw std::runtime_error("Vulkan SYNC_FD semaphore import/export unsupported");
        app.init(binding.device, f, binding.queueIndex);
        float priority = 1;
        VkDeviceQueueCreateInfo q{};
        q.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        q.queueFamilyIndex = f;
        q.queueCount = 1;
        q.pQueuePriorities = &priority;
        VkDeviceCreateInfo ci{};
        ci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        ci.queueCreateInfoCount = 1;
        ci.pQueueCreateInfos = &q;
        std::vector<const char*> names(std::begin(deviceExtensions), std::end(deviceExtensions));
        names.push_back(VK_KHR_SWAPCHAIN_EXTENSION_NAME);
        ci.enabledExtensionCount = names.size();
        ci.ppEnabledExtensionNames = names.data();
        VK_CALL(vkCreateDevice(gpu, &ci, nullptr, &comp.device));
        comp.init(comp.device, f, 0);
        for (auto fmt : {VK_FORMAT_R8G8B8A8_SRGB, VK_FORMAT_R8G8B8A8_UNORM}) {
            VkFormatProperties props{};
            vkGetPhysicalDeviceFormatProperties(gpu, fmt, &props);
            constexpr VkFormatFeatureFlags needed =
                VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT | VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT;
            if ((props.optimalTilingFeatures & needed) != needed) continue;
            VkPhysicalDeviceExternalImageFormatInfo ext{};
            ext.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO;
            ext.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
            VkPhysicalDeviceImageFormatInfo2 info{};
            info.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2;
            info.pNext = &ext;
            info.type = VK_IMAGE_TYPE_2D;
            info.format = VK_FORMAT_R8G8B8A8_UNORM;
            info.tiling = VK_IMAGE_TILING_OPTIMAL;
            info.usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
            if (fmt == VK_FORMAT_R8G8B8A8_SRGB) {
                info.flags = VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT;
                info.usage |= VK_IMAGE_USAGE_TRANSFER_DST_BIT;
                if (!(props.optimalTilingFeatures & VK_FORMAT_FEATURE_TRANSFER_SRC_BIT)) continue;
            }
            VkExternalImageFormatProperties external{};
            external.sType = VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES;
            VkImageFormatProperties2 out{};
            out.sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2;
            out.pNext = &external;
            auto result = vkGetPhysicalDeviceImageFormatProperties2(gpu, &info, &out);
            if (result == VK_ERROR_FORMAT_NOT_SUPPORTED) continue;
            VK_CALL(result);
            if (external.externalMemoryProperties.externalMemoryFeatures &
                VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT)
                formats.push_back(fmt);
        }
        if (formats.empty()) throw std::runtime_error("No importable RGBA Vulkan swapchain format");
    }
};

struct ImageSide {
    Queue* q{};
    VkImage images[2]{};
    VkDeviceMemory memory[2]{};
    // A single-layer UNORM image can be shared directly. Android RGBA8 buffers
    // have a UNORM base format, and gralloc need not support array allocations.
    // Keep the client array intact and copy each layer to one shared image.
    VkImage client{};
    VkDeviceMemory clientMemory{};
    VkImageView view[2]{};
    VkCommandPool pool{};
    VkCommandBuffer commands[3]{};
    VkSemaphore send{}, receive{};
    VkFence done{};
    bool pending = false;
    void wait() {
        if (!pending) return;
        VK_CALL(vkWaitForFences(q->device, 1, &done, VK_TRUE, UINT64_MAX));
        pending = false;
    }
    ~ImageSide() {
        if (!q) return;
        auto d = q->device;
        if (pending && vkWaitForFences(d, 1, &done, VK_TRUE, UINT64_MAX) != VK_SUCCESS)
            PX_LOGE("[VK] image teardown fence failed");
        vkDestroyFence(d, done, nullptr);
        vkDestroySemaphore(d, send, nullptr);
        vkDestroySemaphore(d, receive, nullptr);
        vkDestroyCommandPool(d, pool, nullptr);
        for (auto v : view)
            vkDestroyImageView(d, v, nullptr);
        vkDestroyImage(d, client, nullptr);
        vkFreeMemory(d, clientMemory, nullptr);
        for (int i = 0; i < 2; i++) {
            vkDestroyImage(d, images[i], nullptr);
            vkFreeMemory(d, memory[i], nullptr);
        }
    }
    void init(Queue& queue, AHardwareBuffer* const* buffers, const VkImageCreateInfo& ci, bool output,
              VkPhysicalDevice gpu, VkFormat format, uint32_t layers) {
        q = &queue;
        auto d = q->device;
        for (uint32_t i = 0; i < layers; i++) {
            auto buffer = buffers[i];
            auto& image = images[i];
            VK_CALL(vkCreateImage(d, &ci, nullptr, &image));
            VkAndroidHardwareBufferPropertiesANDROID props{};
            props.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
            VK_CALL(q->properties(d, buffer, &props));
            if (!props.memoryTypeBits) throw std::runtime_error("AHB has no memory type");
            VkMemoryDedicatedAllocateInfo dedicated{};
            dedicated.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO;
            dedicated.image = image;
            VkImportAndroidHardwareBufferInfoANDROID import{
                VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID, &dedicated, buffer};
            VkMemoryAllocateInfo alloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &import, props.allocationSize,
                                       static_cast<uint32_t>(__builtin_ctz(props.memoryTypeBits))};
            VK_CALL(vkAllocateMemory(d, &alloc, nullptr, &memory[i]));
            VK_CALL(vkBindImageMemory(d, image, memory[i], 0));
            if (output) {

                VkImageViewCreateInfo vi{};
                vi.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
                vi.image = image;
                vi.viewType = VK_IMAGE_VIEW_TYPE_2D;
                vi.format = format;
                vi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
                VK_CALL(vkCreateImageView(d, &vi, nullptr, &view[i]));
            }
        }
        if (!output && (format == VK_FORMAT_R8G8B8A8_SRGB || layers == 2)) {
            auto local = ci;
            local.pNext = nullptr;
            local.format = format;
            local.arrayLayers = layers;
            local.usage |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
            VK_CALL(vkCreateImage(d, &local, nullptr, &client));
            VkMemoryRequirements req{};
            vkGetImageMemoryRequirements(d, client, &req);
            VkPhysicalDeviceMemoryProperties types{};
            vkGetPhysicalDeviceMemoryProperties(gpu, &types);
            uint32_t i = 0;
            for (; i < types.memoryTypeCount; i++) {
                if ((req.memoryTypeBits & (1u << i)) &&
                    (types.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT))
                    break;
            }
            if (i == types.memoryTypeCount) throw std::runtime_error("No device-local sRGB memory");
            VkMemoryAllocateInfo localAlloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, nullptr, req.size, i};
            VK_CALL(vkAllocateMemory(d, &localAlloc, nullptr, &clientMemory));
            VK_CALL(vkBindImageMemory(d, client, clientMemory, 0));
        }
        VkCommandPoolCreateInfo pi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, nullptr, 0, q->family};
        VK_CALL(vkCreateCommandPool(d, &pi, nullptr, &pool));
        VkCommandBufferAllocateInfo ai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, nullptr, pool,
                                       VK_COMMAND_BUFFER_LEVEL_PRIMARY, 3};
        VK_CALL(vkAllocateCommandBuffers(d, &ai, commands));
        VkExportSemaphoreCreateInfo ex{VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO, nullptr,
                                       VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT};
        VkSemaphoreCreateInfo si{};
        si.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
        si.pNext = &ex;
        VK_CALL(vkCreateSemaphore(d, &si, nullptr, &send));
        si.pNext = nullptr;
        VK_CALL(vkCreateSemaphore(d, &si, nullptr, &receive));
        VkFenceCreateInfo fi{};
        fi.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        VK_CALL(vkCreateFence(d, &fi, nullptr, &done));
        // Commands 0/1/2: first use, release to external, acquire from external.
        for (int i = 0; i < 3; i++) {
            auto cmd = commands[i];
            VkCommandBufferBeginInfo begin{};
            begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
            VK_CALL(vkBeginCommandBuffer(cmd, &begin));
            const auto layout =
                output ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
            const VkAccessFlags access =
                output ? VK_ACCESS_SHADER_READ_BIT
                       : (VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
            VkImageMemoryBarrier b{};
            b.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
            for (uint32_t layer = 0; layer < layers; layer++) {
                b.image = images[layer];
                b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, ci.arrayLayers};
                b.oldLayout = i == 0 ? VK_IMAGE_LAYOUT_UNDEFINED : i == 1 ? layout : VK_IMAGE_LAYOUT_GENERAL;
                b.newLayout = i == 1 ? VK_IMAGE_LAYOUT_GENERAL : layout;
                b.srcAccessMask = i == 1 ? access : 0;
                b.dstAccessMask = i == 1 ? 0 : access;
                b.srcQueueFamilyIndex = i == 2 ? VK_QUEUE_FAMILY_EXTERNAL : q->family;
                b.dstQueueFamilyIndex = i == 1 ? VK_QUEUE_FAMILY_EXTERNAL : q->family;
                auto barrier = [&](const VkImageMemoryBarrier& transition) {
                    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                                         VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, nullptr, 0, nullptr, 1,
                                         &transition);
                };
                if (client && i == 0) {
                    auto first = b;
                    first.image = client;
                    first.subresourceRange.baseArrayLayer = layer;
                    barrier(first);
                }
                if (client && i == 1) {
                    auto src = b;
                    src.image = client;
                    src.subresourceRange.baseArrayLayer = layer;
                    src.dstQueueFamilyIndex = q->family;
                    src.newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
                    src.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
                    barrier(src);
                    auto dst = src;
                    dst.image = images[layer];
                    dst.subresourceRange.baseArrayLayer = 0;
                    dst.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
                    dst.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
                    barrier(dst);
                    VkImageCopy copy{};
                    copy.srcSubresource =
                        copy.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, ci.arrayLayers};
                    copy.srcSubresource.baseArrayLayer = layer;
                    copy.extent = ci.extent;
                    vkCmdCopyImage(cmd, client, src.newLayout, images[layer], dst.newLayout, 1, &copy);
                    std::swap(src.oldLayout, src.newLayout);
                    std::swap(src.srcAccessMask, src.dstAccessMask);
                    barrier(src);
                    b.oldLayout = dst.newLayout;
                    b.srcAccessMask = dst.dstAccessMask;
                }
                barrier(b);
            }
            VK_CALL(vkEndCommandBuffer(cmd));
        }
    }
    void submit(int index) {
        wait();
        VK_CALL(vkResetFences(q->device, 1, &done));
        VkSubmitInfo info{};
        info.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        VkPipelineStageFlags stage = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
        info.commandBufferCount = 1;
        info.pCommandBuffers = &commands[index];
        if (index == 1) {
            info.signalSemaphoreCount = 1;
            info.pSignalSemaphores = &send;
        }
        if (index == 2) {
            info.waitSemaphoreCount = 1;
            info.pWaitSemaphores = &receive;
            info.pWaitDstStageMask = &stage;
        }
        VK_CALL(vkQueueSubmit(q->queue, 1, &info, done));
        pending = true;
    }
    // Only acquire/release touch the client queue. Transfer ownership through
    // GENERAL, importing a temporary sync fd on the receiving device. Each
    // side retains its own fence until the command buffer can be reused.
    void handOff(ImageSide& to) {
        to.wait();
        submit(1);
        VkSemaphoreGetFdInfoKHR get{VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR, nullptr, send,
                                    VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT};
        int fd = -1;
        VK_CALL(q->exportFd(q->device, &get, &fd));
        VkImportSemaphoreFdInfoKHR put{VK_STRUCTURE_TYPE_IMPORT_SEMAPHORE_FD_INFO_KHR,
                                       nullptr,
                                       to.receive,
                                       VK_SEMAPHORE_IMPORT_TEMPORARY_BIT,
                                       VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT,
                                       fd};
        auto result = to.q->importFd(to.q->device, &put);
        if (result != VK_SUCCESS && fd >= 0) close(fd);
        VK_CALL(result);
        to.submit(2);
    }
};
} // namespace

struct VulkanImage {
    std::shared_ptr<Devices> devices;
    ImageSide app, comp;
    bool first = true;
    void init(const std::shared_ptr<Devices>& owner, const PulsarSwapchain& sc) {
        devices = owner;
        VkExternalMemoryImageCreateInfo ext{
            VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, nullptr,
            VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID};
        VkImageCreateInfo ci{};
        ci.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
        ci.pNext = &ext;
        ci.imageType = VK_IMAGE_TYPE_2D;
        ci.extent = {sc.width, sc.height, 1};
        ci.format = VK_FORMAT_R8G8B8A8_UNORM;
        ci.mipLevels = 1;
        ci.arrayLayers = 1;
        ci.samples = VK_SAMPLE_COUNT_1_BIT;
        ci.tiling = VK_IMAGE_TILING_OPTIMAL;
        ci.usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
        if (sc.usageFlags & XR_SWAPCHAIN_USAGE_TRANSFER_SRC_BIT) ci.usage |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
        if (sc.usageFlags & XR_SWAPCHAIN_USAGE_TRANSFER_DST_BIT) ci.usage |= VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        if (sc.usageFlags & XR_SWAPCHAIN_USAGE_MUTABLE_FORMAT_BIT)
            ci.flags |= VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT;
        if (sc.format == VK_FORMAT_R8G8B8A8_SRGB) {
            ci.flags |= VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT;
            ci.usage |= VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        }
        if (sc.arraySize == 2) ci.usage |= VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        // Include GPU-specific usage bits required by the Android allocator.
        VkPhysicalDeviceExternalImageFormatInfo externalInfo{};
        externalInfo.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO;
        externalInfo.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
        VkPhysicalDeviceImageFormatInfo2 query{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2,
                                               &externalInfo,
                                               ci.format,
                                               ci.imageType,
                                               ci.tiling,
                                               ci.usage,
                                               ci.flags};
        VkAndroidHardwareBufferUsageANDROID usage{};
        usage.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_USAGE_ANDROID;
        VkExternalImageFormatProperties external{};
        external.sType = VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES;
        external.pNext = &usage;
        VkImageFormatProperties2 properties{};
        properties.sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2;
        properties.pNext = &external;
        VK_CALL(
            vkGetPhysicalDeviceImageFormatProperties2(owner->binding.physicalDevice, &query, &properties));
        if (!(external.externalMemoryProperties.externalMemoryFeatures &
              VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT))
            throw std::runtime_error("Requested Android image usage is not importable");
        AHardwareBuffer_Desc desc{};
        desc.width = sc.width;
        desc.height = sc.height;
        desc.layers = 1;
        desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        desc.usage = usage.androidHardwareBufferUsage;
        AHardwareBuffer* buffers[2]{};
        struct Buffers {
            AHardwareBuffer** data;
            ~Buffers() {
                for (int i = 0; i < 2; i++)
                    if (data[i]) AHardwareBuffer_release(data[i]);
            }
        } refs{buffers};
        for (uint32_t i = 0; i < sc.arraySize; i++) {
            int err = AHardwareBuffer_allocate(&desc, &buffers[i]);
            if (err) throw std::runtime_error("AHardwareBuffer_allocate " + std::to_string(err));
        }
        app.init(owner->app, buffers, ci, false, owner->binding.physicalDevice,
                 static_cast<VkFormat>(sc.format), sc.arraySize);
        comp.init(owner->comp, buffers, ci, true, owner->binding.physicalDevice,
                  static_cast<VkFormat>(sc.format), sc.arraySize);
    }
};
VkImage clientImage(const VulkanImage& image) {
    return image.app.client ? image.app.client : image.app.images[0];
}

namespace {
constexpr uint32_t vertexCode[] =
#include "vert.inc"
    ;
constexpr uint32_t fragmentCode[] =
#include "frag.inc"
    ;
struct Layer {
    XrQuaternionf rotation;
    float origin[4];
    float geometry[4];
    float rect[4];
    int32_t mode[4];
};
static_assert(sizeof(Layer) == 80);

struct Target {
    VkImageView view{};
    VkFramebuffer fb{};
    VkSemaphore ready{};
};
struct Output {
    Devices& devices;
    VkDevice d;
    VkSurfaceKHR surface{};
    VkSwapchainKHR swapchain{};
    VkExtent2D size{};
    VkRenderPass pass{};
    VkDescriptorSetLayout sets{};
    VkDescriptorPool descriptors{};
    VkPipelineLayout layout{};
    VkPipeline pipeline{};
    VkShaderModule modules[2]{};
    VkSampler sampler{};
    VkCommandPool pool{};
    VkCommandBuffer cmd{};
    VkSemaphore available{};
    VkFence complete{};
    std::vector<Target> targets;
    explicit Output(Devices& dev) : devices(dev), d(dev.comp.device) {}
    ~Output() {
        if (vkDeviceWaitIdle(d) != VK_SUCCESS) PX_LOGE("[VK] output teardown failed");
        vkDestroyFence(d, complete, nullptr);
        vkDestroySemaphore(d, available, nullptr);
        vkDestroyCommandPool(d, pool, nullptr);
        vkDestroyDescriptorPool(d, descriptors, nullptr);
        vkDestroySampler(d, sampler, nullptr);
        vkDestroyPipeline(d, pipeline, nullptr);
        for (auto m : modules)
            vkDestroyShaderModule(d, m, nullptr);
        vkDestroyPipelineLayout(d, layout, nullptr);
        vkDestroyDescriptorSetLayout(d, sets, nullptr);
        for (auto& t : targets) {
            vkDestroyFramebuffer(d, t.fb, nullptr);
            vkDestroyImageView(d, t.view, nullptr);
            vkDestroySemaphore(d, t.ready, nullptr);
        }
        vkDestroyRenderPass(d, pass, nullptr);
        vkDestroySwapchainKHR(d, swapchain, nullptr);
        vkDestroySurfaceKHR(devices.binding.instance, surface, nullptr);
    }
    void init(const DisplayState& state) {
        auto gpu = devices.binding.physicalDevice;
        VkAndroidSurfaceCreateInfoKHR androidInfo{VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR, nullptr,
                                                  0, state.window};
        VK_CALL(vkCreateAndroidSurfaceKHR(devices.binding.instance, &androidInfo, nullptr, &surface));
        VkBool32 present = VK_FALSE;
        VK_CALL(vkGetPhysicalDeviceSurfaceSupportKHR(gpu, devices.comp.family, surface, &present));
        if (!present) throw std::runtime_error("Vulkan queue cannot present to CV10");
        VkSurfaceCapabilitiesKHR caps{};
        VK_CALL(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(gpu, surface, &caps));
        uint32_t n = 0;
        VK_CALL(vkGetPhysicalDeviceSurfaceFormatsKHR(gpu, surface, &n, nullptr));
        std::vector<VkSurfaceFormatKHR> formats(n);
        VK_CALL(vkGetPhysicalDeviceSurfaceFormatsKHR(gpu, surface, &n, formats.data()));
        auto fmt = std::find_if(formats.begin(), formats.end(), [](const auto& f) {
            return (f.format == VK_FORMAT_R8G8B8A8_UNORM || f.format == VK_FORMAT_B8G8R8A8_UNORM) &&
                   f.colorSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR;
        });
        if (fmt == formats.end()) throw std::runtime_error("CV10 lacks UNORM surface");
        size = caps.currentExtent;
        if (size.width == UINT32_MAX)
            size = {static_cast<uint32_t>(state.width), static_cast<uint32_t>(state.height)};
        if (!size.width || !size.height || size.width % 2 ||
            !(caps.supportedTransforms & VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR))
            throw std::runtime_error("Invalid CV10 surface geometry");
        VkSwapchainCreateInfoKHR ci{};
        ci.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR;
        ci.surface = surface;
        ci.minImageCount = caps.minImageCount;
        ci.imageFormat = fmt->format;
        ci.imageColorSpace = fmt->colorSpace;
        ci.imageExtent = size;
        ci.imageArrayLayers = 1;
        ci.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
        ci.preTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
        ci.compositeAlpha = (caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
                                ? VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR
                                : VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
        if (!(caps.supportedCompositeAlpha & ci.compositeAlpha))
            throw std::runtime_error("No opaque CV10 composition mode");
        ci.presentMode = VK_PRESENT_MODE_FIFO_KHR;
        ci.clipped = VK_TRUE;
        VK_CALL(vkCreateSwapchainKHR(d, &ci, nullptr, &swapchain));
        VK_CALL(vkGetSwapchainImagesKHR(d, swapchain, &n, nullptr));
        std::vector<VkImage> images(n);
        VK_CALL(vkGetSwapchainImagesKHR(d, swapchain, &n, images.data()));
        VkAttachmentDescription attachment{};
        attachment.format = fmt->format;
        attachment.samples = VK_SAMPLE_COUNT_1_BIT;
        attachment.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
        attachment.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
        attachment.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        attachment.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
        attachment.finalLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
        VkAttachmentReference color{0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
        VkSubpassDescription sub{};
        sub.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
        sub.colorAttachmentCount = 1;
        sub.pColorAttachments = &color;
        VkSubpassDependency dep{VK_SUBPASS_EXTERNAL,
                                0,
                                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                                0,
                                VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                                0};
        VkRenderPassCreateInfo rp{
            VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO, nullptr, 0, 1, &attachment, 1, &sub, 1, &dep};
        VK_CALL(vkCreateRenderPass(d, &rp, nullptr, &pass));
        targets.resize(n);
        VkSemaphoreCreateInfo sem{};
        sem.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
        for (uint32_t i = 0; i < n; i++) {
            auto& t = targets[i];
            VkImageViewCreateInfo view{};
            view.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
            view.image = images[i];
            view.viewType = VK_IMAGE_VIEW_TYPE_2D;
            view.format = fmt->format;
            view.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
            VK_CALL(vkCreateImageView(d, &view, nullptr, &t.view));
            VkFramebufferCreateInfo fb{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO,
                                       nullptr,
                                       0,
                                       pass,
                                       1,
                                       &t.view,
                                       size.width,
                                       size.height,
                                       1};
            VK_CALL(vkCreateFramebuffer(d, &fb, nullptr, &t.fb));
            VK_CALL(vkCreateSemaphore(d, &sem, nullptr, &t.ready));
        }
        VK_CALL(vkCreateSemaphore(d, &sem, nullptr, &available));
        VkFenceCreateInfo fi{};
        fi.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        VK_CALL(vkCreateFence(d, &fi, nullptr, &complete));
        VkCommandPoolCreateInfo pi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, nullptr, 0,
                                   devices.comp.family};
        VK_CALL(vkCreateCommandPool(d, &pi, nullptr, &pool));
        VkCommandBufferAllocateInfo ai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, nullptr, pool,
                                       VK_COMMAND_BUFFER_LEVEL_PRIMARY, 1};
        VK_CALL(vkAllocateCommandBuffers(d, &ai, &cmd));
        buildPipeline();
        PX_LOGI("[VK] CV10 %ux%u, %u images, generation=%d", size.width, size.height, n, state.generation);
    }
    void buildPipeline() {
        VkSamplerCreateInfo sm{};
        sm.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
        sm.magFilter = sm.minFilter = VK_FILTER_LINEAR;
        sm.addressModeU = sm.addressModeV = sm.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        VK_CALL(vkCreateSampler(d, &sm, nullptr, &sampler));
        VkDescriptorSetLayoutBinding binding{0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1,
                                             VK_SHADER_STAGE_FRAGMENT_BIT, nullptr};
        VkDescriptorSetLayoutCreateInfo ds{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, nullptr, 0, 1,
                                           &binding};
        VK_CALL(vkCreateDescriptorSetLayout(d, &ds, nullptr, &sets));
        VkDescriptorPoolSize capacity{VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 2 * kMaxFrameImages};
        VkDescriptorPoolCreateInfo dp{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
                                      nullptr,
                                      0,
                                      capacity.descriptorCount,
                                      1,
                                      &capacity};
        VK_CALL(vkCreateDescriptorPool(d, &dp, nullptr, &descriptors));
        VkPushConstantRange range{VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(Layer)};
        VkPipelineLayoutCreateInfo pl{
            VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, nullptr, 0, 1, &sets, 1, &range};
        VK_CALL(vkCreatePipelineLayout(d, &pl, nullptr, &layout));
        VkPipelineShaderStageCreateInfo stages[2]{};
        for (int i = 0; i < 2; i++) {
            VkShaderModuleCreateInfo module{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, nullptr, 0,
                                            i ? sizeof(fragmentCode) : sizeof(vertexCode),
                                            i ? fragmentCode : vertexCode};
            VK_CALL(vkCreateShaderModule(d, &module, nullptr, &modules[i]));
            stages[i] = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
                         nullptr,
                         0,
                         i ? VK_SHADER_STAGE_FRAGMENT_BIT : VK_SHADER_STAGE_VERTEX_BIT,
                         modules[i],
                         "main",
                         nullptr};
        }
        VkPipelineVertexInputStateCreateInfo input{};
        input.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;
        VkPipelineInputAssemblyStateCreateInfo assembly{};
        assembly.sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO;
        assembly.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
        VkRect2D scissor{{0, 0}, size};
        VkPipelineViewportStateCreateInfo viewport{
            VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO, nullptr, 0, 1, nullptr, 1, &scissor};
        VkDynamicState dynamic = VK_DYNAMIC_STATE_VIEWPORT;
        VkPipelineDynamicStateCreateInfo dsInfo{VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO, nullptr,
                                                0, 1, &dynamic};
        VkPipelineRasterizationStateCreateInfo raster{};
        raster.sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;
        raster.lineWidth = 1;
        VkPipelineMultisampleStateCreateInfo samples{};
        samples.sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
        samples.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
        VkPipelineColorBlendAttachmentState blend{};
        blend.blendEnable = VK_TRUE;
        blend.srcColorBlendFactor = VK_BLEND_FACTOR_ONE;
        blend.dstColorBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
        blend.colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT | VK_COLOR_COMPONENT_B_BIT;
        VkPipelineColorBlendStateCreateInfo colors{};
        colors.sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;
        colors.attachmentCount = 1;
        colors.pAttachments = &blend;
        VkGraphicsPipelineCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
        info.stageCount = 2;
        info.pStages = stages;
        info.pVertexInputState = &input;
        info.pInputAssemblyState = &assembly;
        info.pViewportState = &viewport;
        info.pRasterizationState = &raster;
        info.pMultisampleState = &samples;
        info.pColorBlendState = &colors;
        info.pDynamicState = &dsInfo;
        info.layout = layout;
        info.renderPass = pass;
        VK_CALL(vkCreateGraphicsPipelines(d, nullptr, 1, &info, nullptr, &pipeline));
    }
    void draw(const CompositorViewSubmit& image, Layer& p, XrCompositionLayerFlags flags) {
        const float w = image.texW, h = image.texH;
        p.rect[0] = image.rectX / w;
        p.rect[1] = image.rectY / h;
        p.rect[2] = image.rectW / w;
        p.rect[3] = image.rectH / h;
        p.mode[2] = (flags & XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT)
                        ? ((flags & XR_COMPOSITION_LAYER_UNPREMULTIPLIED_ALPHA_BIT) ? 2 : 1)
                        : 0;
        if (image.format == VK_FORMAT_R8G8B8A8_SRGB) p.mode[3] |= 4;
        VkDescriptorSet set{};
        VkDescriptorSetAllocateInfo alloc{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO, nullptr,
                                          descriptors, 1, &sets};
        VK_CALL(vkAllocateDescriptorSets(d, &alloc, &set));
        auto view = image.vk->comp.view[image.arrayLayer < 0 ? 0 : image.arrayLayer];
        VkDescriptorImageInfo info{sampler, view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
        VkWriteDescriptorSet write{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,    nullptr, set,     0,      0, 1,
                                   VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &info,   nullptr, nullptr};
        vkUpdateDescriptorSets(d, 1, &write, 0, nullptr);
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 0, 1, &set, 0, nullptr);
        vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(p), &p);
        vkCmdDraw(cmd, 3, 1, 0, 0);
    }
    VkResult present(const CompositorFrameSubmit& frame, const DebugOverrides& debug, int generation) {
        uint32_t index = 0;
        const auto result =
            vkAcquireNextImageKHR(d, swapchain, frame.predictedDisplayPeriod, available, nullptr, &index);
        if (result == VK_TIMEOUT || result == VK_ERROR_OUT_OF_DATE_KHR || result == VK_ERROR_SURFACE_LOST_KHR)
            return result;
        if (result != VK_SUBOPTIMAL_KHR) VK_CALL(result);
        auto& t = targets[index];
        VK_CALL(vkResetCommandPool(d, pool, 0));
        VK_CALL(vkResetDescriptorPool(d, descriptors, 0));
        VkCommandBufferBeginInfo begin{};
        begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        VK_CALL(vkBeginCommandBuffer(cmd, &begin));
        VkClearValue clear{};
        clear.color.float32[3] = 1;
        VkRenderPassBeginInfo rp{
            VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, nullptr, pass, t.fb, {{0, 0}, size}, 1, &clear};
        vkCmdBeginRenderPass(cmd, &rp, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
        timespec ts{};
        clock_gettime(CLOCK_MONOTONIC, &ts);
        auto target = AndroidTrackingProvider()->sample(ts.tv_sec * 1000000000LL + ts.tv_nsec +
                                                        frame.predictedDisplayPeriod);
        bool warp = frame.headLive && target.headLive && target.recenterSeq == frame.recenterSeq &&
                    target.trackingSessionEpoch == frame.trackingEpoch &&
                    frame.bridgeGeneration == generation;
        for (int eye = 0; eye < 2; eye++) {
            VkViewport vp{eye * size.width * 0.5f, 0, size.width * 0.5f, float(size.height), 0, 1};
            vkCmdSetViewport(cmd, 0, 1, &vp);
            uint32_t panel = 0;
            for (uint32_t i = 0; i < frame.layerCount; i++) {
                Layer p{};
                p.mode[0] = eye;
                p.mode[3] = (debug.cv10Rotate ? 1 : 0) | (debug.enableDistort ? 2 : 0);
                if (frame.hasStereoLayer && i == frame.projectionIndex) {
                    const auto& src = frame.eyes[eye];
                    p.rotation = frame.projectionViewSpace
                                     ? QuatConjugate(NormalizeQuat(frame.sourceEye[eye]))
                                     : WarpRotation(!warp, frame.sourceEye[eye], target.headPose.orientation);
                    p.geometry[0] = std::tan(src.fov.angleLeft);
                    p.geometry[1] = std::tan(src.fov.angleRight);
                    p.geometry[2] = std::tan(src.fov.angleDown);
                    p.geometry[3] = std::tan(src.fov.angleUp);
                    draw(src, p, frame.projectionFlags);
                } else {
                    const auto& src = frame.panels[panel++];
                    if (src.visibility == (eye ? XR_EYE_VISIBILITY_LEFT : XR_EYE_VISIBILITY_RIGHT)) continue;
                    p.mode[1] = 1;
                    auto pose = src.eyeInQuad[eye];
                    if (warp && !src.viewSpace) {
                        auto offset = PoseIdentity();
                        offset.position.x = (eye ? 0.5f : -0.5f) * Cv10OpticalParams::kIpdMeters;
                        pose = PoseMultiply(src.localToPanel, PoseMultiply(target.headPose, offset));
                    }
                    p.rotation = pose.orientation;
                    p.origin[0] = pose.position.x;
                    p.origin[1] = pose.position.y;
                    p.origin[2] = pose.position.z;
                    p.geometry[0] = src.size.width;
                    p.geometry[1] = src.size.height;
                    p.geometry[2] = src.radius;
                    p.geometry[3] = src.centralAngle;
                    draw(src.image, p, src.flags);
                }
            }
        }
        vkCmdEndRenderPass(cmd);
        VK_CALL(vkEndCommandBuffer(cmd));
        VkPipelineStageFlags stage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        VkSubmitInfo submit{
            VK_STRUCTURE_TYPE_SUBMIT_INFO, nullptr, 1, &available, &stage, 1, &cmd, 1, &t.ready};
        VK_CALL(vkResetFences(d, 1, &complete));
        VK_CALL(vkQueueSubmit(devices.comp.queue, 1, &submit, complete));
        VkPresentInfoKHR pi{
            VK_STRUCTURE_TYPE_PRESENT_INFO_KHR, nullptr, 1, &t.ready, 1, &swapchain, &index, nullptr};
        auto status = vkQueuePresentKHR(devices.comp.queue, &pi);
        VK_CALL(vkWaitForFences(d, 1, &complete, VK_TRUE, UINT64_MAX));
        return status == VK_SUCCESS ? result : status;
    }
};

class Backend final : public VulkanCompositor {
    std::shared_ptr<Devices> devices;
    IDisplayBridge* bridge{};
    std::thread worker;
    mutable std::mutex mu;
    std::condition_variable cv;
    bool running = false;
    CompositorStats stats;
    DisplayModeSnapshot mode;
    CompositorFrameSubmit frame;
    void fail(const std::exception& e) {
        PX_LOGE("[VK] %s", e.what());
        if (stats.firstError.empty()) stats.firstError = e.what();
        stats.outputStatus = OutputStatus::FAILED;
        running = false;
        cv.notify_all();
    }
    bool contains(const std::shared_ptr<SwapchainSyncState>& sync, int index = -1) {
        for (int i = 0; i < kMaxFrameImages; i++) {
            auto& img = frame.image(i);
            if (img.syncState == sync && (index < 0 || img.imageIndex == uint32_t(index))) return true;
        }
        return false;
    }
    void clear() {
        for (int i = 0; i < kMaxFrameImages; i++) {
            auto& img = frame.image(i);
            if (!img.syncState) continue;
            auto& slot = img.syncState->slots[img.imageIndex];
            std::lock_guard<std::mutex> guard(slot.mu);
            slot.inUseByCompositor = --slot.pendingRefs != 0;
            if (!slot.inUseByCompositor) {
                img.syncState->displayedIndex.store(-1);
                slot.cv.notify_all();
            }
        }
        frame = {};
    }
    void loop() {
        std::unique_lock<std::mutex> lock(mu);
        try {
            auto debug = bridge->readDebugOverrides();
            std::unique_ptr<Output> output;
            int generation = -1;
            while (running) {
                auto state = bridge->pollState(generation);
                auto release = [&](ANativeWindow* win) { bridge->releaseWindow(win); };
                std::unique_ptr<ANativeWindow, decltype(release)> window(state.window, release);
                if (!state.fatalError.empty()) throw std::runtime_error(state.fatalError);
                if (state.modeSnapshotFailed) throw std::runtime_error(state.modeSnapshotError);
                if (!state.hasSurface || !state.activityResumed || state.activityStopping ||
                    state.activityDestroyed) {
                    output.reset();
                    generation = -1;
                    mode = {};
                    clear();
                    stats.outputStatus = OutputStatus::WAITING_SURFACE;
                } else if (state.generation != generation) {
                    if (!window) throw std::runtime_error("Missing CV10 window");
                    output.reset();
                    output = std::make_unique<Output>(*devices);
                    output->init(state);
                    generation = state.generation;
                    mode = {state.modeId, state.modeWidth, state.modeHeight, state.refreshHz, generation};
                    if (!mode.valid()) throw std::runtime_error("Invalid CV10 mode");
                    stats.bridgeGeneration = generation;
                    stats.surfaceGen = generation;
                    stats.surfaceWidth = state.width;
                    stats.surfaceHeight = state.height;
                    stats.refreshHz = state.refreshHz;
                    stats.outputStatus = OutputStatus::READY;
                }
                if (!output || !frame.frameIndex) {
                    cv.wait_for(lock, std::chrono::milliseconds(10));
                    continue;
                }
                if (frame.bridgeGeneration != generation) {
                    ++stats.droppedNoOutputFrames;
                    clear();
                    continue;
                }
                auto start = std::chrono::steady_clock::now();
                auto result = output->present(frame, debug, generation);
                if (result == VK_ERROR_OUT_OF_DATE_KHR || result == VK_ERROR_SURFACE_LOST_KHR ||
                    result == VK_SUBOPTIMAL_KHR) {
                    PX_LOGW("[VK] CV10 surface changed: %d", result);
                    output.reset();
                    generation = -1;
                    stats.outputStatus = OutputStatus::WAITING_SURFACE;
                    clear();
                    continue;
                }
                if (result == VK_TIMEOUT) {
                    ++stats.swapFailCount;
                    PX_LOGW("[VK] CV10 acquire timed out");
                } else {
                    VK_CALL(result);
                    ++stats.swapOkCount;
                }
                stats.lastSwapDurationUs = std::chrono::duration_cast<std::chrono::microseconds>(
                                               std::chrono::steady_clock::now() - start)
                                               .count();
                auto period = std::chrono::nanoseconds(frame.predictedDisplayPeriod);
                if (!frame.layerCount) clear();
                cv.wait_until(lock, start + period, [this] { return !running; });
            }
        } catch (const std::exception& e) {
            fail(e);
        }
        clear();
    }

public:
    explicit Backend(const XrGraphicsBindingVulkanKHR& b) : devices(std::make_shared<Devices>(b)) {}
    ~Backend() override { shutdown(); }
    bool initialize(IDisplayBridge* b) override {
        bridge = b;
        try {
            devices->init();
            running = true;
            worker = std::thread(&Backend::loop, this);
            return true;
        } catch (const std::exception& e) {
            fail(e);
            return false;
        }
    }
    void shutdown() override {
        {
            std::lock_guard<std::mutex> lock(mu);
            running = false;
            cv.notify_all();
        }
        if (worker.joinable()) worker.join();
    }
    const std::vector<int64_t>& formats() const override { return devices->formats; }
    XrResult allocate(PulsarSwapchain& sc) override {
        if (std::find(formats().begin(), formats().end(), sc.format) == formats().end())
            return XR_ERROR_SWAPCHAIN_FORMAT_UNSUPPORTED;
        constexpr auto allowed = XR_SWAPCHAIN_USAGE_SAMPLED_BIT | XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT |
                                 XR_SWAPCHAIN_USAGE_TRANSFER_SRC_BIT | XR_SWAPCHAIN_USAGE_TRANSFER_DST_BIT |
                                 XR_SWAPCHAIN_USAGE_MUTABLE_FORMAT_BIT;
        if (sc.mipCount != 1 || (sc.usageFlags & ~allowed)) return XR_ERROR_FEATURE_UNSUPPORTED;
        try {
            for (auto& slot : sc.images) {
                slot.vk = std::make_shared<VulkanImage>();
                slot.vk->init(devices, sc);
            }
            return XR_SUCCESS;
        } catch (const std::exception& e) {
            PX_LOGE("[VK] %s", e.what());
            return XR_ERROR_RUNTIME_FAILURE;
        }
    }
    XrResult acquire(PulsarSwapchain& sc, uint32_t index) override {
        std::lock_guard<std::mutex> lock(mu);
        if (!running) return XR_ERROR_RUNTIME_FAILURE;
        try {
            if (contains(sc.syncState, index)) clear();
            auto& img = *sc.images[index].vk;
            if (img.first) {
                img.app.submit(0);
                img.first = false;
            } else
                img.comp.handOff(img.app);
            return XR_SUCCESS;
        } catch (const std::exception& e) {
            fail(e);
            return XR_ERROR_RUNTIME_FAILURE;
        }
    }
    XrResult wait(PulsarSwapchain& sc, uint32_t index, XrDuration timeout) override {
        if (timeout < 0) return XR_ERROR_VALIDATION_FAILURE;
        // Wait for the ownership transfer submitted in acquire. This call must
        // never enqueue work on the application queue.
        auto& app = sc.images[index].vk->app;
        auto result =
            vkWaitForFences(app.q->device, 1, &app.done, VK_TRUE,
                            timeout == XR_INFINITE_DURATION ? UINT64_MAX : static_cast<uint64_t>(timeout));
        if (result == VK_TIMEOUT) return XR_TIMEOUT_EXPIRED;
        if (result != VK_SUCCESS) {
            std::lock_guard<std::mutex> lock(mu);
            fail(std::runtime_error("Vulkan acquire fence " + std::to_string(result)));
            return XR_ERROR_RUNTIME_FAILURE;
        }
        app.pending = false;
        return XR_SUCCESS;
    }
    XrResult release(PulsarSwapchain& sc, uint32_t index) override {
        std::lock_guard<std::mutex> lock(mu);
        if (!running) return XR_ERROR_RUNTIME_FAILURE;
        try {
            auto& img = *sc.images[index].vk;
            img.app.handOff(img.comp);
            return XR_SUCCESS;
        } catch (const std::exception& e) {
            fail(e);
            return XR_ERROR_RUNTIME_FAILURE;
        }
    }
    void submitFrame(const CompositorFrameSubmit& next) override {
        std::lock_guard<std::mutex> lock(mu);
        clear();
        frame = next;
        if (!running || stats.outputStatus != OutputStatus::READY) {
            ++stats.droppedNoOutputFrames;
            clear();
            return;
        }
        ++stats.submittedFrames;
        if (!next.layerCount) ++stats.emptyFrames;
        if (next.hasStereoLayer) ++stats.stereoFrames;
        for (int i = 0; i < kMaxFrameImages; i++) {
            auto& img = frame.image(i);
            if (img.syncState) img.syncState->displayedIndex.store(img.imageIndex);
        }
        cv.notify_one();
    }
    void stopReprojection() override {
        std::lock_guard<std::mutex> lock(mu);
        clear();
    }
    void onSwapchainDestroying(const std::shared_ptr<SwapchainSyncState>& sync) override {
        std::lock_guard<std::mutex> lock(mu);
        if (contains(sync)) clear();
    }
    OutputStatus getOutputStatus(std::string* error) const override {
        std::lock_guard<std::mutex> lock(mu);
        if (error) *error = stats.firstError;
        return stats.outputStatus;
    }
    CompositorStats getStats() const override {
        std::lock_guard<std::mutex> lock(mu);
        return stats;
    }
    float getRefreshHz() const override {
        std::lock_guard<std::mutex> lock(mu);
        return mode.refreshHz;
    }
    DisplayModeSnapshot getObservedDisplayMode() const override {
        std::lock_guard<std::mutex> lock(mu);
        return mode;
    }
};
} // namespace
std::unique_ptr<VulkanCompositor> CreateVulkanCompositor(const XrGraphicsBindingVulkanKHR& binding) {
    return std::make_unique<Backend>(binding);
}
} // namespace pulsar_xr
