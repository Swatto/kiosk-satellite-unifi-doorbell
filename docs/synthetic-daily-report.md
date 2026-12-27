# Local daily playback report (synthetic prototype)

This stdlib-only prototype deliberately has no Home Assistant/Prometheus
connection, uploads, credentials, or real data. Run tests with
`python3 tools/test_daily_report.py`; a synthetic input JSON passed to
`python3 tools/daily_report.py` on stdin emits a fixed output schema on stdout.

Input fields: `source: "synthetic"`, `date_utc` (YYYY-MM-DD), integer
`cadence_seconds` (a divisor of 86400, at least 60), and sorted `samples`.
Each snapshot has `timestamp_utc` (YYYY-MM-DDTHH:MM:SSZ), `plugin_version`
(release or rc), `measurement_revision` (from metrics_schema), `fresh`
(true, false, or null), and `values` (only the exact keys in COUNTERS and
metrics_uptime_s). Omitted/null readings are unknown, not zero. Unknown keys
are rejected rather than echoed. This is a normalized fixture contract, not
a Prometheus API format.

A day is [00:00 UTC, next 00:00 UTC); both boundary observations are
required, so a five-minute cadence needs 289 snapshots for 288 intervals.
All intervals must have valid, fresh, coherent endpoints from one version
and schema before daily counts or the latency mean are emitted. Counter
decreases or uptime discontinuity invalidate intervals, and gaps are not
interpolated. Impossible cumulative outcome vectors are also unavailable. A
request started before midnight may complete within the report day; daily
outcome counts need not be bounded by that day’s starts. The mean is derived from the delta of successful startup
latency sum divided by the delta of first-frame success count; no samples
means null. This does not measure physical display latency, a percentile, or
successful reconnects. Retry schedules and terminal startup timeouts retain
their specific meanings.

Future local HA adapter: explicitly allowlist the exact installed HA IDs
corresponding to these numeric plugin entity keys, map to the normalized
contract without forwarding labels, and exclude other HA metadata and
viewer/stream/doorbell/microphone/lock state. Keep collection private and
authenticated. A scrape timestamp is not source freshness; the adapter must
establish coherent snapshots and measurement revision, version and uptime
continuity before setting fresh=true. If that cannot be established, leave
the fields unavailable rather than infer a count. ESPHome float precision
and asynchronous HA updates must be checked before using real readings.
Do not upload real reports: aggregate activity still carries privacy risk,
and an authorized destination, privacy scope, access and retention policy
are needed separately. No production exporter is included.
