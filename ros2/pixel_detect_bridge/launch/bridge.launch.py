from launch import LaunchDescription
from launch_ros.actions import Node


def generate_launch_description():
    return LaunchDescription([
        Node(
            package="pixel_detect_bridge",
            executable="bridge_node",
            name="pixel_detect_bridge",
            output="screen",
        ),
    ])
