# PULSAR Home · Android VR 空间桌面

## 项目背景

戴上华为 VR Glass 后，用户可以在眼前摆放手机应用、电影和电脑桌面。Home 负责把这些内容绘制到眼镜的双眼画面中，并把触控或手柄操作传递给对应的窗口。目标设备是支持外接显示的 Android ARM64 手机和平板。

## 已实现功能

- 识别 CV10 外屏，进行双眼渲染、镜片畸变和色差校正，支持调整瞳距。未连接眼镜时可在手机或平板上预览。
- 从应用墙启动手机应用，将手机画面投到空间窗口，调整窗口大小、距离、曲率和仰角。
- 播放本地 2D、左右或上下排列的立体视频，以及 VR180 和 VR360 视频，支持交换左右眼。
- 接收并硬件解码电脑端发送的 H.264 桌面视频，与手机窗口并排显示。电脑端需另行运行发送程序。
- 使用触控板移动射线，借助 Android 无障碍服务操作投屏应用。
- 支持 CV10 旋转追踪，也可接收 [PULSAR](../PULSAR/) 的头显与双手柄姿态，在空间中移动和指向窗口。

## FSR 1.0 画面锐度

在设置里调整「FSR 画面锐度」，或在眼镜设置抽屉切换关闭、35%、65%、100%。0% 关闭内容的 EASU 和 RCAS，保留缩小画面所需的抗锯齿。非零时，投屏、影院和 PC 画面放大用 EASU 重建边缘，RCAS 按滑杆强度锐化。VR180 和 VR360 按每眼可见区域处理。平面主屏按片源新帧、裁剪、分眼和目标尺寸更新放大纹理，双眼共享。高锐度也会增强压缩噪点。

平板整屏投屏按系统显示尺寸采集，Android 14 及以上选择单个应用时跟随该窗口尺寸，长边上限为 3200 像素。平面投屏按每眼裁剪后的尺寸判断是否需要放大。例如 Y700 的 3040×1904 桌面在默认窗口下需要缩小，直接对原画采样。红、绿、蓝三通道各自保留镜片色差校正，使用相同的三点抗锯齿采样。此时锐度滑杆控制 RCAS，调到 100% 也不会强制开启 EASU。

算法由 [AMD FSR 1.0](https://github.com/GPUOpen-Effects/FidelityFX-FSR/blob/master/ffx-fsr/ffx_fsr1.h) 移植到 GLES 3.0，[MIT 许可](jni/FSR-LICENSE.txt) 随 APK 打包。

## 观看已有立体片源

投屏和影院分别控制。两端的第一行选投影方式，第二行选片源排列。B 站网页播放 VR180 左右片时，先在网页播放器「设置 → 更多播放设置」关闭「全景模式」，横屏全屏显示两幅并排原画，然后在 Home「投屏」选 VR180，确认「左右 3D（SBS）」高亮。双圆画面选鱼眼 180°。网页已经合成的单一视角无法通过分半还原左右原画。

影院优先使用明确的片名标签。无标签时从平面单眼开始，按画面相似程度识别左右或上下。平面左右片画幅比 ≥ 3 时按全宽，上下片画幅比 ≤ 1.2 时按全高，可手动更正。识别排列无法确定拍摄投影，未标注投影的 VR 视频仍需选择 VR180 或 VR360。

## 未来规划

- 优化转头时窗口的稳定性，减少画面跟随动作的延迟。
- 改善手柄重新进入追踪范围时的射线连续性，减少指针突然偏移。
- 验证从桌面进入 OpenXR 应用再返回时的外屏释放和恢复流程。

## 构建依赖

构建脚本需要本地提供标定模板、手柄及手部模型和纹理。仓库仅包含应用源码和模型转换脚本，不附带这些资源。

### Home 主屏 2D 转 3D（本地验证）

在 APP「常用」或眼镜独立抽屉「2D 转 3D」选择关闭、CPU 或 GPU。仅平面 2D 主屏参与估深。影院新片会独立识别排列。普通视频需要「平面 / 2D」才能使用估深。当前设置随 Home 服务生存，不写入片源格式偏好。

本地构建还需要 [MNN 3.6.2 Android 发行包及同版本源码](https://github.com/alibaba/MNN/releases/tag/3.6.2) 和已转换的 ZipDepth 视频模型。下列命令在 PULSAR-Home 目录执行。将 MNN_SOURCE、MNN_ANDROID、ZIPDEPTH 指向两个本地 ZIP 和已准备好的模型文件。构建校验 Android ZIP 和模型 SHA-256，缺少输入时会报错。

```bash
mkdir -p build/depth/include/MNN
unzip -jo "$MNN_SOURCE" MNN-3.6.2/include/MNN/{Interpreter.hpp,Tensor.hpp,ErrorCode.hpp,HalideRuntime.h,MNNDefine.h,MNNForwardType.h} -d build/depth/include/MNN
cp "$MNN_ANDROID" build/depth/mnn_3.6.2_android_armv7_armv8_cpu_opencl_vulkan.zip
cp "$ZIPDEPTH" build/depth/depth_compat.mnn
bash build.sh
```

本次获准使用本地 Thru3D 0.19.8 包内的 `assets/depth-mnn/depth_compat.mnn`，限本地验证，不提交模型、运行库或 APK，不发布。模型输入为 RGB NCHW 384×224，输出为相对逆深度，详见 [Thru3D 模型说明](https://github.com/zerochocobo/Thru3D-Media-Player/blob/main/docs/MODELS.md)。MNN 采用官方 ARM64 构建，只打包 libMNN、libMNN_CL 和 libc++_shared。GPU 需要设备开放 OpenCL。
