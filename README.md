# AutoDetectApp

Android app for a Pixel 6 Pro. The rear camera and the phone's Tensor NPU run COCO object detection, and the phone sends detections, an optional JPEG, and fused IMU attitude to ROS 2 over rosbridge.

The current app was written with Grok in Cursor.

## What it does

- CameraX preview. Analysis frames are 640×480, and every frame is detected.
- Quantized SSD MobileNet v1 through TensorFlow Lite Task Vision. NNAPI first, then a 4-thread CPU fallback.
- Accelerometer, gyroscope, and the fused rotation-vector quaternion, reported at the sensor's fastest rate.
- OkHttp WebSocket client to rosbridge (`ws://host:9090`).
- `ros2/pixel_detect_bridge` turns that JSON into standard ROS 2 messages.

## Topics

The phone publishes `std_msgs/String` JSON:

- `/pixel/detections`
- `/pixel/image_jpeg` (optional, about 2 fps)
- `/pixel/imu`

The bridge republishes:

- `/pixel/detections_2d` (`vision_msgs/Detection2DArray`)
- `/pixel/image/compressed` (`sensor_msgs/CompressedImage`)
- `/pixel/imu_data` (`sensor_msgs/Imu`)

## Run

Open the project in Android Studio and debug on the Pixel (minSdk 31, targetSdk 37). Grant the camera permission.

On the robot, install `rosbridge-suite` and `vision-msgs`, start rosbridge, then build and launch `pixel_detect_bridge`. Camera, IMU, and the experiments that were removed are written up in `HANDOVER.md`.
