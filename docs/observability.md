# Local playback observability (schema 1)

**Off by default.** Enable **Local playback metrics** in Advanced plugin
settings or in native setup under Local diagnostics. The plugin publishes only
read-only numeric readings through the existing SDK 1 `entities` capability.
They appear on the Kiosk plugin page and can reach Home Assistant only through
the host's existing ESPHome/native entity configuration. No new dependency,
network client, logging, API key, writable entity or external service is added.
Opt-out stops collection immediately and requests withdrawal of these ten readings
on a background worker; host errors may delay or prevent withdrawal. It does
not delete prior HA history.
The original `viewer_open` and `stream_ready` sensors are unchanged.

These are local performance counters, not a doorbell event log. Nevertheless,
local counter changes can reveal viewer activity. Keep them on your trusted LAN
and choose local recorder retention accordingly. Do not send raw samples, the
two binary sensors, or fine-grained history outside the LAN.

## Measurement contract

A logical startup begins when a configured **Open Protect doorbell** request
creates a new viewer request, before the host creates its native view. Duplicate
show, setup-only requests, surface recreation on the same request, codec fallback
and reconnects do not create another startup. The first currently acknowledged
decoded video frame submitted to the active Android surface marks success;
latency includes host overlay creation, API, TLS, RTSP, decoding, retries before
readiness and UI acknowledgement. It measures **not** screen presentation,
doorbell press time, physical pixels, or actual human viewing. A stale callback
from a closed/replaced surface or viewer cannot mark a new startup ready.

A startup can have one initial outcome: success, terminal failure or cancellation
before readiness. Closing after success/failure does not increment cancellations.
A native view destroyed without logical closure may be recreated by the host;
that request remains pending until it is completed, replaced or closed.
A terminal playback failure after first success is counted separately and cannot
retroactively turn the successful startup into a failed startup. A retry schedule
accepted by the active viewer is counted even if later canceled. An error that
schedules a retry is not counted as a terminal failure. A terminal startup socket
timeout is a subset of startup failures; codec stall, HTTP rejection and TLS
failure are not socket timeouts.

All readings start at known zero except the schema identifier (`1`). Counters
are cumulative within an enabled plugin session, not across restart, update,
or disable/re-enable; monotonic uptime resets as well. A logical startup still
in progress at process death has no outcome recorded. Missing/unknown/unavailable
readings are not zero. Older hosts lacking sensor publication provide no such
readings; playback continues normally.

| SDK key | Meaning | Unit / state class |
| --- | --- | --- |
| `metrics_schema` | Reading contract version (`1`) | none |
| `metrics_uptime_s` | Monotonic seconds since telemetry enabled, refreshed every 5 minutes | s / measurement |
| `playback_attempts` | New logical configured viewer requests | total_increasing |
| `playback_ready` | Initial successful startups | total_increasing |
| `playback_failed` | Initial terminal failures, including host overlay rejection | total_increasing |
| `playback_timeout` | Initial terminal socket timeout subset | total_increasing |
| `playback_cancelled` | Starts canceled before readiness | total_increasing |
| `playback_retry_scheduled` | Accepted retry-scheduling notifications for active request | total_increasing |
| `playback_failed_after_ready` | Terminal failures after first success, once per request | total_increasing |
| `playback_ready_ms_sum` | Sum of successful monotonic startup latencies | ms / total_increasing |

Counters update in memory at logical transitions. Only the complete snapshot is
published at enable and every five minutes thereafter, with uptime last as a
coarse freshness marker. An incomplete failed publication does not advance
heartbeat. No publication is triggered by viewer activity. There is no per-frame instrumentation,
retained event log, or wall-clock timestamp. The SDK coalesces updates, so the
readings may briefly be from different snapshots: wait for heartbeat, allow
SDK delivery to settle, and check a consistent sample. Never use them as a transaction
or reconstruct a single event. The session owns one timer thread, ten counters and
one active logical request; disabling cancels the timer, stopping cancels it
without publishing into the revoked host. ESPHome transports numeric readings
with float precision, so long-lived large totals have rounding; compare bounded
window deltas and do not claim millisecond-level precision for large totals.

## Local read path (proposal; not configured by this plugin)

1. Enable Kiosk Satellite ESPHome and native entities only for your local HA
   connection, then opt in to these readings. Verify the actual entity IDs in HA
   via the device's entity list. Rename or explicitly include only the ten keys
   above; do not rely on a wildcard, prefix, or domain. SDK object IDs and final
   HA entity IDs can differ. The existing binary viewer readings are excluded
   from this proposed export path.
2. If using a local Prometheus collector, the [HA Prometheus integration](https://www.home-assistant.io/integrations/prometheus/)
   serves `/api/prometheus`; entity filtering is unrestricted by default. Add
   only the ten exact observed entity IDs to `prometheus.filter.include_entities`
   after reviewing any existing integration configuration. Keep authentication
   enabled; keep credentials in the local collector's secret store, use normal
   TLS verification, and restrict collector/endpoint access to the trusted LAN.
   Do not expose the HA port, scrape endpoint or collector publicly. HA includes
   auxiliary process and inventory/info metrics even with entity filters: **the
   raw exporter response is not a privacy boundary and must not be forwarded**.
   In the local collector, retain only the ten approved numeric series with exact
   matching entity IDs; strip identity/location labels before any future export.
   Never export HA state payloads, recorder rows, labels or credentials.
3. Poll locally at an interval appropriate for the five-minute heartbeat. Treat
   telemetry as stale if uptime is missing/unavailable or hasn't changed for
   15 minutes; the scrape endpoint being reachable does not prove the kiosk is
   reporting. Check schema `1`, all required known states and changing uptime.
   Counter decrease, uptime reset or a gap means a new/incomplete observation
   session: use only continuous valid segments and flag partial coverage.
   Do not invent zero during gaps or combine noncontemporaneous states.
4. Queries use deltas of cumulative counters over complete valid windows.
   Startup success rate = Δready / (Δready + Δfailed), excluding cancellations
   and unresolved startups; expose cancellation and attempts separately. Mean
   successful startup latency = Δlatency_ms_sum / Δready. If denominator is
   zero, return no data. This version intentionally supplies only mean latency
   and counts, **not p95**; a percentile needs additional histogram buckets or
   a separate controlled pilot sample. Compare equivalent hardware, firmware,
   stream quality and test windows before attributing performance changes.

The host supports local publication and exclusions under the public
[SDK publishing contract](https://github.com/jxlarrea/kiosk-satellite-plugin-hello-world/blob/main/docs/entities.md).
No HA configuration, collector, account, endpoint, credential, upload, or external
telemetry destination is created by this change.

## Future aggregate-only export acceptance gate (not implemented)

Before approving any off-LAN destination, test the export pipeline locally with
synthetic metrics only. Use two fixed, coarse windows (e.g. daily) containing
known series, plus a missing heartbeat interval and a simulated counter reset.
Prove that:

- The valid aggregate matches known attempted/success/failure/cancel/retry totals
  and mean successful startup latency, including zero vs undefined denominators.
- An incomplete/stale/reset window reports missing/partial coverage, not false
  zero. Reject a mismatched schema and impossible counter relationships.
- A deliberately supplied mock extra entity, lock state, raw doorbell event,
  camera address, URL/token, audio/image, precise event timestamp and location
  label cannot reach the output; fail the test on any extra field. The only
  allowed output is a fixed coarse period, schema, aggregate numeric counts,
  optional mean, and a coarse coverage indicator. No per-event or per-device
  label, raw uptime samples or event times leave the LAN.
- The scraper remains local, read-only and allowlisted; no external endpoint is
  contacted in the test. Review the destination, credentials, permissions,
  masking, retention and deletion before separately authorizing an actual export.

The Android synthetic fixture verifies logical success/retry/cancel/terminal TLS
failure while the JVM tests cover reset, stale heartbeat, missing values, host
compatibility and stale logical request callbacks. A real device pilot must still
verify registered readings, heartbeat/historical freshness, opt-out and resource
cost compared to baseline; APK compilation or synthetic rendering does not prove
physical presentation or actual HA behavior.
