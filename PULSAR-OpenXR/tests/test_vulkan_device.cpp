// Device-side Vulkan test. Replace the CV10 window with a CPU-readable Android
// Surface and sample both eyes after the production compositor has presented.
#include <media/NdkImageReader.h>
#include "vulkan_backend.cpp"
namespace pulsar_xr {
static std::atomic<bool> turn{false};
class FixedPose final : public ITrackingProvider {
    TrackingSample sample(int64_t) const override {
        TrackingSample t{};
        t.headLive = true;
        if (turn.load()) t.headPose.orientation = QuatFromYawDeg(180);
        return t;
    }
    bool tryHomeRecenter(int64_t, int64_t, XrPosef&) override { return false; }
};
ITrackingProvider* AndroidTrackingProvider() {
    static FixedPose pose;
    return &pose;
}
} // namespace pulsar_xr
using namespace pulsar_xr;
static void media(media_status_t code) {
    if (code != AMEDIA_OK) throw std::runtime_error("ImageReader status " + std::to_string(code));
}
static void paint(Devices& dev, VulkanImage& image, bool flip, unsigned layers) {
    auto& app = dev.app;
    VkCommandBuffer cmd{};
    VkCommandBufferAllocateInfo ai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, nullptr, image.app.pool,
                                   VK_COMMAND_BUFFER_LEVEL_PRIMARY, 1};
    VK_CALL(vkAllocateCommandBuffers(app.device, &ai, &cmd));
    VkCommandBufferBeginInfo begin{};
    begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    VK_CALL(vkBeginCommandBuffer(cmd, &begin));
    VkImageMemoryBarrier b{};
    b.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    b.image = clientImage(image);
    b.oldLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
    b.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    b.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
    b.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, layers};
    auto barrier = [&] {
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0,
                             0, nullptr, 0, nullptr, 1, &b);
    };
    barrier();
    for (unsigned i = 0; i < layers; i++) {
        VkClearColorValue color{};
        color.float32[i ^ flip] = 1;
        color.float32[3] = 1;
        VkImageSubresourceRange r{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, i, 1};
        vkCmdClearColorImage(cmd, b.image, b.newLayout, &color, 1, &r);
    }
    std::swap(b.oldLayout, b.newLayout);
    std::swap(b.srcAccessMask, b.dstAccessMask);
    barrier();
    VK_CALL(vkEndCommandBuffer(cmd));
    VkSubmitInfo submit{};
    submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &cmd;
    VK_CALL(vkQueueSubmit(app.queue, 1, &submit, nullptr));
}
static void verify(AImageReader* reader, bool flip, bool panel = false) {
    AImage* raw = nullptr;
    media(AImageReader_acquireNextImage(reader, &raw));
    std::unique_ptr<AImage, decltype(&AImage_delete)> img(raw, AImage_delete);
    int stride = 0, length = 0;
    uint8_t* data = nullptr;
    media(AImage_getPlaneRowStride(raw, 0, &stride));
    media(AImage_getPlaneData(raw, 0, &data, &length));
    for (int i = 0; i < 2; i++) {
        int offset = 32 * stride + (32 + 64 * i) * 4;
        if (offset + 4 > length) throw std::runtime_error("Short output");
        auto pixel = data + offset;
        printf("eye %d RGBA=%d,%d,%d,%d\n", i, pixel[0], pixel[1], pixel[2], pixel[3]);
        int expected = panel ? 1 : (i ^ flip);
        if (pixel[expected] < 250 || pixel[1 ^ expected] > 5 || pixel[2] > 5)
            throw std::runtime_error("Incorrect eye sample");
    }
}
static void exercise(const std::shared_ptr<Devices>& dev) {
    dev->init();
    AImageReader* raw = nullptr;
    media(AImageReader_new(128, 64, AIMAGE_FORMAT_RGBA_8888, 3, &raw));
    std::unique_ptr<AImageReader, decltype(&AImageReader_delete)> reader(raw, AImageReader_delete);
    DisplayState state;
    state.width = 128;
    state.height = 64;
    media(AImageReader_getWindow(raw, &state.window));
    Output output(*dev);
    output.init(state);
    for (auto format : dev->formats)
        for (unsigned layers : {1u, 2u}) {
            PulsarSwapchain sc;
            sc.format = format;
            sc.width = sc.height = 64;
            sc.arraySize = layers;
            sc.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_TRANSFER_DST_BIT;
            std::vector<std::shared_ptr<VulkanImage>> sources(2 / layers);
            for (auto& img : sources) {
                img = std::make_shared<VulkanImage>();
                img->init(dev, sc);
            }
            CompositorFrameSubmit frame;
            frame.hasStereoLayer = true;
            frame.layerCount = 1;
            frame.predictedDisplayPeriod = 16666667;
            for (int i = 0; i < 2; i++) {
                auto& eye = frame.eyes[i];
                eye.vk = sources[i / layers];
                eye.format = format;
                eye.arrayLayer = layers == 2 ? i : -1;
                eye.rectW = eye.rectH = eye.texW = eye.texH = 64;
                eye.fov = {-0.85f, 0.85f, 0.85f, -0.85f};
            }
            for (int i = 0; i < 2; i++) {
                for (unsigned j = 0; j < sources.size(); j++) {
                    auto& img = sources[j];
                    if (i == 0)
                        img->app.submit(0);
                    else
                        img->comp.handOff(img->app);
                    img->app.wait();
                    paint(*dev, *img, i ^ j, layers);
                    img->app.handOff(img->comp);
                }
                VK_CALL(output.present(frame, {}, 0));
                verify(raw, i);
            }
            // Green left image over the right eye only. Linear and curved panels
            // should cover the centre. Draw projection last to verify ordering.
            frame.layerCount = 2;
            auto& panel = frame.panels[0];
            panel.image = frame.eyes[0];
            panel.visibility = XR_EYE_VISIBILITY_RIGHT;
            panel.size = {1, 1};
            for (auto& pose : panel.eyeInQuad) {
                pose = PoseIdentity();
                pose.position.z = 1;
            }
            VK_CALL(output.present(frame, {}, 0));
            verify(raw, true, true);
            panel.centralAngle = 1;
            panel.radius = 1;
            for (auto& pose : panel.eyeInQuad)
                pose.position.z = 0;
            VK_CALL(output.present(frame, {}, 0));
            verify(raw, true, true);
            frame.projectionIndex = 1;
            VK_CALL(output.present(frame, {}, 0));
            verify(raw, true);
            printf("PASS format=%lld layers=%u stereo + reacquire + quad + cylinder + ordering\n",
                   (long long)format, layers);
        }
}
class ReaderBridge final : public IDisplayBridge {
public:
    ANativeWindow* window{};
    bool attach() override { return true; }
    bool startTracking() override { return true; }
    void detach() override {}
    DisplayState pollState(int known) override {
        DisplayState state;
        state.generation = 1;
        state.modeId = 1;
        state.refreshHz = 60;
        state.hasSurface = true;
        state.width = state.modeWidth = 128;
        state.height = state.modeHeight = 64;
        if (known != 1) {
            ANativeWindow_acquire(window);
            state.window = window;
        }
        return state;
    }
    void releaseWindow(ANativeWindow* w) override { ANativeWindow_release(w); }
    DebugOverrides readDebugOverrides() const override { return {}; }
    std::string probeClientEnvironment() override { return "ImageReader"; }
};
static void asynchronous(Devices& dev) {
    AImageReader* raw = nullptr;
    media(AImageReader_new(128, 64, AIMAGE_FORMAT_RGBA_8888, 4, &raw));
    std::unique_ptr<AImageReader, decltype(&AImageReader_delete)> reader(raw, AImageReader_delete);
    ReaderBridge bridge;
    media(AImageReader_getWindow(raw, &bridge.window));
    auto backend = CreateVulkanCompositor(dev.binding);
    if (!backend->initialize(&bridge)) throw std::runtime_error("Initialization failed");
    auto until = std::chrono::steady_clock::now() + std::chrono::seconds(3);
    while (backend->getOutputStatus() == OutputStatus::WAITING_SURFACE &&
           std::chrono::steady_clock::now() < until)
        usleep(1000);
    if (backend->getOutputStatus() != OutputStatus::READY) throw std::runtime_error("Output not ready");
    PulsarSwapchain sc;
    sc.format = VK_FORMAT_R8G8B8A8_UNORM;
    sc.width = sc.height = 64;
    sc.arraySize = 2;
    sc.images.resize(3);
    sc.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_TRANSFER_DST_BIT;
    if (backend->allocate(sc) != XR_SUCCESS || backend->acquire(sc, 0) != XR_SUCCESS ||
        backend->wait(sc, 0, XR_INFINITE_DURATION) != XR_SUCCESS)
        throw std::runtime_error("Acquire failed");
    paint(dev, *sc.images[0].vk, false, 2);
    if (backend->release(sc, 0) != XR_SUCCESS) throw std::runtime_error("Release failed");
    CompositorFrameSubmit frame;
    frame.frameIndex = 1;
    frame.bridgeGeneration = 1;
    frame.headLive = true;
    frame.trackingEpoch = 1;
    frame.hasStereoLayer = true;
    frame.layerCount = 1;
    frame.predictedDisplayPeriod = 16666667;
    auto& slot = sc.syncState->slots[0];
    slot.inUseByCompositor = true;
    slot.pendingRefs = 2;
    for (int i = 0; i < 2; i++) {
        auto& eye = frame.eyes[i];
        eye.vk = sc.images[0].vk;
        eye.syncState = sc.syncState;
        eye.format = sc.format;
        eye.arrayLayer = i;
        eye.rectW = eye.rectH = eye.texW = eye.texH = 64;
        eye.fov = {-0.85f, 0.85f, 0.85f, -0.85f};
    }
    backend->submitFrame(frame);
    for (int i = 0; i < 4; i++) {
        if (i == 1) turn.store(true);
        while (backend->getStats().swapOkCount <= uint64_t(i) && std::chrono::steady_clock::now() < until)
            usleep(1000);
        AImage* sample = nullptr;
        media(AImageReader_acquireNextImage(raw, &sample));
        std::unique_ptr<AImage, decltype(&AImage_delete)> img(sample, AImage_delete);
        int stride = 0, n = 0;
        uint8_t* data = nullptr;
        media(AImage_getPlaneRowStride(sample, 0, &stride));
        media(AImage_getPlaneData(sample, 0, &data, &n));
        int pos = 32 * stride + 32 * 4;
        if (pos + 3 >= n || (!i && data[pos] < 250) || (i == 3 && data[pos] != 0))
            throw std::runtime_error("Unexpected warped image");
    }
    backend->onSwapchainDestroying(sc.syncState);
    backend->shutdown();
    if (slot.inUseByCompositor || slot.pendingRefs || backend->getStats().swapFailCount)
        throw std::runtime_error("Reprojection release failed");
    puts("PASS asynchronous reprojection, pose change, slot release and shutdown");
}
int main() {
    setbuf(stdout, nullptr);
    VkInstance instance{};
    VkDevice deviceHandle{};
    int result = 0;
    try {
        VkApplicationInfo app{};
        app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
        app.apiVersion = VK_API_VERSION_1_1;
        VkInstanceCreateInfo ci{};
        ci.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
        ci.pApplicationInfo = &app;
        ci.enabledExtensionCount = std::size(instanceExtensions);
        ci.ppEnabledExtensionNames = instanceExtensions;
        VK_CALL(vkCreateInstance(&ci, nullptr, &instance));
        uint32_t n = 0;
        VK_CALL(vkEnumeratePhysicalDevices(instance, &n, nullptr));
        if (n != 1) throw std::runtime_error("Test needs a single GPU");
        VkPhysicalDevice gpu{};
        VK_CALL(vkEnumeratePhysicalDevices(instance, &n, &gpu));
        VkPhysicalDeviceProperties props{};
        vkGetPhysicalDeviceProperties(gpu, &props);
        printf("Vulkan GPU %s\n", props.deviceName);
        vkGetPhysicalDeviceQueueFamilyProperties(gpu, &n, nullptr);
        std::vector<VkQueueFamilyProperties> queues(n);
        vkGetPhysicalDeviceQueueFamilyProperties(gpu, &n, queues.data());
        uint32_t f = 0;
        while (f < n && !(queues[f].queueFlags & VK_QUEUE_GRAPHICS_BIT))
            ++f;
        if (f == n) throw std::runtime_error("Missing graphics queue");
        float priority = 1;
        VkDeviceQueueCreateInfo q{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, nullptr, 0, f, 1, &priority};
        VkDeviceCreateInfo dc{};
        dc.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        dc.queueCreateInfoCount = 1;
        dc.pQueueCreateInfos = &q;
        dc.enabledExtensionCount = std::size(deviceExtensions);
        dc.ppEnabledExtensionNames = deviceExtensions;
        VK_CALL(vkCreateDevice(gpu, &dc, nullptr, &deviceHandle));
        XrGraphicsBindingVulkanKHR b{
            XR_TYPE_GRAPHICS_BINDING_VULKAN_KHR, nullptr, instance, gpu, deviceHandle, f, 0};
        auto dev = std::make_shared<Devices>(b);
        exercise(dev);
        asynchronous(*dev);
    } catch (const std::exception& e) {
        fprintf(stderr, "FAIL %s\n", e.what());
        result = 1;
    }
    if (deviceHandle) vkDestroyDevice(deviceHandle, nullptr);
    if (instance) vkDestroyInstance(instance, nullptr);
    return result;
}
