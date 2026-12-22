# PULSAR · 头显与双手柄追踪

## 项目背景

让华为 VR Glass CV10 和 Par-CG012 6DoF 套件在非华为 Android 设备上工作，首先要解决一个问题：用户转头、走动或挥动手柄时，应用怎样知道头显和两只手柄的位置与朝向？

PULSAR 在 Android ARM64 设备上读取套件传感器，计算并发布姿态。[PULSAR Home](../PULSAR-Home/) 和 [PULSAR OpenXR](../PULSAR-OpenXR/) 都可以接收这些数据。

## 已实现功能

- 通过 USB 读取 HID 惯性数据和 UVC 双目图像，按设备时间对齐采样。
- 读取设备标定数据，接入原厂 SLAM 模块，跟踪头显的位置和朝向。
- 结合双目光学观测与惯性数据，分别跟踪左右手柄。
- 可单独构建裸手调试版，基于同一组 A 帧和头姿，在双眼灰度图上叠加每手 21 个关节点。仅完成合成图和模拟器验证。
- 通过本机 PLSR 协议向其他应用发送头显、手柄姿态及按键状态。
- 支持在设备上倒计时采集、记录追踪过程和离线回放，便于复现动作中的异常。

## 未来规划

- 减少快速转头时静止手柄在视野中的抖动。
- 改善手柄被遮挡后重新进入视野时的位置跳变。
- 对比急停、侧放和双手交叉时的追踪表现，验证缩短延迟对稳定性的影响。

## 构建依赖

构建脚本需要本地提供原厂 SDK Server 3.5.0.82 安装包和标定模板。仓库不分发原厂动态库、模型或设备采集数据。

### 裸手预览调试版

沿用常规构建环境，额外设置 `ORT_AAR` 指向 Maven Central 的 `com.microsoft.onnxruntime:onnxruntime-android:1.23.2` AAR。执行 `bash build.sh bare` 生成 `build/PULSAR-bare.apk`。常规 `bash build.sh` 不引入这两份原生库。两个版本使用同一包名，不能并排安装。

预览读取本应用外部文件目录中的同套 `helmet.bin`、`optical.bin` 和两份 Mercury 模型 `grayscale_detection_160x160.onnx`、`grayscale_keypoint_jan18.onnx`。模型单独提供，启动时校验 SHA-256。通过屏幕确认后处理 225 个 A 帧，显示双眼骨骼、头姿状态和推理耗时。L、R 表示模型通道，真实手别和持续跟踪尚未验证。此入口不触发 Home 播放操作。
