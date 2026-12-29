// Exercise the runtime entry points with a deterministic Vulkan loader and queue.
#include <cassert>
#include "runtime_core.cpp"

using namespace pulsar_xr;
static const auto vkInstanceHandle = reinterpret_cast<VkInstance>(1);
static const auto gpu = reinterpret_cast<VkPhysicalDevice>(2);
static const auto device = reinterpret_cast<VkDevice>(3);
static bool rejectDevice = false;

VkResult vkEnumeratePhysicalDevices(VkInstance v, uint32_t* n, VkPhysicalDevice* out) {
    assert(v == vkInstanceHandle);
    *n = 1;
    if (out) *out = gpu;
    return VK_SUCCESS;
}
void vkGetPhysicalDeviceProperties(VkPhysicalDevice p, VkPhysicalDeviceProperties* props) {
    assert(p == gpu);
    props->apiVersion = VK_API_VERSION_1_1;
}
VkResult vkEnumerateDeviceExtensionProperties(VkPhysicalDevice p, const char*, uint32_t* count,
                                              VkExtensionProperties* props) {
    assert(p == gpu);
    *count = std::size(deviceExtensions) + 1;
    if (props) {
        for (auto name : deviceExtensions)
            std::strcpy((props++)->extensionName, name);
        std::strcpy(props->extensionName, VK_KHR_SWAPCHAIN_EXTENSION_NAME);
    }
    return VK_SUCCESS;
}
static VkResult makeInstance(const VkInstanceCreateInfo* ci, const VkAllocationCallbacks*, VkInstance* out) {
    assert(ci->enabledExtensionCount == 2 &&
           !strcmp(ci->ppEnabledExtensionNames[1], VK_KHR_ANDROID_SURFACE_EXTENSION_NAME));
    *out = vkInstanceHandle;
    return VK_SUCCESS;
}
static VkResult makeDevice(VkPhysicalDevice p, const VkDeviceCreateInfo* ci, const VkAllocationCallbacks*,
                           VkDevice* out) {
    assert(p == gpu && ci->enabledExtensionCount == std::size(deviceExtensions));
    if (rejectDevice) return VK_ERROR_FEATURE_NOT_PRESENT;
    *out = device;
    return VK_SUCCESS;
}
static PFN_vkVoidFunction lookup(VkInstance v, const char* name) {
    if (!strcmp(name, "vkCreateInstance")) {
        assert(!v);
        return reinterpret_cast<PFN_vkVoidFunction>(makeInstance);
    }
    assert(!strcmp(name, "vkCreateDevice") && v == vkInstanceHandle);
    return reinterpret_cast<PFN_vkVoidFunction>(makeDevice);
}
namespace pulsar_xr {
struct VulkanImage {
    VkImage handle;
};
VkImage clientImage(const VulkanImage& img) { return img.handle; }
} // namespace pulsar_xr
struct Mock : VulkanCompositor {
    bool timeout = true;
    bool initialize(IDisplayBridge*) override { return true; }
    void shutdown() override {}
    void submitFrame(const CompositorFrameSubmit&) override {}
    void onSwapchainDestroying(const std::shared_ptr<SwapchainSyncState>&) override {}
    OutputStatus getOutputStatus(std::string*) const override { return OutputStatus::READY; }
    CompositorStats getStats() const override { return {}; }
    float getRefreshHz() const override { return 90; }
    const std::vector<int64_t>& formats() const override {
        static std::vector<int64_t> values{VK_FORMAT_R8G8B8A8_UNORM};
        return values;
    }
    XrResult allocate(PulsarSwapchain& sc) override {
        for (auto& slot : sc.images) {
            slot.vk = std::make_shared<VulkanImage>();
            slot.vk->handle = reinterpret_cast<VkImage>(slot.vk.get());
        }
        return XR_SUCCESS;
    }
    XrResult acquire(PulsarSwapchain&, uint32_t) override { return XR_SUCCESS; }
    XrResult wait(PulsarSwapchain&, uint32_t, XrDuration) override {
        return timeout ? XR_TIMEOUT_EXPIRED : XR_SUCCESS;
    }
    XrResult release(PulsarSwapchain&, uint32_t) override { return XR_SUCCESS; }
};

int main() {
    uint32_t count = 0;
    assert(px_xrEnumerateInstanceExtensionProperties(nullptr, 0, &count, nullptr) == XR_SUCCESS &&
           count == 6);
    XrInstanceCreateInfo ci{};
    ci.type = XR_TYPE_INSTANCE_CREATE_INFO;
    ci.applicationInfo.apiVersion = XR_MAKE_VERSION(1, 0, 0);
    ci.enabledExtensionCount = 1;
    const char* name = XR_KHR_VULKAN_ENABLE_EXTENSION_NAME;
    ci.enabledExtensionNames = &name;
    XrInstance xr{};
    assert(px_xrCreateInstance(&ci, &xr) == XR_SUCCESS);
    PFN_xrVoidFunction fn{};
    assert(px_xrGetInstanceProcAddr(xr, "xrCreateVulkanDeviceKHR", &fn) == XR_ERROR_FUNCTION_UNSUPPORTED);
    assert(px_xrGetInstanceProcAddr(xr, "xrGetVulkanGraphicsDeviceKHR", &fn) == XR_SUCCESS && fn);
    assert(px_xrGetVulkanInstanceExtensionsKHR(xr, 1, 0, &count, nullptr) == XR_SUCCESS);
    std::vector<char> list(count);
    assert(px_xrGetVulkanInstanceExtensionsKHR(xr, 1, count - 1, &count, list.data()) ==
           XR_ERROR_SIZE_INSUFFICIENT);
    assert(px_xrGetVulkanInstanceExtensionsKHR(xr, 1, count, &count, list.data()) == XR_SUCCESS);
    assert(!strcmp(list.data(), "VK_KHR_surface VK_KHR_android_surface"));
    assert(px_xrGetVulkanDeviceExtensionsKHR(xr, 1, 0, &count, nullptr) == XR_SUCCESS && count > 1);
    VkPhysicalDevice physical{};
    assert(px_xrGetVulkanGraphicsDeviceKHR(xr, 1, vkInstanceHandle, &physical) == XR_SUCCESS &&
           physical == gpu);
    XrGraphicsRequirementsVulkanKHR req{};
    req.type = XR_TYPE_GRAPHICS_REQUIREMENTS_VULKAN_KHR;
    assert(px_xrGetVulkanGraphicsRequirementsKHR(xr, 1, &req) == XR_SUCCESS);
    assert(px_xrDestroyInstance(xr) == XR_SUCCESS);
    name = XR_KHR_VULKAN_ENABLE2_EXTENSION_NAME;
    assert(px_xrCreateInstance(&ci, &xr) == XR_SUCCESS);
    assert(px_xrGetInstanceProcAddr(xr, "xrCreateVulkanDeviceKHR", &fn) == XR_SUCCESS && fn);
    VkInstanceCreateInfo vi{};
    vi.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    vi.enabledExtensionCount = 1;
    vi.ppEnabledExtensionNames = instanceExtensions;
    XrVulkanInstanceCreateInfoKHR create{};
    create.type = XR_TYPE_VULKAN_INSTANCE_CREATE_INFO_KHR;
    create.systemId = 1;
    create.pfnGetInstanceProcAddr = lookup;
    create.vulkanCreateInfo = &vi;
    VkResult result{};
    VkInstance v{};
    assert(px_xrCreateVulkanInstanceKHR(xr, &create, &v, &result) == XR_SUCCESS && v == vkInstanceHandle &&
           vi.enabledExtensionCount == 1);
    XrVulkanGraphicsDeviceGetInfoKHR info{XR_TYPE_VULKAN_GRAPHICS_DEVICE_GET_INFO_KHR, nullptr, 1, v};
    assert(px_xrGetVulkanGraphicsDevice2KHR(xr, &info, &physical) == XR_SUCCESS && physical == gpu);
    VkDeviceCreateInfo di{};
    di.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    XrVulkanDeviceCreateInfoKHR dc{
        XR_TYPE_VULKAN_DEVICE_CREATE_INFO_KHR, nullptr, 1, 0, lookup, gpu, &di, nullptr};
    VkDevice d{};
    rejectDevice = true;
    assert(px_xrCreateVulkanDeviceKHR(xr, &dc, &d, &result) == XR_SUCCESS &&
           result == VK_ERROR_FEATURE_NOT_PRESENT && !d);
    rejectDevice = false;
    assert(px_xrCreateVulkanDeviceKHR(xr, &dc, &d, &result) == XR_SUCCESS && result == VK_SUCCESS &&
           d == device);
    XrGraphicsBindingVulkanKHR bind{XR_TYPE_GRAPHICS_BINDING_VULKAN_KHR, nullptr, v, nullptr, d, 0, 0};
    XrSessionCreateInfo sci{XR_TYPE_SESSION_CREATE_INFO, &bind, 0, 1};
    XrSession session{};
    assert(px_xrCreateSession(xr, &sci, &session) == XR_ERROR_GRAPHICS_REQUIREMENTS_CALL_MISSING);
    assert(px_xrGetVulkanGraphicsRequirements2KHR(xr, 1, &req) == XR_SUCCESS);
    assert(px_xrCreateSession(xr, &sci, &session) == XR_ERROR_GRAPHICS_DEVICE_INVALID);
    assert(px_xrDestroyInstance(xr) == XR_SUCCESS);

    PulsarSession s;
    Mock backend;
    s.vulkan = &backend;
    session = reinterpret_cast<XrSession>(&s);
    int64_t format = 0;
    assert(px_xrEnumerateSwapchainFormats(session, 1, &count, &format) == XR_SUCCESS &&
           format == VK_FORMAT_R8G8B8A8_UNORM);
    XrSwapchainCreateInfo sc{XR_TYPE_SWAPCHAIN_CREATE_INFO,
                             nullptr,
                             0,
                             XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT,
                             format,
                             1,
                             32,
                             32,
                             1,
                             2,
                             1};
    XrSwapchain chain{};
    assert(px_xrCreateSwapchain(session, &sc, &chain) == XR_SUCCESS);
    XrSwapchainImageVulkanKHR images[3]{};
    for (auto& img : images)
        img.type = XR_TYPE_SWAPCHAIN_IMAGE_VULKAN_KHR;
    assert(px_xrEnumerateSwapchainImages(
               chain, 3, &count, reinterpret_cast<XrSwapchainImageBaseHeader*>(images)) == XR_SUCCESS &&
           images[0].image && count == 3);
    uint32_t idx;
    XrSwapchainImageWaitInfo wait{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO, nullptr, 0};
    assert(px_xrAcquireSwapchainImage(chain, nullptr, &idx) == XR_SUCCESS);
    assert(px_xrWaitSwapchainImage(chain, &wait) == XR_TIMEOUT_EXPIRED);
    assert(px_xrReleaseSwapchainImage(chain, nullptr) == XR_ERROR_CALL_ORDER_INVALID);
    backend.timeout = false;
    assert(px_xrWaitSwapchainImage(chain, &wait) == XR_SUCCESS);
    assert(px_xrReleaseSwapchainImage(chain, nullptr) == XR_SUCCESS);
    assert(px_xrDestroySwapchain(chain) == XR_SUCCESS);
    puts("PASS Vulkan OpenXR entry points, device validation and swapchain lifecycle");
}
