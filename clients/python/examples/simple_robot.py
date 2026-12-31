"""A robot for kin-robot-dev-server.

Start the dev server (from the repository root):

    ./gradlew :kin-robot-testkit:installDist
    kin/robot-testkit/build/install/kin-robot-dev-server/bin/kin-robot-dev-server --port 7443

Then, in clients/python:

    uv run python examples/simple_robot.py

and type into the dev server's terminal:

    task inspect-rack {"rack": 7}
    pause amr-12
    resume amr-12
    robots

If the dev server was started with --token, set KIN_ROBOT_TOKEN to the same value.
"""

import argparse
import asyncio
import logging
import os
import tempfile

from kin_robot import Robot, TaskFailed


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--id", default="amr-12")
    p.add_argument("--url", default="127.0.0.1:7443")
    p.add_argument("--state-dir", default=os.path.join(tempfile.gettempdir(), "kin-robot-example"))
    args = p.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(name)s %(message)s")

    robot = Robot(args.id, fleet="amr", url=args.url, token=os.environ.get("KIN_ROBOT_TOKEN"),
                  location="hall-1", state_dir=args.state_dir, tls=False)

    @robot.task("inspect-rack")
    async def inspect(task):
        rack = task.input.get("rack")
        if rack is None:
            raise TaskFailed({"reason": "the input has no rack"})   # FAILED: no robot can do this
        print("task %s: rack %s%s" % (task.id, rack, " (run again after a restart)" if task.restarted else ""))
        for percent in (25, 50, 75):
            await asyncio.sleep(1)
            await task.wait_if_paused()
            await task.progress({"percent": percent})
            robot.report({"battery": 80 - percent // 10, "rack": rack})
        await task.milestone({"stage": "at-rack"})
        await asyncio.sleep(1)
        return {"rack": rack, "temperature": 41}

    @robot.on_pause
    async def hold():
        print("paused")

    @robot.on_resume
    async def go():
        print("resumed")

    robot.report({"battery": 80})
    robot.run()


if __name__ == "__main__":
    main()
