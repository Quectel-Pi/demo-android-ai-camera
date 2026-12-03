# AI Camera · On-Device Real-Time Detection Demo

[中文](README.zh-CN.md) | English

This project is an on-device AI camera demo running on the [Quectel Pi M2](https://www.quectel.com.cn/quectel-pi/documentation-center) single-board computer (Rockchip RK3576). Built with Camera2 and the RKNN NPU, it provides real-time object detection and a cartoon-style mode with face beautification, eye enlargement / face slimming and subject-aware speech bubbles. Captured photos are rendered locally with the same models and effects — no network or cloud dependency.

[![](docs/assets/main-en.png)](docs/assets/main-en.png)

## Features

* Real-time object detection at ~33 fps (1280×720 preview and analysis streams, YOLOv5s-640 INT8 input)
* Stable track IDs with live per-class counts
* Line-crossing counter and central region-of-interest statistics
* Class filter (person / vehicle / animal / all 80 COCO classes)
* Cartoon mode: local filter, face beautification, big eyes / slim face driven by RKNN face detection
* Comic frame, vignette, stickers and rotating comment bubbles that avoid the subject's face
* Photo → result page: the JPEG is processed with the same RKNN models and filter, with decorations and the capture-time bubble baked in, then saved to the gallery
* Tap to focus + exposure compensation
* Structured event export (JSONL) to logcat and a file for offline analysis
* Fully local processing: low latency and no cloud dependency

**Mode Mapping**

> Cartoon mode loads the face model only when needed; switching back to General detection releases it.

| Mode                  | Function                                                              |
| --------------------- | --------------------------------------------------------------------- |
| General detection     | YOLOv5s, COCO 80 classes, boxes + live counts                         |
| Cartoon style         | Cartoon filter + face beautify + big eyes / slim face + speech bubble |

**Controls**

| Action                              | Result                                                    |
| ----------------------------------- | --------------------------------------------------------- |
| Shutter (right edge in landscape, bottom center in portrait) | Capture a JPEG and open the result page                   |
| Tap the preview                     | Focus / meter at that point                               |
| Bottom-right gallery button         | Pick an image from the system picker and analyze it       |
| Top-right grid icon                 | Switch AI mode (one model loaded at a time)               |
| Top-right gear                      | Settings page                                             |
| Result page · Save                  | Write the rendered JPEG to `Pictures/AiCamera`            |

## Hardware Requirements

* Quectel Pi M2 single-board computer (Rockchip RK3576, 4 GB RAM)
* Dual cameras (id 0 back / id 1 front), 1280×720 preview, tap-to-focus support
* Integrated 1280×800 display (landscape and portrait supported)

## Software Environment Setup

> Verify the board runs a userdebug or eng image signed with the platform key; the APK declares `sharedUserId="android.uid.system"`.

* Operating System: Android 14 (SDK 34)
* Build tools: JDK 11, Android SDK (compileSdk 30), NDK 21.4.7075529, CMake 3.18.1
* RKNN runtime 2.3.2 / driver 0.9.8
* Only `arm64-v8a` is built; `librknnrt.so` is prebuilt under `app/src/main/jniLibs/arm64-v8a/`
* Model assets are bundled in `app/src/main/assets/`

### Implementation Steps

1. Clone the project using git.

```bash
git clone https://github.com/Quectel-Pi/demo-android-ai-camera.git
cd demo-android-ai-camera
```

2. Build the debug APK.

```bash
export JAVA_HOME=/usr/lib/jvm/java-11-openjdk-amd64
./gradlew assembleDebug
```

3. Install and launch on the board.

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -S -n com.quectel.demo/.MainActivity
```

## Project Structure

```
demo-android-ai-camera/
├── app/
│   ├── src/main/java/com/quectel/demo/
│   │   ├── MainActivity.java          # Camera2 session, modes, tap-to-focus, event wiring
│   │   ├── ResultActivity.java        # Photo / album analysis, cartoon render, save
│   │   ├── SettingsActivity.java      # Detection parameters and event file info
│   │   ├── CartoonDecorView.java      # Comic frame, stickers, speech bubble
│   │   ├── CartoonStyler.java         # JNI bridge for the cartoon filter
│   │   ├── FaceDetectorRknn.java      # JNI bridge for RetinaFace
│   │   ├── RknnDetector.java          # JNI bridge for YOLOv5s
│   │   ├── DetectionOverlay.java      # Boxes, labels, ROI / line guides
│   │   ├── IouTracker.java            # Tracking, ID recycling, line counting
│   │   └── ...                        # Settings, event logger, locale helper
│   ├── src/main/cpp/
│   │   ├── rknn_detector.cpp          # YUV→RGB, rotate, letterbox, inference, NMS
│   │   ├── cartoon_styler.cpp         # Cartoon filter, face warp and beautify
│   │   ├── face_detector.cpp          # RetinaFace RKNN runtime
│   │   └── ...                        # JNI entry points, RKNN API headers
│   └── src/main/assets/
│       ├── yolov5s-640-640.rknn       # YOLOv5s INT8 detection model
│       ├── RetinaFace_mobile320.rknn  # Face detection model for cartoon mode
│       └── coco_labels.txt            # COCO labels
├── docs/
│   ├── assets/                        # README screenshots
│   │   ├── main.png                   # Chinese UI
│   │   ├── main-en.png                # English UI
│   │   ├── result.png                 # Chinese UI
│   │   └── result-en.png              # English UI
│   └── design/界面原型.html            # Visual mockup (landscape + portrait)
├── jks/m2-platform.jks                # Platform signing key
├── README.md                          # English documentation
└── README.zh-CN.md                    # Chinese documentation
```

## Run the program

The app starts on the camera preview once camera permission is granted. Press the shutter to capture, or tap the grid icon to switch between General detection and Cartoon style.

[![](docs/assets/result-en.png)](docs/assets/result-en.png)

Measured on the board with the debug build (native code is forced to `-O3`):

| Stage                                | Cost                  |
| ------------------------------------ | --------------------- |
| ImageReader plane copy (Java)        | ~1.1 ms               |
| YUV → RGB + letterbox (native)       | ~2.5 ms               |
| NPU inference (incl. set/get)        | ~22.6 ms              |
| Post-processing / NMS                | ~0.2 ms               |
| **End-to-end per frame**             | **24–26 ms (~33 fps)** |

Cartoon mode runs at ~20 fps (1280×720) with face detection every 6 frames; the result page renders a full-size photo in about 55 ms plus one face detection.

## Model Overview

* **YOLOv5s-640-640 (`yolov5s-640-640.rknn`)**: INT8 object detection over 80 COCO classes. The native pipeline converts YUV to RGB, rotates and letterboxes to 640×640, then runs RKNN inference with decode and NMS.
* **RetinaFace-mobile320 (`RetinaFace_mobile320.rknn`)**: outputs one face box and 5 landmarks. Converted from the official RKNN Model Zoo ONNX with rknn-toolkit2 2.3.2. In cartoon mode it drives bubble placement, face-local beautification and the eye/slim-face warp; it also runs once per photo on the result page.
* **Cartoon styler (native C++)**: runs on the CPU, not the NPU. A half-resolution pipeline with bilateral-style smoothing, Sobel edge detection with non-maximum suppression, a skin-tone mask and face-local enhancement.

The app keeps only the model for the selected mode in memory and releases it when switching modes.

## Reporting Issues

If you encounter any issues during use, please submit technical inquiries on the [Quectel Official Forum](https://forumschinese.quectel.com/c/quectel-pi/58). Our technical support team will respond promptly. Issues and Pull Requests are welcome to help improve this project.
