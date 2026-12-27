#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Aggregate synthetic, coherent local playback snapshots; no network or upload."""
import datetime as dt
import json
import re
import sys

# Fixed source keys (plugin entity keys, not HA entity IDs) -> report keys.
COUNTERS = {
    "playback_attempts": "sessions_started",
    "playback_ready": "first_frame_successes",
    "playback_failed": "terminal_startup_failures",
    "playback_timeout": "terminal_startup_timeouts",
    "playback_cancelled": "cancelled_before_ready",
    "playback_retry_scheduled": "retries_scheduled",
    "playback_failed_after_ready": "terminal_failures_after_ready",
    "playback_ready_ms_sum": "latency_sum_ms",
}
UPTIME = "metrics_uptime_s"
KEYS = set(COUNTERS) | {UPTIME}
VERSION = re.compile(r"v?[0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6}(?:-rc\.[0-9]{1,6})?")

def require(condition):
    if not condition:
        raise ValueError("Invalid synthetic snapshot input")

def integer(value, minimum=0, maximum=2**53 - 1):
    return type(value) is int and minimum <= value <= maximum

def timestamp(value):
    require(isinstance(value, str))
    result = dt.datetime.fromisoformat(value)
    require(result.strftime("%Y-%m-%dT%H:%M:%SZ") == value)
    require(result.utcoffset() == dt.timedelta(0))
    return result

def fields(obj, keys):
    require(isinstance(obj, dict) and set(obj) == keys)

def coherent(values):
    """Revision 1 counters describe one process session, not a calendar day."""
    ready, failed = values["playback_ready"], values["playback_failed"]
    return (ready + failed + values["playback_cancelled"] <= values["playback_attempts"]
            and values["playback_timeout"] <= failed
            and values["playback_failed_after_ready"] <= ready
            and (ready != 0 or values["playback_ready_ms_sum"] == 0))

def report(data):
    fields(data, {"source", "date_utc", "cadence_seconds", "samples"})
    require(data["source"] == "synthetic")
    date = dt.date.fromisoformat(data["date_utc"])
    require(date.isoformat() == data["date_utc"])
    start = dt.datetime.combine(date, dt.time(), dt.timezone.utc)
    end = start + dt.timedelta(days=1)
    cadence = data["cadence_seconds"]
    require(integer(cadence, 60, 86400) and 86400 % cadence == 0)
    expected = 86400 // cadence
    rows = data["samples"]
    require(isinstance(rows, list) and len(rows) <= expected + 1)
    samples, identities = {}, set()
    previous = None
    freshness_unknown = incoherent_snapshot = False
    for row in rows:
        fields(row, {"timestamp_utc", "plugin_version", "measurement_revision", "fresh", "values"})
        when = timestamp(row["timestamp_utc"])
        require(start <= when <= end and (when - start).total_seconds() % cadence == 0)
        require(previous is None or when > previous)
        previous = when
        version, revision = row["plugin_version"], row["measurement_revision"]
        require(isinstance(version, str) and VERSION.fullmatch(version))
        require(integer(revision, 1, 1000))
        identity = version, revision
        identities.add(identity)
        fresh = row["fresh"]
        require(fresh is None or type(fresh) is bool)
        freshness_unknown |= fresh is None
        values = row["values"]
        require(isinstance(values, dict) and set(values) <= KEYS)
        require(all(v is None or integer(v) for v in values.values()))
        complete = set(values) == KEYS and all(v is not None for v in values.values())
        if fresh is True and complete:
            if revision == 1 and not coherent(values):
                incoherent_snapshot = True
            else:
                samples[when] = identity, values

    # Both boundary snapshots are required for each interval, including midnight.
    totals = dict.fromkeys(COUNTERS, 0)
    valid = resets = 0
    for i in range(expected):
        left = samples.get(start + dt.timedelta(seconds=i * cadence))
        right = samples.get(start + dt.timedelta(seconds=(i + 1) * cadence))
        if left is None or right is None or left[0] != right[0] or left[0][1] != 1:
            continue
        a, b = left[1], right[1]
        delta = {key: b[key] - a[key] for key in COUNTERS}
        if b[UPTIME] - a[UPTIME] < cadence or any(v < 0 for v in delta.values()):
            resets += 1
            continue
        # A fresh coherent snapshot should advance uptime by exactly its cadence.
        if (b[UPTIME] - a[UPTIME] != cadence
                or (delta["playback_ready"] == 0 and delta["playback_ready_ms_sum"] != 0)
                or delta["playback_timeout"] > delta["playback_failed"]):
            continue
        valid += 1
        for key in COUNTERS:
            totals[key] += delta[key]

    mixed = len(identities) > 1
    complete = valid == expected and not mixed
    status = "mixed_version" if mixed else "complete" if complete else "partial" if samples else "missing"
    version, revision = next(iter(identities)) if len(identities) == 1 else (None, None)
    if revision != 1 and not mixed and identities:
        status, complete = "unsupported_revision", False
    n = totals["playback_ready"] if complete else None
    mean = totals["playback_ready_ms_sum"] / n if n else None
    metrics = {name: totals[key] if complete else None for key, name in COUNTERS.items() if key != "playback_ready_ms_sum"}
    metrics.update(startup_latency_samples=n, startup_latency_mean_ms=mean)
    notes = []
    if resets:
        notes.append("counter_or_uptime_discontinuity")
    if valid != expected:
        notes.append("incomplete_coverage")
    if mixed:
        notes.append("mixed_version")
    if status == "unsupported_revision":
        notes.append("unsupported_revision")
    if freshness_unknown:
        notes.append("unknown_freshness")
    if incoherent_snapshot:
        notes.append("incoherent_snapshot")
    fmt = "%Y-%m-%dT%H:%M:%SZ"
    return {
        "schema_version": 1, "source": "synthetic",
        "window": {"start_utc": start.strftime(fmt), "end_utc": end.strftime(fmt)},
        "plugin": {"version": version, "measurement_revision": revision},
        "coverage": {"status": status, "cadence_seconds": cadence,
                     "expected_intervals": expected, "valid_intervals": valid,
                     "reset_count": resets, "gap_count": expected - valid - resets,
                     "freshness": "verified" if len(samples) == expected + 1 else "unknown"},
        "metrics": metrics, "notes": notes,
    }

def unique_object(pairs):
    obj = dict(pairs)
    require(len(obj) == len(pairs))
    return obj

def main():
    try:
        # Input is synthetic only. Reject unknown keys/duplicates and do not echo it.
        data = json.load(sys.stdin, object_pairs_hook=unique_object)
        print(json.dumps(report(data), allow_nan=False, sort_keys=True))
    except (ValueError, TypeError, OverflowError):
        print("Invalid synthetic snapshot input", file=sys.stderr)
        return 2
    return 0

if __name__ == "__main__":
    sys.exit(main())
