# AutoDetectApp 交接

Pixel 6 Pro 后摄 + Tensor 做 COCO 目标检测，并把检测、可选 JPEG、6 轴 IMU 经 rosbridge 发给同一部手机 chroot 里的 ROS 2 Humble。当前代码已退回第一版：CameraX 预览，640×480 每帧识别，没有 ARCore、没有深度、没有超广角锁定、没有 60 fps。ESP32 只计划用来引出 GPIO，还没接。

设备：Pixel 6 Pro，代号 raven。系统 Android 16 / API 36。本机有 KernelSU root。应用包名 `com.example.autodetectapp`，界面中文，应用名「自动识别」。

## 当前行为

- 后摄默认镜头（逻辑相机 `"0"`，变焦约 1.0，主摄广角）。预览用 CameraX `Preview`，不指定帧率和分辨率。
- 分析流 640×480，`RGBA_8888`，`STRATEGY_KEEP_ONLY_LATEST`。每一帧转正后送进模型。
- 模型是量化 COCO SSD MobileNet v1，带 metadata，文件 `app/src/main/assets/detect.tflite`（4 185 175 字节）。优先 NNAPI（界面显示 Tensor NNAPI），首次推理失败则关掉并改 4 线程 CPU。最多 10 个框，模型阈值 0.30，界面 SeekBar 再滤一遍，默认 50%。
- 框画在 `PreviewView` 上，`FILL_CENTER`，`ImplementationMode.COMPATIBLE`，避免 SurfaceView 把叠层挖空。
- IMU：加速度、陀螺仪、`TYPE_ROTATION_VECTOR`（融合姿态四元数）。`SENSOR_DELAY_FASTEST`，没有软件抽帧。陀螺约 416 Hz，旋转向量约 200 Hz。每个陀螺样本带上最新姿态发出去。需要 `HIGH_SAMPLING_RATE_SENSORS` 才能超过 200 Hz。
- 可选 JPEG，默认关，打开后大约 2 秒一张（`IMAGE_INTERVAL_NS = 500_000_000`）。
- 应用只连 rosbridge WebSocket（默认 `ws://127.0.0.1:9090`，允许明文）。三个话题都是 `std_msgs/msg/String`，`data` 里是 JSON。ROS 图在本机 Ubuntu 22.04.5 chroot 里，不在另一台电脑上。

## 源码

| 文件 | 作用 |
| --- | --- |
| `MainActivity.kt` | 相机、识别、界面、IMU、连接 |
| `ObjectDetectorEngine.kt` | TFLite Task Vision，NNAPI / CPU |
| `ImageFrames.kt` | 按 `cropRect` 裁切再转到竖屏 |
| `DetectionBox.kt` / `DetectionOverlayView.kt` | 框 |
| `PhoneImu.kt` | 加速度、陀螺、旋转向量 |
| `RosMessages.kt` | JSON |
| `RosBridgeClient.kt` | OkHttp WebSocket，断线 3 秒重连 |
| `ros2/pixel_detect_bridge/` | 把 JSON 转成 ROS 2 标准消息 |

依赖：CameraX 1.4.2，OkHttp 4.12.0，`tensorflow-lite-task-vision` 0.4.4。AGP 9.5.3，Gradle 9.6.0。`minSdk` 31，`compileSdk` / `targetSdk` 37。`tflite` 不压缩。Debug 不混淆、可调试。

## ROS

手机发布：

- `/pixel/detections`：`stamp`、`frame_id=pixel_camera`、`width`、`height`、`accelerator`、`inference_ms`、`detections[{label,score,left,top,right,bottom}]`
- `/pixel/image_jpeg`：`format=jpeg`，`data` 为 base64
- `/pixel/imu`：`frame_id=pixel_imu`，`angular_velocity`，`linear_acceleration`，`orientation{x,y,z,w,valid,accuracy}`。旋转向量是 x,y,z,sin(θ/2)，w=cos(θ/2)，与 ROS 四元数 x,y,z,w 一致。`accuracy` 是弧度。

桥接节点发布：

- `/pixel/detections_2d`：`vision_msgs/Detection2DArray`。框中心在 Humble 上是 `center.x/y`，Jazzy 及以后是 `center.position`。
- `/pixel/image/compressed`：`sensor_msgs/CompressedImage`
- `/pixel/imu_data`：`sensor_msgs/Imu`。姿态有效时协方差对角线为 `max(accuracy, 1e-3)^2`，否则 `orientation_covariance[0] = -1`。

ROS 中心在手机上，不在另一台电脑上：

- rootfs：`/data/local/ubuntu2204`，Ubuntu 22.04.5 arm64，KernelSU chroot。
- 脚本和共享目录：`/data/local/ros2`。进入 chroot 用 `02-enter.sh`，直接跑 `ros2` 用 `ros2.sh`。
- 工作区：chroot 里的 `/root/ros2_ws`，包是 `pixel_detect_bridge`。
- 这台机器上 Humble、`rosbridge_server`、`vision_msgs` 已经装好。rosbridge 正在听 `0.0.0.0:9090`，桥接正在跑 `bridge.launch.py`。应用连 `127.0.0.1:9090` 即可。
- 搭建和同步步骤在旁边的 `PixelRos`。合成启动文件是 `phone.launch.py`（rosbridge + 桥接）。当前这台手机不要停掉已经在听 9090 的进程。

改过 IMU 或检测 JSON 之后，在 chroot 里对 `/root/ros2_ws` 重新 `colcon build --packages-select pixel_detect_bridge`，再重启桥接节点。当前桥接没有深度话题。ESP32 还没进这张图。

## 编译和调试

用 Android Studio 的 Debug，设备选这台 Pixel。不要把 adb 安装当成主流程。

`gradlew.bat` 会按 10 秒超时重新下载 Gradle，而发行包 zip 可能不在，分发包目录里只剩 `.ok` 和 `.lck`。直接用已解压的 Gradle：

```text
C:\Users\Keqing\.gradle\wrapper\dists\gradle-9.6.0-bin\42k10rwplmzkhuboz9kdazi7s\gradle-9.6.0\bin\gradle.bat
```

SDK：`C:\Users\Keqing\AppData\Local\Android\Sdk`。

`gradle.properties` 开了 configuration cache。Android Studio 多次 `assembleDebug` 时，daemon 会卡在 “Calculating task graph” 并占住 `configuration-cache.lock`。现象是 IDE 报 Gradle 失败，Kotlin 本身不一定有错。处理：结束卡住的 Gradle daemon，再用 `--no-configuration-cache` 编。上次这样编是成功的。

Debug APK：`app/build/outputs/apk/debug/app-debug.apk`。

## 这台手机的相机和传感器

逻辑相机只有两个：后摄 `"0"`、前摄 `"1"`。不能同时开多颗。后摄逻辑相机里的物理镜头：

| 物理 ID | 镜头 | 焦距 | 位置（相对主摄，米） |
| --- | --- | --- | --- |
| 2 | 主摄广角 | 6.81 mm | 0, 0, 0 |
| 3 | 超广角 | 2.35 mm | 约 -0.0145, 0, -0.0014 |
| 4 | 长焦 | 19 mm | 约 -0.025, 0.0017, 0.016 |

一次只能出一路。焦距不同，不能当双目。逻辑后摄变焦范围约 `[0.67, 20]`，0.67 才是超广角，1.0 是主摄。没有 `DEPTH_OUTPUT`，没有 ToF。

物理主摄的 `availableDepthStreamConfigurations` 是 RAW10 4064×768。HAL 库 `liblyric_hwl.so` 里这条叫 PDAF full frame，是双像素相位对焦数据，不是毫米深度图。公开码流列表里没有这个尺寸，能力位也没有 `DEPTH_OUTPUT`，普通 Camera2 会话会被拒。`/dev/video6`–`video12` 是编解码节点，不是传感器。

ISP 是 G3AA，管线名 Lyric，在 `/apex/com.google.pixel.camera.hal`。只在 `cameraserver` 打开相机会话时运行。可见的 binder 是 `ICameraProvider`、`ILyricConfigProvider`、`IServiceBinder`、`ICameraIdRemapper`。没有“送一帧进 ISP、拿深度出来”的接口。人像虚化内部有 `depth_map_output`，用完即丢。`persist.vendor.camera.privapp.list` 当前为空；`cameraserver` 会读它，但即使写上包名，上面的能力位仍然不在。Root 打不开一条硬件深度图。

IMU：LSM6DSR 加速度 + 陀螺。另有 Google Fusion Mag、Orientation（type 3）、Rotation Vector（type 11，9 轴）、Game Rotation Vector、Geomagnetic Rotation Vector、Linear Acceleration、Gravity。设备坐标：自然方向 +X 右、+Y 上、+Z 出屏。

ARCore 已安装，versionName `1.57.262640293`（另有 1.48 split）。Depth API 是单目估计，大约 160 像素宽，给遮挡用，不是测距仪。它必须自己占相机，和 CameraX 不能同时开，而且在这台机器上只用主摄。

## 试过并已撤掉的东西

这些都做过，最后按要求全部退回第一版。不要在没被要求时加回去。

- EfficientDet-Lite2 / Lite1：float 图在 NNAPI 上大量掉到 CPU，很卡。GPU delegate 框的观感更差。用户明确要回第一个 SSD。
- 预览 1080p60 + 超广角（变焦锁到 0.67）：分析流被同一会话拉到高帧率，位图和垃圾回收把界面卡住。
- 识别限速 10 Hz、分析流改 320×240、输入缩到 300：仍然不接受，要求回到第一版的每帧 640×480。
- 1080p、30 fps、抽一半帧：也不接受。
- 只要超广角、识别保持第一版：做过，随后又要求全部回到第一版，所以现在没有锁变焦。
- ARCore 出图做识别，并单独发 `/pixel/depth`（桥接成 `/pixel/depth/image`，16UC1 毫米）。深度图在右上角用伪彩色显示过。框必须只用检测结果画，不能用深度去定框。整条路径已删除。
- 直接调 ISP、不经相机：做不到，没有入口。

## 已知注意点

- 界面上的 fps 是识别速度，不是预览帧率。
- IMU 全速发 JSON，rosbridge 队列超过约 512 KB 时 IMU 和 JPEG 会丢，检测不丢。
- 分析流在识别期间会占着 `ImageProxy`。第一版就是这样，用户确认这版是快的。不要为了“优化”再改分辨率或抽帧，除非再被要求。
- 模型文件必须保持原来的 SSD 字节。不要把 EfficientDet 写回 `detect.tflite`。
