import unittest
from device_frames import frame_metrics, launch_metrics


class DeviceFramesTest(unittest.TestCase):
    def test_launch_excludes_existing_activity(self):
        self.assertEqual(launch_metrics("Status: ok\nLaunchState: COLD\nTotalTime: 246\n"),
                         {"launch_state": "COLD", "activity_total_ms": 246})
        with self.assertRaises(ValueError):
            launch_metrics("Warning: Activity not started\nStatus: ok\nTotalTime: 0")

    def test_deadlines_and_invalid_frames(self):
        report = frame_metrics("""Flags,IntendedVsync,FrameDeadline,FrameCompleted,
0,1000000,11000000,10000000,
0,20000000,30000000,34000000,
1,50000000,60000000,90000000,
0,80000000,90000000,9223372036854775807,
0,98000000,108000000,0,
""")
        self.assertEqual(2, report["retained_frames"])
        self.assertEqual(1, report["late_frames"])
        self.assertEqual(-1, report["deadline_overrun_ms"]["p50"])
        self.assertEqual(4, report["deadline_overrun_ms"]["p99"])
        self.assertEqual(14, report["elapsed_ms"]["p95"])

    def test_older_devices_never_guess_deadlines(self):
        report = frame_metrics("Flags,IntendedVsync,FrameCompleted\n0,1,20000001")
        self.assertNotIn("deadline_overrun_ms", report)
        with self.assertRaises(ValueError):
            frame_metrics("No process")


if __name__ == "__main__":
    unittest.main()
