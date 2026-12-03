# AI 相机 · 端侧实时检测演示

[English](README.md) | 中文

本项目是一个基于 [Quectel Pi M2](https://www.quectel.com.cn/quectel-pi/documentation-center) 单板电脑（Rockchip RK3576）实现的端侧 AI 相机示例。系统基于 Camera2 与 RKNN NPU，提供实时目标检测，以及带人脸美颜、大眼瘦脸和主体避让气泡的卡通风格模式。拍照后照片在本地用同一套模型与滤镜渲染，全程无需网络或云端依赖。

[![](docs/assets/main.png)](docs/assets/main.png)

## 功能特性

* 实时目标检测，约 33 fps（1280×720 预览/分析流，YOLOv5s-640 INT8 输入）
* 稳定的 track id 与实时分类计数
* 越线计数与画面中央区域统计
* 类别过滤（人 / 车辆 / 动物 / 全部 80 个 COCO 类别）
* 卡通模式：本地滤镜、人脸美颜，基于 RKNN 人脸检测的大眼 / 瘦脸
* 漫画分镜边框、暗角、贴纸，以及跟随主体避让人脸的气泡文案
* 拍照进结果页：JPEG 用同一套 RKNN 模型与滤镜处理，叠加装饰和拍照瞬间的气泡文案后保存到相册
* 点击对焦 + 曝光补偿
* 结构化事件导出（JSONL），同时写 logcat 和文件，便于离线统计
* 本地处理，低延迟、无需云端依赖

**模式说明**

> 卡通模式按需加载人脸模型，切回通用检测时自动释放。

| 模式     | 功能                                    |
| ------ | ------------------------------------- |
| 通用目标检测 | YOLOv5s，COCO 80 类，检测框 + 实时计数           |
| 卡通风格   | 卡通滤镜 + 人脸美颜 + 大眼 / 瘦脸 + 台词气泡          |

**操作说明**

| 操作             | 效果                        |
| -------------- | ------------------------- |
| 按快门（横屏右侧、竖屏底部居中） | 拍一张 JPEG 并进入结果页           |
| 点击预览           | 对该区域对焦 / 测光               |
| 右下角相册按钮        | 从系统选图并分析                  |
| 右上角四宫格图标       | 切换 AI 模式（同一时间只加载一个模型）     |
| 右上角齿轮          | 设置页                       |
| 结果页 · 保存结果     | 渲染后的 JPEG 写入 `Pictures/AiCamera` |

## 硬件要求

* Quectel Pi M2 单板电脑（Rockchip RK3576，4 GB 内存）
* 前 / 后置双摄（id 0 后置 / id 1 前置），1280×720 预览，支持点击对焦
* 集成 1280×800 显示屏（支持横屏与竖屏）

## 软件环境搭建

> 请确认开发板运行的是使用平台签名密钥签名的 userdebug 或 eng 镜像；APK 声明了 `sharedUserId="android.uid.system"`。

* 操作系统：Android 14（SDK 34）
* 构建工具：JDK 11、Android SDK（compileSdk 30）、NDK 21.4.7075529、CMake 3.18.1
* RKNN runtime 2.3.2 / driver 0.9.8
* 只编译 `arm64-v8a`；`librknnrt.so` 预置在 `app/src/main/jniLibs/arm64-v8a/`
* 模型资源随 APK 打包在 `app/src/main/assets/`

### 实现步骤

1. 使用 git 克隆项目代码。

```bash
git clone https://github.com/Quectel-Pi/demo-android-ai-camera.git
cd demo-android-ai-camera
```

2. 编译 debug APK。

```bash
export JAVA_HOME=/usr/lib/jvm/java-11-openjdk-amd64
./gradlew assembleDebug
```

3. 安装并在开发板上启动。

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -S -n com.quectel.demo/.MainActivity
```

## 项目结构

```
demo-android-ai-camera/
├── app/
│   ├── src/main/java/com/quectel/demo/
│   │   ├── MainActivity.java          # Camera2 会话、模式切换、点击对焦、事件串联
│   │   ├── ResultActivity.java        # 单图 / 相册分析、卡通渲染、保存
│   │   ├── SettingsActivity.java      # 检测参数与事件文件信息
│   │   ├── CartoonDecorView.java      # 漫画边框、贴纸、台词气泡
│   │   ├── CartoonStyler.java         # 卡通滤镜 JNI 封装
│   │   ├── FaceDetectorRknn.java      # RetinaFace JNI 封装
│   │   ├── RknnDetector.java          # YOLOv5s JNI 封装
│   │   ├── DetectionOverlay.java      # 检测框、标签、区域 / 中线参考线
│   │   ├── IouTracker.java            # 跟踪、id 回收、越线计数
│   │   └── ...                        # 设置、事件日志、多语言等
│   ├── src/main/cpp/
│   │   ├── rknn_detector.cpp          # YUV→RGB、旋转、letterbox、推理、NMS
│   │   ├── cartoon_styler.cpp         # 卡通滤镜、人脸变形与美颜
│   │   ├── face_detector.cpp          # RetinaFace RKNN 运行时
│   │   └── ...                        # JNI 入口、RKNN API 头文件
│   └── src/main/assets/
│       ├── yolov5s-640-640.rknn       # YOLOv5s INT8 检测模型
│       ├── RetinaFace_mobile320.rknn  # 卡通模式的人脸检测模型
│       └── coco_labels.txt            # COCO 标签
├── docs/
│   ├── assets/                        # README 截图
│   │   ├── main.png                   # 中文界面
│   │   ├── main-en.png                # 英文界面
│   │   ├── result.png                 # 中文界面
│   │   └── result-en.png              # 英文界面
│   └── design/界面原型.html            # 视觉原型（横屏 + 竖屏）
├── jks/m2-platform.jks                # 平台签名密钥
├── README.md                          # 英文说明文档
└── README.zh-CN.md                    # 中文说明文档
```

## 运行程序

授予相机权限后，应用启动即进入相机预览。按快门拍照，或点击四宫格图标在「通用目标检测」与「卡通风格」之间切换。

[![](docs/assets/result.png)](docs/assets/result.png)

debug 包在开发板上的实测数据（native 代码强制 `-O3`）：

| 阶段                            | 耗时                    |
| ----------------------------- | --------------------- |
| ImageReader 平面拷贝（Java）        | 约 1.1 ms              |
| YUV → RGB + letterbox（native） | 约 2.5 ms              |
| NPU 推理（含 set/get）             | 约 22.6 ms             |
| 后处理 / NMS                     | 约 0.2 ms              |
| **单帧端到端**                      | **24–26 ms（约 33 fps）** |

卡通模式约 20 fps（1280×720），每 6 帧做一次人脸检测；结果页处理一张全尺寸照片约 55 ms，另加一次人脸检测。

## 模型说明

* **YOLOv5s-640-640（`yolov5s-640-640.rknn`）**：INT8 目标检测，覆盖 80 个 COCO 类别。native 链路完成 YUV→RGB、旋转与 letterbox 到 640×640，再执行 RKNN 推理、解码与 NMS。
* **RetinaFace-mobile320（`RetinaFace_mobile320.rknn`）**：输出一张人脸的检测框和 5 个关键点，由官方 RKNN Model Zoo 的 ONNX 模型经 rknn-toolkit2 2.3.2 转换而来。卡通模式下驱动气泡避让、人脸美颜和大眼 / 瘦脸变形；结果页对每张照片再检测一次。
* **卡通滤镜（native C++）**：运行在 CPU 而非 NPU，半分辨率链路，包含双边平滑、带非极大值抑制的 Sobel 描边、肤色掩码和人脸局部增强。

应用只保留当前模式所需的模型，切换模式时释放另一个。

## 报告问题

如在使用过程中遇到问题，欢迎在[移远官方论坛](https://forumschinese.quectel.com/c/quectel-pi/58)提交技术咨询，我们的技术支持团队将及时为您解答。欢迎提交 Issue 和 Pull Request 来改进此项目。
