#pragma once

#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
#include <android/log.h>
#define PX_LOG_TAG "PulsarOpenXR"
#define PX_LOGI(...) __android_log_print(ANDROID_LOG_INFO, PX_LOG_TAG, __VA_ARGS__)
#define PX_LOGW(...) __android_log_print(ANDROID_LOG_WARN, PX_LOG_TAG, __VA_ARGS__)
#define PX_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, PX_LOG_TAG, __VA_ARGS__)
#else
#include <cstdio>
#define PX_LOGI(...) do { std::fprintf(stderr, "[I/PulsarOpenXR] "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define PX_LOGW(...) do { std::fprintf(stderr, "[W/PulsarOpenXR] "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define PX_LOGE(...) do { std::fprintf(stderr, "[E/PulsarOpenXR] "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif
