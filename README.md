# AutoDetectApp

Pixel 6 Pro 上的识别应用。后摄和 Tensor 做 COCO 检测，IMU 给出融合姿态，结果发给同一部手机里的 ROS 2。

ROS 不在另一台电脑上。KernelSU 的 chroot 里是 Ubuntu 22.04.5，里面跑 ROS 2 Humble。应用默认连接 `127.0.0.1:9090`，也就是 chroot 里的 rosbridge。chroot 怎么装、怎么和这个包接到一起，写在旁边的 `PixelRos` 项目里。ESP32 只打算以后拿来引出 GPIO，这里还没有。

The Android app was written with Grok in Cursor.

## 应用在做什么

- CameraX 预览。分析流 640×480，每一帧都识别。
- 量化 SSD MobileNet v1，TensorFlow Lite Task Vision。先走 NNAPI，失败再退到 4 线程 CPU。
- 加速度、陀螺仪，加上融合后的旋转向量四元数，按传感器最快速率上报。
- OkHttp WebSocket 客户端，连 `ws://127.0.0.1:9090`。
- `ros2/pixel_detect_bridge` 在 Humble 里把 JSON 转成标准 ROS 消息。

## 话题

应用发布 `std_msgs/String` JSON：

- `/pixel/detections`
- `/pixel/image_jpeg`（可选，大约 2 fps）
- `/pixel/imu`

桥接再发布：

- `/pixel/detections_2d`（`vision_msgs/Detection2DArray`）
- `/pixel/image/compressed`（`sensor_msgs/CompressedImage`）
- `/pixel/imu_data`（`sensor_msgs/Imu`）

## 怎么跑

用 Android Studio 在这台 Pixel 上 Debug（minSdk 31，targetSdk 37），授予相机权限。界面里的地址保持 `127.0.0.1`，端口 `9090`。

chroot 里先有 rosbridge，再启动桥接。两条可以合成一次启动：

```bash
source /opt/ros/humble/setup.bash
source /root/ros2_ws/install/setup.bash
ros2 launch pixel_detect_bridge phone.launch.py
```

这台手机上 rosbridge 已经在 `0.0.0.0:9090` 听着，桥接也已经用 `bridge.launch.py` 跑着。不要为了换启动文件去停掉正在用的 rosbridge。相机、IMU，以及已经撤掉的实验，写在 `HANDOVER.md`。
