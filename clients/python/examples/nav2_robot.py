"""A Nav2 robot as a Kin robot: the capability "move" runs one NavigateToPose goal, and /amcl_pose
becomes the robot's reports.

NOT RUN: kin_robot.ros2 is tested with fakes of the rclpy calls it makes. This file has not been run
against ROS 2 or Nav2. Treat it as a starting point and check it on your robot.

Needs a sourced ROS 2 workspace with rclpy, nav2_msgs and geometry_msgs, and Nav2 running.

    export KIN_ROBOT_TOKEN=...       # the robot's token
    python3 nav2_robot.py --id amr-12 --url kin.example.com:7443

Task input: {"x": 1.5, "y": 2.0, "frame": "map"}
"""

import argparse
import os
import threading

import rclpy
from geometry_msgs.msg import PoseWithCovarianceStamped
from nav2_msgs.action import NavigateToPose
from rclpy.node import Node

from kin_robot import Robot
from kin_robot.ros2 import Ros2Bridge


def to_goal(input: dict) -> NavigateToPose.Goal:
    goal = NavigateToPose.Goal()
    goal.pose.header.frame_id = input.get("frame", "map")
    goal.pose.pose.position.x = float(input["x"])
    goal.pose.pose.position.y = float(input["y"])
    goal.pose.pose.orientation.w = 1.0
    return goal


def to_progress(feedback) -> dict:
    return {"distance_remaining": round(float(feedback.distance_remaining), 2)}


def to_report(msg: PoseWithCovarianceStamped) -> dict:
    p = msg.pose.pose.position
    return {"x": round(p.x, 3), "y": round(p.y, 3), "frame": msg.header.frame_id}


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--id", required=True)
    p.add_argument("--url", required=True)
    p.add_argument("--fleet", default="amr")
    p.add_argument("--state-dir", default="/var/lib/kin-robot")
    p.add_argument("--no-tls", action="store_true")
    args = p.parse_args()

    rclpy.init()
    node = Node("kin_robot_" + args.id.replace("-", "_"))
    robot = Robot(args.id, fleet=args.fleet, url=args.url, token=os.environ["KIN_ROBOT_TOKEN"],
                  state_dir=args.state_dir, tls=not args.no_tls)

    bridge = Ros2Bridge(node, robot)
    bridge.action("move", NavigateToPose, "navigate_to_pose",
                  goal=to_goal, result=lambda result: {"arrived": True},
                  feedback=to_progress, feedback_as="progress")
    bridge.report_topic("/amcl_pose", PoseWithCovarianceStamped, to_report, min_interval=1.0)

    # rclpy spins on its own thread; the Kin client runs its event loop on this one.
    threading.Thread(target=rclpy.spin, args=(node,), daemon=True).start()
    try:
        robot.run()
    finally:
        node.destroy_node()
        rclpy.shutdown()


if __name__ == "__main__":
    main()
