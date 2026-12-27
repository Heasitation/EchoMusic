#!/usr/bin/env python3
"""Sample an installed EchoMusic build without force-stopping its media service.

Run python3 scripts/device_frames.py launch once per natural app launch.
For scroll, open the target list at the top. Run python3 scripts/device_frames.py
scroll and swipe up three times over six seconds. Repeat five times per build on
the same device, refresh rate, playback state and data set. Use adb -s selection
via ANDROID_SERIAL. No screenshots, account information or raw dumps are saved.

am TotalTime is the activity launch duration, not time to usable content.
gfxinfo retains only a rolling window. Elapsed frame time includes GPU waits.
Deadline overruns require FrameDeadline (Android 12+). These are diagnostics,
not a substitute for Macrobenchmark or a Perfetto trace.
"""
import argparse
import json
import math
import re
import subprocess
import sys
import time

PACKAGE = "app.echobay.music"


def shell(*args):
    return subprocess.run(["adb", "shell", *args], check=True, capture_output=True,
                          text=True, timeout=45).stdout


def launch_metrics(output):
    fields = dict(re.findall(r"^(\w+):\s*([^\r\n]+)", output, re.M))
    if fields.get("Status") != "ok" or not fields.get("TotalTime", "").isdigit():
        raise ValueError("No measured launch. Check the installed package and try from outside the app.")
    if "not started" in output.lower() or int(fields["TotalTime"]) == 0:
        raise ValueError("Activity already active. No startup sample collected.")
    return {"launch_state": fields.get("LaunchState", "unknown"), "activity_total_ms": int(fields["TotalTime"])}


def distribution(values):
    ordered = sorted(values)
    return {f"p{p}": round(ordered[math.ceil(p * len(ordered) / 100) - 1] / 1e6, 3)
            for p in (50, 90, 95, 99)}


def frame_metrics(output):
    elapsed, overrun = [], []
    header = []
    for line in output.splitlines():
        fields = line.strip().rstrip(",").split(",")
        if fields[0] == "Flags":
            header = fields
            continue
        if not header or len(fields) != len(header):
            continue
        row = dict(zip(header, fields))
        try:
            if int(row["Flags"]) != 0:
                continue
            start, end = int(row["IntendedVsync"]), int(row["FrameCompleted"])
            if not 0 < start < end < 2**63 - 1:
                continue
            elapsed.append(end - start)
            deadline = int(row.get("FrameDeadline", "0"))
            if start < deadline < 2**63 - 1:
                overrun.append(end - deadline)
        except (KeyError, ValueError):
            continue
    if not elapsed:
        raise ValueError("No completed app frames. Keep the list visible and scroll during sampling.")
    result = {"retained_frames": len(elapsed), "elapsed_ms": distribution(elapsed),
              "frames_with_deadline": len(overrun)}
    if overrun:
        result["deadline_overrun_ms"] = distribution(overrun)
        result["late_frames"] = sum(v > 0 for v in overrun)
    return result


def check_foreground(package):
    if not any("mCurrentFocus=" in line and package + "/" in line
               for line in shell("dumpsys", "window", "windows").splitlines()):
        raise ValueError("Keep the target EchoMusic activity in the foreground.")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("mode", choices=["launch", "scroll"])
    parser.add_argument("--preview", action="store_true")
    args = parser.parse_args()
    package = PACKAGE + (".preview" if args.preview else "")
    if args.mode == "launch":
        result = launch_metrics(shell("am", "start", "-W", "-n", package + "/" + PACKAGE + ".MainActivity"))
    else:
        check_foreground(package)
        shell("dumpsys", "gfxinfo", package, "reset")
        print("Swipe up three times over six seconds now.", file=sys.stderr, flush=True)
        time.sleep(6)
        check_foreground(package)
        result = frame_metrics(shell("dumpsys", "gfxinfo", package, "framestats"))
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        sys.exit(str(error))
