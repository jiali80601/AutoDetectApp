"""把手机经 rosbridge 发来的 JSON 转成 ROS 2 标准消息。

手机发布（std_msgs/String，data 字段是 JSON）:
  /pixel/detections
  /pixel/image_jpeg
  /pixel/imu

本节点发布:
  /pixel/detections_2d    vision_msgs/Detection2DArray
  /pixel/image/compressed sensor_msgs/CompressedImage
  /pixel/imu_data         sensor_msgs/Imu

机器人电脑上先起 rosbridge，再起本节点:

  sudo apt install ros-$ROS_DISTRO-rosbridge-suite ros-$ROS_DISTRO-vision-msgs
  ros2 launch rosbridge_server rosbridge_websocket_launch.xml
  colcon build --packages-select pixel_detect_bridge
  source install/setup.bash
  ros2 launch pixel_detect_bridge bridge.launch.py
"""

import base64
import json

import rclpy
from rclpy.node import Node
from sensor_msgs.msg import CompressedImage, Imu
from std_msgs.msg import String
from vision_msgs.msg import (
    BoundingBox2D,
    Detection2D,
    Detection2DArray,
    ObjectHypothesisWithPose,
)


class PixelDetectBridge(Node):
    def __init__(self):
        super().__init__("pixel_detect_bridge")
        self.declare_parameter("detections_in", "/pixel/detections")
        self.declare_parameter("image_in", "/pixel/image_jpeg")
        self.declare_parameter("detections_out", "/pixel/detections_2d")
        self.declare_parameter("image_out", "/pixel/image/compressed")
        self.declare_parameter("imu_in", "/pixel/imu")
        self.declare_parameter("imu_out", "/pixel/imu_data")

        self._detections = self.create_publisher(
            Detection2DArray,
            self.get_parameter("detections_out").value,
            10,
        )
        self._images = self.create_publisher(
            CompressedImage,
            self.get_parameter("image_out").value,
            10,
        )
        self.create_subscription(
            String,
            self.get_parameter("detections_in").value,
            self._on_detections,
            10,
        )
        self.create_subscription(
            String,
            self.get_parameter("image_in").value,
            self._on_image,
            10,
        )
        self._imu = self.create_publisher(
            Imu,
            self.get_parameter("imu_out").value,
            50,
        )
        self.create_subscription(
            String,
            self.get_parameter("imu_in").value,
            self._on_imu,
            50,
        )
        self.get_logger().info(
            "listening %s -> %s"
            % (
                self.get_parameter("detections_in").value,
                self.get_parameter("detections_out").value,
            )
        )

    def _on_detections(self, msg: String):
        try:
            payload = json.loads(msg.data)
            self._detections.publish(self._to_detections(payload))
        except (json.JSONDecodeError, KeyError, TypeError, ValueError) as exc:
            self.get_logger().warning("bad detection payload: %s" % exc, throttle_duration_sec=2.0)

    def _on_imu(self, msg: String):
        try:
            payload = json.loads(msg.data)
            imu = Imu()
            imu.header.stamp = self._stamp(payload)
            imu.header.frame_id = str(payload.get("frame_id", "pixel_imu"))
            gyro = payload["angular_velocity"]
            accel = payload["linear_acceleration"]
            imu.angular_velocity.x = float(gyro["x"])
            imu.angular_velocity.y = float(gyro["y"])
            imu.angular_velocity.z = float(gyro["z"])
            imu.linear_acceleration.x = float(accel["x"])
            imu.linear_acceleration.y = float(accel["y"])
            imu.linear_acceleration.z = float(accel["z"])
            orientation = payload.get("orientation") or {}
            if orientation.get("valid"):
                imu.orientation.x = float(orientation["x"])
                imu.orientation.y = float(orientation["y"])
                imu.orientation.z = float(orientation["z"])
                imu.orientation.w = float(orientation["w"])
                accuracy = abs(float(orientation.get("accuracy", 0.05)))
                variance = max(accuracy, 1e-3) ** 2
                imu.orientation_covariance[0] = variance
                imu.orientation_covariance[4] = variance
                imu.orientation_covariance[8] = variance
            else:
                imu.orientation_covariance[0] = -1.0
            self._imu.publish(imu)
        except (json.JSONDecodeError, KeyError, TypeError, ValueError) as exc:
            self.get_logger().warning("bad imu payload: %s" % exc, throttle_duration_sec=2.0)

    def _on_image(self, msg: String):
        try:
            payload = json.loads(msg.data)
            image = CompressedImage()
            image.header.stamp = self._stamp(payload)
            image.header.frame_id = str(payload.get("frame_id", "pixel_camera"))
            image.format = "jpeg"
            image.data = base64.b64decode(payload["data"])
            self._images.publish(image)
        except (json.JSONDecodeError, KeyError, TypeError, ValueError) as exc:
            self.get_logger().warning("bad image payload: %s" % exc, throttle_duration_sec=2.0)

    def _to_detections(self, payload: dict) -> Detection2DArray:
        array = Detection2DArray()
        array.header.stamp = self._stamp(payload)
        array.header.frame_id = str(payload.get("frame_id", "pixel_camera"))
        for item in payload.get("detections", []):
            detection = Detection2D()
            detection.header = array.header
            hypothesis = ObjectHypothesisWithPose()
            hypothesis.hypothesis.class_id = str(item["label"])
            hypothesis.hypothesis.score = float(item["score"])
            detection.results.append(hypothesis)
            detection.bbox = bbox_from_corners(
                float(item["left"]),
                float(item["top"]),
                float(item["right"]),
                float(item["bottom"]),
            )
            array.detections.append(detection)
        return array

    def _stamp(self, payload: dict):
        stamp = payload.get("stamp") or {}
        time_msg = self.get_clock().now().to_msg()
        if "sec" in stamp and "nanosec" in stamp:
            time_msg.sec = int(stamp["sec"])
            time_msg.nanosec = int(stamp["nanosec"])
        return time_msg


def bbox_from_corners(left: float, top: float, right: float, bottom: float) -> BoundingBox2D:
    box = BoundingBox2D()
    box.size_x = max(0.0, right - left)
    box.size_y = max(0.0, bottom - top)
    center_x = (left + right) / 2.0
    center_y = (top + bottom) / 2.0
    center = box.center
    # Humble Pose2D has x/y. Jazzy and later nest them under position.
    if hasattr(center, "position"):
        center.position.x = center_x
        center.position.y = center_y
        center.theta = 0.0
    else:
        center.x = center_x
        center.y = center_y
        center.theta = 0.0
    return box


def main(args=None):
    rclpy.init(args=args)
    node = PixelDetectBridge()
    try:
        rclpy.spin(node)
    except KeyboardInterrupt:
        pass
    finally:
        node.destroy_node()
        rclpy.shutdown()


if __name__ == "__main__":
    main()
