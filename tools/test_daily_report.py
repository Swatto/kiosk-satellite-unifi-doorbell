#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
import datetime as dt
import json
from pathlib import Path
import subprocess
import sys
import unittest

from daily_report import COUNTERS, UPTIME, report

START = dt.datetime(2000, 1, 1, tzinfo=dt.timezone.utc)
def fixture(cadence=21600):
    rows = []
    for i in range(86400 // cadence + 1):
        values = dict.fromkeys(COUNTERS, 0)
        values.update({UPTIME: 10 + i * cadence, "playback_ready": 2*i,
                       "playback_attempts": 2*i, "playback_ready_ms_sum": 300*i})
        rows.append({"timestamp_utc": (START + dt.timedelta(seconds=i*cadence)).strftime("%Y-%m-%dT%H:%M:%SZ"),
                     "plugin_version": "v1.0.3-rc.1", "measurement_revision": 1,
                     "fresh": True, "values": values})
    return {"source": "synthetic", "date_utc": "2000-01-01", "cadence_seconds": cadence, "samples": rows}

class ReportTest(unittest.TestCase):
    def assert_missing(self, data, status="partial"):
        result = report(data)
        self.assertEqual(status, result["coverage"]["status"])
        self.assertTrue(all(v is None for v in result["metrics"].values()))
        return result

    def test_complete_and_boundaries(self):
        data = fixture(60)
        result = report(data)
        self.assertEqual(1440, result["coverage"]["expected_intervals"])
        self.assertEqual(1440, result["coverage"]["valid_intervals"])
        self.assertEqual(2880, result["metrics"]["sessions_started"])
        self.assertEqual(2880, result["metrics"]["startup_latency_samples"])
        self.assertEqual(150, result["metrics"]["startup_latency_mean_ms"])
        self.assertEqual(0, result["metrics"]["terminal_startup_failures"])
        self.assertEqual("2000-01-02T00:00:00Z", result["window"]["end_utc"])
        self.assertNotIn("timestamp_utc", json.dumps(result))
        self.assertNotIn("latency_sum_ms", result["metrics"])

    def test_zero_not_missing(self):
        data = fixture()
        for row in data["samples"]:
            row["values"].update(dict.fromkeys(COUNTERS, 0))
        result = report(data)
        self.assertEqual("complete", result["coverage"]["status"])
        self.assertEqual(0, result["metrics"]["startup_latency_samples"])
        self.assertIsNone(result["metrics"]["startup_latency_mean_ms"])
        data["samples"] = []
        self.assert_missing(data, "missing")

    def test_missing_stale_unknown_or_partial_samples(self):
        for case in ("missing", "stale", "unknown", "null", "absent", "end"):
            with self.subTest(case=case):
                data = fixture()
                rows = data["samples"]
                if case == "missing": rows.pop(2)
                elif case == "stale": rows[2]["fresh"] = False
                elif case == "unknown": rows[2]["fresh"] = None
                elif case == "null": rows[2]["values"]["playback_ready"] = None
                elif case == "absent": del rows[2]["values"]["playback_ready"]
                elif case == "end": rows.pop()
                self.assertEqual("unknown", self.assert_missing(data)["coverage"]["freshness"])

    def test_incoherent_cumulative_vectors(self):
        for changes in ({"playback_attempts": 0},
                        {"playback_failed_after_ready": 40},
                        {"playback_timeout": 1},
                        {"playback_cancelled": 1},
                        {"playback_ready": 0}):
            with self.subTest(changes=changes):
                data = fixture()
                data["samples"][2]["values"].update(changes)
                result = self.assert_missing(data)
                self.assertIn("incoherent_snapshot", result["notes"])

    def test_valid_completion_across_midnight(self):
        data = fixture()
        for i, row in enumerate(data["samples"]):
            row["values"].update(playback_attempts=1, playback_ready=int(i > 0),
                                 playback_ready_ms_sum=1200 if i > 0 else 0)
        result = report(data)
        self.assertEqual("complete", result["coverage"]["status"])
        self.assertEqual(0, result["metrics"]["sessions_started"])
        self.assertEqual(1, result["metrics"]["first_frame_successes"])
        self.assertEqual(1200, result["metrics"]["startup_latency_mean_ms"])

    def test_reset_and_uptime_discontinuity(self):
        data = fixture()
        for row in data["samples"][2:]:
            row["values"][UPTIME] -= data["cadence_seconds"]
        self.assertEqual(1, self.assert_missing(data)["coverage"]["reset_count"])
        data = fixture()
        data["samples"][2]["values"].update(playback_ready=0, playback_ready_ms_sum=0)
        self.assertEqual(1, self.assert_missing(data)["coverage"]["reset_count"])

    def test_mixed_and_unsupported_schema(self):
        data = fixture()
        data["samples"][2]["plugin_version"] = "v1.0.4"
        self.assert_missing(data, "mixed_version")
        data = fixture()
        data["samples"][2]["measurement_revision"] = 2
        self.assert_missing(data, "mixed_version")
        for row in data["samples"]: row["measurement_revision"] = 2
        self.assertEqual(0, self.assert_missing(data, "unsupported_revision")["coverage"]["valid_intervals"])

    def test_reject_invalid_and_private_fields(self):
        for invalid in (-1, 1.5, 1.0, False, float("nan"), float("inf"), 2**53):
            data = fixture()
            data["samples"][2]["values"]["playback_ready"] = invalid
            with self.assertRaises(ValueError): report(data)
        for key in ("ip", "raw_log", "doorbell_event", "media_url"):
            data = fixture()
            data["samples"][1]["values"][key] = 123
            with self.assertRaises(ValueError): report(data)
        data = fixture()
        data["samples"][1]["plugin_version"] = "v1.0.3-homelab-device"
        with self.assertRaises(ValueError): report(data)

    def test_duplicate_out_of_order_off_grid(self):
        for ts in ("2000-01-01T00:00:00Z", "1999-12-31T23:59:00Z", "2000-01-01T00:01:00Z"):
            data = fixture()
            data["samples"][1]["timestamp_utc"] = ts
            with self.assertRaises(ValueError): report(data)

    def test_cli_and_invalid_duplicate_json_keys(self):
        script = str(Path(__file__).with_name("daily_report.py"))
        def run(payload):
            return subprocess.run([sys.executable, script], input=payload, text=True, capture_output=True)
        result = run(json.dumps(fixture()))
        self.assertEqual(0, result.returncode)
        self.assertEqual(report(fixture()), json.loads(result.stdout))
        result = run('{"source":"synthetic","source":"synthetic"}')
        self.assertEqual(2, result.returncode)
        self.assertEqual("", result.stdout)

if __name__ == "__main__":
    unittest.main()
