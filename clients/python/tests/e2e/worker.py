"""A robot process for the end-to-end tests that kill a robot with SIGKILL (S3 and S5).

It appends one line to --log each time the handler starts, so the test can count the runs.
The token comes from the KIN_ROBOT_TOKEN environment variable.

Modes:
  block-first  the first run never returns (the test kills the process); a run with task.restarted
               returns at once.
  wait-file    the handler returns once the file --go exists.
"""

import argparse
import asyncio
import os

from kin_robot import Robot


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--id", required=True)
    p.add_argument("--capability", required=True)
    p.add_argument("--url", required=True)
    p.add_argument("--state-dir", required=True)
    p.add_argument("--log", required=True)
    p.add_argument("--mode", choices=["block-first", "wait-file"], required=True)
    p.add_argument("--go", default="")
    a = p.parse_args()

    robot = Robot(a.id, fleet="amr", url=a.url, token=os.environ["KIN_ROBOT_TOKEN"], tls=False,
                  state_dir=a.state_dir, reconnect_min=0.1, reconnect_max=0.5, resend_interval=1.0)

    @robot.task(a.capability)
    async def handle(task):
        with open(a.log, "a") as f:
            f.write("run restarted=%s\n" % task.restarted)
            f.flush()
            os.fsync(f.fileno())
        if a.mode == "block-first":
            if not task.restarted:
                await asyncio.Event().wait()
            return {"restarted": task.restarted}
        while not os.path.exists(a.go):
            await asyncio.sleep(0.02)
        return {"finished": "while the link was down"}

    robot.run()


if __name__ == "__main__":
    main()
