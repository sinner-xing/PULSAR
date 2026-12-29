// Included in runtime_core.cpp next to the GLES graphics requirements entry point.
static XrResult vkRequirements(XrInstance instance, XrSystemId system, XrGraphicsRequirementsVulkanKHR* req,
                               bool v2) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (system != kSystemIdHmd) return XR_ERROR_SYSTEM_INVALID;
    if (!(v2 ? inst->vk2 : inst->vk1)) return XR_ERROR_FUNCTION_UNSUPPORTED;
    if (!req || req->type != XR_TYPE_GRAPHICS_REQUIREMENTS_VULKAN_KHR) return XR_ERROR_VALIDATION_FAILURE;
    req->minApiVersionSupported = XR_MAKE_VERSION(1, 1, 0);
    req->maxApiVersionSupported = XR_MAKE_VERSION(1, 3, 0);
    inst->vkRequirementsQueried = true;
    return XR_SUCCESS;
}
XRAPI_ATTR XrResult XRAPI_CALL px_xrGetVulkanGraphicsRequirementsKHR(XrInstance i, XrSystemId s,
                                                                     XrGraphicsRequirementsVulkanKHR* r) {
    return vkRequirements(i, s, r, false);
}
XRAPI_ATTR XrResult XRAPI_CALL px_xrGetVulkanGraphicsRequirements2KHR(XrInstance i, XrSystemId s,
                                                                      XrGraphicsRequirementsVulkanKHR* r) {
    return vkRequirements(i, s, r, true);
}

template <size_t N>
static XrResult vkExtensions(XrInstance i, XrSystemId s, uint32_t capacity, uint32_t* count, char* buffer,
                             const char* const (&names)[N]) {
    auto* inst = castHandle<PulsarInstance>(i, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (s != kSystemIdHmd) return XR_ERROR_SYSTEM_INVALID;
    if (!inst->vk1) return XR_ERROR_FUNCTION_UNSUPPORTED;
    if (!count || (capacity && !buffer)) return XR_ERROR_VALIDATION_FAILURE;
    std::string list;
    for (auto name : names) {
        if (!list.empty()) list += ' ';
        list += name;
    }
    *count = list.size() + 1;
    if (!capacity) return XR_SUCCESS;
    if (capacity < *count) return XR_ERROR_SIZE_INSUFFICIENT;
    std::memcpy(buffer, list.c_str(), *count);
    return XR_SUCCESS;
}
XRAPI_ATTR XrResult XRAPI_CALL px_xrGetVulkanInstanceExtensionsKHR(XrInstance i, XrSystemId s, uint32_t n,
                                                                   uint32_t* count, char* buf) {
    return vkExtensions(i, s, n, count, buf, instanceExtensions);
}
XRAPI_ATTR XrResult XRAPI_CALL px_xrGetVulkanDeviceExtensionsKHR(XrInstance i, XrSystemId s, uint32_t n,
                                                                 uint32_t* count, char* buf) {
    return vkExtensions(i, s, n, count, buf, deviceExtensions);
}

static XrResult vkPhysical(XrInstance i, XrSystemId s, VkInstance v, VkPhysicalDevice* out, bool v2) {
    auto* inst = castHandle<PulsarInstance>(i, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (s != kSystemIdHmd) return XR_ERROR_SYSTEM_INVALID;
    if (!(v2 ? inst->vk2 : inst->vk1)) return XR_ERROR_FUNCTION_UNSUPPORTED;
    if (!out || !v) return XR_ERROR_VALIDATION_FAILURE;
    *out = VK_NULL_HANDLE;
    if (v2 && v != inst->createdInstance) return XR_ERROR_GRAPHICS_DEVICE_INVALID;
    uint32_t n = 0;
    if (vkEnumeratePhysicalDevices(v, &n, nullptr) != VK_SUCCESS || !n)
        return XR_ERROR_GRAPHICS_DEVICE_INVALID;
    std::vector<VkPhysicalDevice> devices(n);
    if (vkEnumeratePhysicalDevices(v, &n, devices.data()) != VK_SUCCESS) return XR_ERROR_RUNTIME_FAILURE;
    for (auto gpu : devices) {
        VkPhysicalDeviceProperties p{};
        vkGetPhysicalDeviceProperties(gpu, &p);
        if (p.apiVersion < VK_API_VERSION_1_1) continue;
        uint32_t num = 0;
        if (vkEnumerateDeviceExtensionProperties(gpu, nullptr, &num, nullptr) != VK_SUCCESS)
            return XR_ERROR_RUNTIME_FAILURE;
        std::vector<VkExtensionProperties> exts(num);
        if (vkEnumerateDeviceExtensionProperties(gpu, nullptr, &num, exts.data()) != VK_SUCCESS)
            return XR_ERROR_RUNTIME_FAILURE;
        auto supported = [&](const char* name) {
            return std::any_of(exts.begin(), exts.end(),
                               [&](auto& e) { return !strcmp(name, e.extensionName); });
        };
        if (!supported(VK_KHR_SWAPCHAIN_EXTENSION_NAME) ||
            !std::all_of(std::begin(deviceExtensions), std::end(deviceExtensions), supported))
            continue;
        *out = gpu;
        inst->vkInstance = v;
        inst->physical = gpu;
        PX_LOGI("[VK] selected GPU %s", p.deviceName);
        return XR_SUCCESS;
    }
    return XR_ERROR_GRAPHICS_DEVICE_INVALID;
}
XRAPI_ATTR XrResult XRAPI_CALL px_xrGetVulkanGraphicsDeviceKHR(XrInstance i, XrSystemId s, VkInstance v,
                                                               VkPhysicalDevice* out) {
    return vkPhysical(i, s, v, out, false);
}
XRAPI_ATTR XrResult XRAPI_CALL px_xrGetVulkanGraphicsDevice2KHR(XrInstance i,
                                                                const XrVulkanGraphicsDeviceGetInfoKHR* info,
                                                                VkPhysicalDevice* out) {
    if (!info || info->type != XR_TYPE_VULKAN_GRAPHICS_DEVICE_GET_INFO_KHR)
        return XR_ERROR_VALIDATION_FAILURE;
    return vkPhysical(i, info->systemId, info->vulkanInstance, out, true);
}

template <class T, size_t N>
static void includeExtensions(T& ci, const char* const (&required)[N], std::vector<const char*>& names) {
    for (uint32_t j = 0; j < ci.enabledExtensionCount; j++)
        names.push_back(ci.ppEnabledExtensionNames[j]);
    for (auto name : required) {
        if (std::none_of(names.begin(), names.end(), [&](auto x) { return !strcmp(name, x); }))
            names.push_back(name);
    }
    ci.enabledExtensionCount = names.size();
    ci.ppEnabledExtensionNames = names.data();
}
XRAPI_ATTR XrResult XRAPI_CALL px_xrCreateVulkanInstanceKHR(XrInstance i,
                                                            const XrVulkanInstanceCreateInfoKHR* info,
                                                            VkInstance* out, VkResult* result) {
    auto* inst = castHandle<PulsarInstance>(i, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (!inst->vk2) return XR_ERROR_FUNCTION_UNSUPPORTED;
    if (!info || info->type != XR_TYPE_VULKAN_INSTANCE_CREATE_INFO_KHR || info->createFlags ||
        !info->pfnGetInstanceProcAddr || !info->vulkanCreateInfo || !out || !result)
        return XR_ERROR_VALIDATION_FAILURE;
    if (info->systemId != kSystemIdHmd) return XR_ERROR_SYSTEM_INVALID;
    auto create =
        reinterpret_cast<PFN_vkCreateInstance>(info->pfnGetInstanceProcAddr(nullptr, "vkCreateInstance"));
    if (!create) return XR_ERROR_INITIALIZATION_FAILED;
    auto ci = *info->vulkanCreateInfo;
    std::vector<const char*> names;
    includeExtensions(ci, instanceExtensions, names);
    *out = VK_NULL_HANDLE;
    *result = create(&ci, info->vulkanAllocator, out);
    if (*result == VK_SUCCESS) inst->createdInstance = *out;
    return XR_SUCCESS;
}
XRAPI_ATTR XrResult XRAPI_CALL px_xrCreateVulkanDeviceKHR(XrInstance i,
                                                          const XrVulkanDeviceCreateInfoKHR* info,
                                                          VkDevice* out, VkResult* result) {
    auto* inst = castHandle<PulsarInstance>(i, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (!inst->vk2) return XR_ERROR_FUNCTION_UNSUPPORTED;
    if (!info || info->type != XR_TYPE_VULKAN_DEVICE_CREATE_INFO_KHR || info->createFlags ||
        !info->pfnGetInstanceProcAddr || !info->vulkanCreateInfo || !out || !result)
        return XR_ERROR_VALIDATION_FAILURE;
    if (info->systemId != kSystemIdHmd) return XR_ERROR_SYSTEM_INVALID;
    if (!inst->physical || info->vulkanPhysicalDevice != inst->physical ||
        inst->vkInstance != inst->createdInstance)
        return XR_ERROR_GRAPHICS_DEVICE_INVALID;
    auto create = reinterpret_cast<PFN_vkCreateDevice>(
        info->pfnGetInstanceProcAddr(inst->vkInstance, "vkCreateDevice"));
    if (!create) return XR_ERROR_INITIALIZATION_FAILED;
    auto ci = *info->vulkanCreateInfo;
    std::vector<const char*> names;
    includeExtensions(ci, deviceExtensions, names);
    *out = VK_NULL_HANDLE;
    *result = create(inst->physical, &ci, info->vulkanAllocator, out);
    if (*result == VK_SUCCESS) inst->createdDevice = *out;
    return XR_SUCCESS;
}
