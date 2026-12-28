# PULSAR

PULSAR 让华为 VR Glass CV10 在非华为 Android ARM64 手机和平板上也能用于空间桌面、立体观影和 6DoF 交互。

**PULSAR 追踪服务和 OpenXR 运行时已合并到 `PULSAR.apk`，日常使用无需单独安装 `PULSAR-OpenXR.apk`。** 空间桌面 Home 仍独立打包。

## 该装哪个 APK？

| 使用场景 | 安装包 |
| --- | --- |
| 用 CV10 看 3D 电影、投放手机画面或连接电脑桌面，支持头部转动追踪（3DoF） | `PULSAR-Home.apk` |
| 连接 Par-CG012 套件，在空间桌面中移动并使用双手柄（6DoF） | `PULSAR.apk` 和 `PULSAR-Home.apk` |
| 运行第三方 OpenXR 应用 | `PULSAR.apk` 和目标应用 |

使用 OpenXR 时，在 Android OpenXR Runtime Broker 中选择「PULSAR」，启动 PULSAR 追踪，再打开目标应用。

## 源码与构建

仓库保留三个源码目录。构建 `PULSAR.apk` 时，[PULSAR 构建脚本](./PULSAR/build.sh) 会调用 [OpenXR 运行时构建脚本](./PULSAR-OpenXR/build-runtime.sh)，将运行时和外屏显示代码一并打包。

| 源码目录 | 主要功能 | 构建产物 |
| --- | --- | --- |
| [PULSAR](./PULSAR/) | 融合双目图像和惯性数据，追踪头显与双手柄，为 Home 和 OpenXR 应用提供姿态及输入 | `PULSAR.apk`，包含 OpenXR 运行时 |
| [PULSAR-Home](./PULSAR-Home/) | 空间桌面、手机投屏、电脑桌面和立体影院 | `PULSAR-Home.apk` |
| [PULSAR-OpenXR](./PULSAR-OpenXR/) | 向 OpenXR 应用提供双眼视图和手柄输入，将画面合成到 CV10 外屏 | 随 PULSAR 发布，也可单独构建 `PULSAR-OpenXR.apk` 供开发调试 |

构建前需按模块准备外部依赖。仓库未附带原厂 SDK 安装包、动态库、标定模板、模型、纹理或 OpenXR 头文件。构建合并包也需要准备 OpenXR 头文件。

## 真机验证与后续计划

在联想 Y700 和 CV10 上，已验证合并包中的 OpenXR 运行时能正常加载，双眼画面能随头部姿态更新。客户端退到后台后可以返回 Home，再切回客户端时可以恢复原会话。

后续将继续核实手柄模型与实物的对齐、射线指向和点击准确性，并改善快速转头时的手柄抖动及遮挡后重新定位时的位置跳变。
