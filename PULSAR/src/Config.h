// .82 VrConfiguration prefix through the last controller parameter byte.
// R ba748, ba7dc, ba8b0, ba904, ba918, baa6c.
#include <string.h>
#include <stdint.h>
#define CONFIG_END 0x27e0
typedef struct {
    unsigned char bytes[CONFIG_END];
    int index, configured, unexpected, requested;
} Context;

static int configValue(void *opaque, const char *key, size_t size, void *dst) {
    static const struct {const char *key; size_t start, length;} fields[] = {
        {"HSDK_CONFIG_MANAGER_IMPL_GET_SLAM_PARAMS", 8, 0x840},
        {"HSDK_CONFIG_MANAGER_IMPL_GET_VR_6_DOF_HANDLER_CONFIG", 0x850, 0x1c38},
        {"HSDK_CONFIG_MANAGER_IMPL_GET_VR_3_DOF_HANDLER_CONFIG", 0x2488, 0x358}
    };
    Context *ctx=opaque;
    if (!ctx->configured || !key || !dst) return -1;
    if (!strcmp(key, "HSDK_CONFIG_MANAGER_IMPL_GET_CHECK_VALID")) {
        if (size!=1) return -1;
        memcpy(dst,ctx->bytes+0x848,1);
        return 1;
    }
    // .82 R ba6a0 -> ba6f4. Acknowledge an empty bias without writing dst.
    if (ctx->index==0 && size==1024 && !strcmp(key,"HSDK_CONFIG_MANAGER_IMPL_GET_SLAM_BIAS_INFO"))
        return 0;
    int i=ctx->index;
    if (i<0 || i>=3 || strcmp(key,fields[i].key) || size!=fields[i].length) return -1;
    memcpy(dst,ctx->bytes+fields[i].start,size);
    __atomic_store_n(&ctx->requested,1,__ATOMIC_RELAXED);
    return (int)size;
}
