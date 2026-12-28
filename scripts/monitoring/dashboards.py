#!/usr/bin/env python3
"""Writes the Grafana dashboards in infra/grafana/dashboards.

A Grafana dashboard is several hundred lines of JSON, mostly repeated layout.
This file holds only what matters: which question each panel answers and its
Prometheus query.

  scripts/monitoring/dashboards.py           write the JSON files (make dashboards)
  scripts/monitoring/dashboards.py --check   fail if they are not up to date

Then open http://localhost:3000; Grafana picks up changed files in ~10 s.
Python standard library only.
"""
import json
import pathlib
import sys

OUT = pathlib.Path(__file__).resolve().parents[2] / "infra/grafana/dashboards"

# Colors in a fixed order, chosen to stay distinguishable for color-blind
# readers on Grafana's dark background. Red, amber and green only mean state.
SERIES = ["#338ced", "#e76624", "#00a888", "#d28e05", "#e24d8b", "#0aac23", "#9887ef", "#eb6263"]
# These names have the same color on every panel they appear in.
ENTITY = {"core_platform": 0, "location_gateway": 1, "rate_limit_service": 2, "redis:6379": 0, "redis-ratelimit:6379": 1}
GOOD, WARN, BAD = "#0aac23", "#d28e05", "#d64545"

RATE = "[$__rate_interval]"


def _panel(kind, title, why, queries, unit, width, height):
    return {
        "type": kind, "title": title, "description": why,
        "datasource": {"type": "prometheus", "uid": "prometheus"},
        "_size": (width, height),
        "targets": [{"refId": chr(65 + i), "expr": q, "legendFormat": legend or "__auto", "range": kind != "stat", "instant": kind == "stat"}
                    for i, (legend, q) in enumerate(queries)],
        "fieldConfig": {"defaults": {"unit": unit, "min": 0}, "overrides": []},
    }


def graph(title, why, *queries, unit="short", width=12, limit=None):
    """Lines over time. limit draws a dashed line where the alert or the hard limit is."""
    p = _panel("timeseries", title, why, queries, unit, width, 8)
    d = p["fieldConfig"]["defaults"]
    d["custom"] = {"lineWidth": 2, "fillOpacity": 0, "showPoints": "never", "spanNulls": False}
    d["color"] = {"mode": "palette-classic"}
    fixed = [legend for legend, _ in queries if legend and "{{" not in legend]
    colors = [(i, legend) for i, legend in enumerate(fixed)] or [(i, name) for name, i in ENTITY.items()]
    for i, legend in colors:   # named series keep their color whatever else is shown
        p["fieldConfig"]["overrides"].append({"matcher": {"id": "byName", "options": legend}, "properties": [
            {"id": "color", "value": {"mode": "fixed", "fixedColor": SERIES[i]}}]})
    if limit is not None:
        d["custom"]["thresholdsStyle"] = {"mode": "dashed"}
        d["thresholds"] = {"mode": "absolute", "steps": [{"color": "transparent", "value": None}, {"color": BAD, "value": limit}]}
    p["options"] = {"legend": {"displayMode": "list", "placement": "bottom", "showLegend": len(queries) > 1 or not fixed},
                    "tooltip": {"mode": "multi", "sort": "desc"}}
    return p


def stat(title, why, query, unit="short", width=4, warn=None, bad=None, words=None, low=None):
    """One number, colored by state when limits are given (low: bad below it); or a word for each value."""
    p = _panel("stat", title, why, [("", query)], unit, width, 4)
    d = p["fieldConfig"]["defaults"]
    d["noValue"] = "no data"
    steps = [{"color": "text", "value": None}]   # also the color of "no data", which is not good news
    if warn is not None or bad is not None:
        steps.append({"color": GOOD, "value": 0})
    steps += [{"color": c, "value": v} for c, v in ((WARN, warn), (BAD, bad)) if v is not None]
    if low is not None:
        steps = [{"color": BAD, "value": None}, {"color": GOOD, "value": low}]
    d["thresholds"] = {"mode": "absolute", "steps": steps}
    if words:
        d["mappings"] = [{"type": "value", "options": {v: {"text": text, "color": color} for v, (text, color) in words.items()}}]
    p["options"] = {"colorMode": "value", "graphMode": "none", "reduceOptions": {"calcs": ["lastNotNull"]}, "textMode": "auto"}
    return p


def updown(title, why, query, legend, width=24):
    """UP / DOWN per component, in words as well as color."""
    p = _panel("stat", title, why, [(legend, query)], "none", width, 6)
    d = p["fieldConfig"]["defaults"]
    d["mappings"] = [{"type": "value", "options": {"0": {"text": "DOWN", "color": BAD}, "1": {"text": "UP", "color": GOOD}}}]
    p["options"] = {"colorMode": "background", "graphMode": "none", "reduceOptions": {"calcs": ["lastNotNull"]}, "textMode": "value_and_name"}
    return p


def dashboard(uid, title, *panels):
    x = y = row = 0
    placed = []
    for i, p in enumerate(panels):
        p = dict(p)
        w, h = p.pop("_size")
        if x + w > 24:
            x, y, row = 0, y + row, 0
        placed.append({**p, "id": i + 1, "gridPos": {"x": x, "y": y, "w": w, "h": h}})
        x, row = x + w, max(row, h)
    return {
        "uid": uid, "title": title, "tags": ["uber-platform"], "schemaVersion": 41, "editable": False,
        "timezone": "browser", "refresh": "10s", "time": {"from": "now-30m", "to": "now"}, "graphTooltip": 1,
        "links": [{"type": "dashboards", "title": "Dashboards", "tags": ["uber-platform"], "asDropdown": True, "includeVars": False, "keepTime": True}],
        "panels": placed,
    }


EDGE = 'envoy_http_conn_manager_prefix="ingress_http"'
CORE_TIME = 'sum by (le) (rate(http_server_requests_seconds_bucket{job="core-platform"}' + RATE + '))'

# The goals themselves are in infra/prometheus/alerts.yml, group service-goals.
GOALS = [("login", "Login", "99.5 % of the calls get no error from us", 5), ("booking", "Booking", "99.5 % get no error from us and an answer within 1 s", 5),
         ("dispatch", "Dispatch", "99 %: somebody looks for a driver within 1 s", 5),
         ("live_position", "Live position", "99.5 % of the positions are taken and passed on", 5), ("payment", "Payment", "99 % are decided within a minute", 4)]

DASHBOARDS = {
    "overview": dashboard("overview", "1. Overview: is everything all right?",
        stat("Alerts firing", "Details: http://localhost:9093. What people notice of it: dashboard 11, Service goals", 'count(ALERTS{alertstate="firing"}) or vector(0)', bad=1),
        stat("Traffic", "Requests per second: all traffic through Envoy", f'sum(rate(envoy_http_downstream_rq_xx{{{EDGE}}}{RATE}))', "reqps"),
        stat("Failing (5xx)", "Share of requests that failed on our side",
             f'(sum(rate(envoy_http_downstream_rq_xx{{{EDGE},envoy_response_code_class="5"}}{RATE})) or vector(0)) / (sum(rate(envoy_http_downstream_rq_xx{{{EDGE}}}{RATE})) > 0) or vector(0)',
             "percentunit", warn=0.01, bad=0.05),
        stat("Response p95", "95 of 100 requests to core-platform are faster than this", f"histogram_quantile(0.95, {CORE_TIME})", "s", warn=0.5, bad=1),
        stat("Open WebSockets", "Phones connected right now, all gateway pods", "sum(gateway_ws_connections)"),
        stat("Redis memory", "At 100% every write fails (nothing is evicted)",
             'redis_memory_used_bytes{instance="redis:6379"} / redis_memory_max_bytes{instance="redis:6379"}', "percentunit", warn=0.7, bad=0.85),
        updown("Components", "Whether each one answers Prometheus. core-platform and location-gateway are DOWN until you run make core-run / make gateway-run",
               "min by (job) (up)", "{{job}}"),
        graph("Requests by result", "2xx worked, 4xx the app's mistake (or rate limited), 5xx our mistake",
              *[(f"{c}xx", f'sum(rate(envoy_http_downstream_rq_xx{{{EDGE},envoy_response_code_class="{c}"}}{RATE}))') for c in (2, 4, 5)], unit="reqps"),
        graph("Memory of our services", "A line that only ever climbs is a leak",
              ("core-platform heap", 'sum(jvm_memory_used_bytes{area="heap"})'),
              ("location-gateway", 'sum(process_resident_memory_bytes{job="location-gateway"})'), unit="bytes")),

    "edge": dashboard("edge", "2. Edge (Envoy)",
        graph("Response time by service", "p99 as Envoy sees it, including the network; REST requests are cut off at 2.5 s",
              ("{{envoy_cluster_name}}", f'histogram_quantile(0.99, sum by (le, envoy_cluster_name) (rate(envoy_cluster_upstream_rq_time_bucket{RATE})))'), unit="ms"),
        graph("Requests in flight", "Envoy lets at most 256 through to core-platform (192 logged in + 64 login)",
              ("{{envoy_cluster_name}}", "sum by (envoy_cluster_name) (envoy_cluster_upstream_rq_active)")),
        graph("Refused at the edge", "Turned away before they reached a service",
              ("bad or missing token (401)", f"sum(rate(envoy_http_jwt_authn_denied{{{EDGE}}}{RATE}))"),
              ("per-address flood limit (429)", f"sum(rate(envoy_http_local_rate_limit_rate_limited{RATE}))"),
              ("global limit (429)", f"sum(rate(envoy_cluster_ratelimit_over_limit{RATE})) or vector(0)"),
              ("circuit breaker (503)", f"sum(rate(envoy_cluster_upstream_rq_active_overflow{RATE}))"),
              ("too many new connections at once (503)", f"sum(rate(envoy_cluster_upstream_rq_pending_overflow{RATE}))"), unit="reqps"),
        graph("Pods found", "Backends Envoy can send requests to",
              ("{{envoy_cluster_name}}", "sum by (envoy_cluster_name) (envoy_cluster_membership_healthy)"), width=6),
        graph("Pods ejected", "Taken out for 30 s after 5 failed connections in a row",
              ("{{envoy_cluster_name}}", "sum by (envoy_cluster_name) (envoy_cluster_outlier_detection_ejections_active)"), width=6),
        graph("Sent to another pod", "Tried again elsewhere because the first pod was gone, stopping or full; normal for a moment during a deploy",
              ("{{envoy_cluster_name}}", f"sum by (envoy_cluster_name) (rate(envoy_cluster_upstream_rq_retry{RATE}))"), unit="reqps"),
        graph("Open client connections", "Capped at 60,000 per Envoy", ("connections", f"sum(envoy_http_downstream_cx_active{{{EDGE}}})")),
        graph("Let through because the rate limiter was down", "Should be 0: limits fail open so that rides go on",
              ("requests", f"sum(rate(envoy_cluster_ratelimit_failure_mode_allowed{RATE})) or vector(0)"), unit="reqps")),

    "core": dashboard("core-platform", "3. core-platform (Spring Boot)",
        graph("Response time", "p50 is the typical request, p99 the slowest 1%",
              *[(f"p{int(q * 100)}", f"histogram_quantile({q}, {CORE_TIME})") for q in (0.5, 0.95, 0.99)], unit="s", limit=1),
        graph("Requests by endpoint", "The URL pattern, never the ID in it",
              ("{{method}} {{uri}}", f'topk(8, sum by (method, uri) (rate(http_server_requests_seconds_count{{job="core-platform"}}{RATE})))'), unit="reqps"),
        graph("Database pool", "20 connections; waiting requests get 503 after 2 s",
              ("in use", "sum(hikaricp_connections_active)"), ("idle", "sum(hikaricp_connections_idle)"),
              ("waiting", "sum(hikaricp_connections_pending)"), limit=20),
        graph("Requests at a time", "The limit moves by itself: up while answers are in time, down when they are late (192 and 64 at most)",
              ("in work: {{kind}}", "sum by (kind) (requests_taken)"), ("limit: {{kind}}", "sum by (kind) (requests_limit)")),
        graph("Refused by the app", "503 at once instead of an answer nobody waits for any more, new rides first; for some seconds after a start that is normal",
              ("{{kind}}", f"sum by (kind) (rate(requests_refused_total{RATE}))"), unit="reqps"),
        stat("Log lines lost", "Dropped in the last hour, because they came faster than they could be written", "sum(increase(log_lines_lost_total[1h]))", width=6, warn=1),
        graph("Errors", "Requests answered with 5xx, by exception",
              ("{{exception}} {{status}}", f'sum by (exception, status) (rate(http_server_requests_seconds_count{{job="core-platform",status=~"5.."}}{RATE}))'), unit="reqps"),
        graph("Java heap", "Falls back after each garbage collection; the limit is what the JVM may use",
              ("used", 'sum(jvm_memory_used_bytes{area="heap"})'), ("limit", 'sum(jvm_memory_max_bytes{area="heap"} > 0)'), unit="bytes"),
        graph("Garbage collection pauses", "Seconds paused per second", ("pause", f"sum(rate(jvm_gc_pause_seconds_sum{RATE}))"), unit="percentunit"),
        graph("Password hashing", "Argon2id is slow on purpose; busy means a login was refused with 503",
              ("{{operation}}", f"sum by (operation) (rate(auth_password_operations_total{RATE}))"),
              ("refused: busy", f"sum(rate(auth_password_busy_total{RATE}))"), unit="ops"),
        stat("Redis circuit breaker", "0 closed (normal), 1 open (Redis is failing), 2 testing", "max(redis_circuit_state)", bad=1, width=6),
        stat("Map service circuit breaker", "0 closed (normal), 1 open (OSRM is failing: all routes are estimates), 2 testing",
             "max(osrm_circuit_state)", bad=1, width=6),
        stat("On-duty keys renewed", "How long ago; after 5 minutes without it every driver falls off the map",
             "time() - max(driver_presence_renewed_seconds)", "s", width=6, warn=90, bad=180),
        stat("Stuck virtual threads", "Times a virtual thread blocked its carrier thread, last hour",
             "sum(increase(jvm_threads_virtual_pinned_seconds_count[1h]))", width=6, warn=10),
        graph("Routes by result", "road: from the map. no_route: there is none. All others are estimates from the straight line",
              ("{{result}}", f"sum by (result) (rate(route_lookups_seconds_count{RATE}))"), unit="reqps"),
        graph("Time per route", "The map service gets 150 ms, then an estimate answers",
              *[(f"p{int(q * 100)}", f"histogram_quantile({q}, sum by (le) (rate(route_lookups_seconds_bucket{RATE})))") for q in (0.5, 0.95, 0.99)], unit="s", limit=0.25),
        graph("Decisions about drivers", "By ops, per hour; each one is in admin_audit_log",
              ("{{action}}", "sum by (action) (increase(driver_kyc_decisions_total[1h]))"))),

    "gateway": dashboard("location-gateway", "4. location-gateway (Go)",
        stat("Open WebSockets", "On all pods", "sum(gateway_ws_connections)", width=6),
        stat("Capacity used", "Of WS_MAX_CONNECTIONS, fullest pod", "max(gateway_ws_connections / gateway_ws_connections_max)", "percentunit", width=6, warn=0.7, bad=0.85),
        stat("Goroutines", "About 2 per socket; growing without sockets is a leak", 'sum(go_goroutines{job="location-gateway"})', width=6),
        stat("Signing keys loaded", "1 yes, 0 no: nobody can connect", "min(gateway_signing_keys_loaded)", width=6),
        graph("Messages from apps", "ack: accepted; otherwise the error code the app got",
              ("{{result}}", f"sum by (result) (rate(gateway_ws_messages_total{RATE})) > 0"), unit="ops"),
        graph("Time to store a driver's location", "Speed check and H3 cell move in Redis, one round trip; the gateway gives up after 500 ms",
              ("p50", f"histogram_quantile(0.5, sum by (le) (rate(gateway_location_store_seconds_bucket{RATE})))"),
              ("p99", f"histogram_quantile(0.99, sum by (le) (rate(gateway_location_store_seconds_bucket{RATE})))"), unit="s"),
        graph("Locations stored and refused", "impossible moves: faster than 200 km/h since the last position (fake or broken GPS); not online: the shift has not started, or the driver is suspended; not stored: Redis did not answer",
              ("stored", f'sum(rate(gateway_ws_messages_total{{result="ack"}}{RATE}))'),
              ("impossible moves", f'sum(rate(gateway_ws_messages_total{{result="IMPOSSIBLE_MOVE"}}{RATE}))'),
              ("driver not online", f'sum(rate(gateway_ws_messages_total{{result="NOT_ONLINE"}}{RATE}))'),
              ("not stored", f'sum(rate(gateway_ws_messages_total{{result="UNAVAILABLE"}}{RATE}))'), unit="ops"),
        graph("Positions for Kafka", "sent; dropped: the oldest, because the buffer was full; failed: refused by Kafka, or the pod stopped first",
              *[(r, f'sum(rate(gateway_kafka_positions_total{{result="{r}"}}{RATE}))') for r in ("sent", "dropped", "failed")], unit="ops"),
        graph("Kafka behind", "How long the oldest position that Kafka has not confirmed has been waiting, slowest pod; normally under a second",
              ("oldest position", "max(gateway_kafka_behind_seconds)"), unit="s", limit=10),
        graph("Calls from core-platform", "Ride offers, trip updates and tracking over gRPC; OFFLINE: the user is not on this pod (any more)",
              ("{{method}} {{result}}", f"sum by (method, result) (rate(gateway_grpc_calls_total{RATE})) > 0"), unit="ops"),
        graph("Drivers' positions for their riders", "How they reached the rider; failed: Redis did not answer, or the rider's pod does not listen",
              *[(r.replace("_", " "), f'sum(rate(gateway_tracking_positions_total{{result="{r}"}}{RATE}))') for r in ("same_pod", "other_pod", "rider_offline", "failed")], unit="ops"),
        graph("Connection attempts", "accepted, or why it was refused",
              ("{{result}}", f"sum by (result) (rate(gateway_ws_handshakes_total{RATE})) > 0"), unit="ops"),
        graph("Closed sockets by code", "1001 restart, 1008 misbehaving or too slow (see the next panel), 4001 token expired, 4002 replaced, 4003 logged out everywhere, none lost",
              ("{{code}}", f"sum by (code) (rate(gateway_ws_closed_total{RATE})) > 0"), unit="ops"),
        graph("Slow phones, floods and registry errors", "Sockets closed because the phone stopped reading (BUFFER_FULL); frames over the rate limit; failed Redis updates",
              ("sockets closed: phone too slow", f"sum(rate(gateway_ws_buffer_full_total{RATE}))"),
              ("frames over the limit", f"sum(rate(gateway_ws_frames_rate_limited_total{RATE}))"),
              ("registry errors", f"sum(rate(gateway_registry_errors_total{RATE}))"), unit="ops"),
        graph("Memory", "About 14 KB per idle socket", ("resident", 'sum(process_resident_memory_bytes{job="location-gateway"})'), unit="bytes"),
        graph("CPU", "1 = one full core", ("cores", f'sum(rate(process_cpu_seconds_total{{job="location-gateway"}}{RATE}))'), unit="short")),

    "data": dashboard("data-stores", "5. PostgreSQL, PgBouncer and Redis",
        graph("Postgres connections", "The server allows 200; PgBouncer takes 45 of them at most, and 10 of its copy",
              ("{{state}}", "sum by (state) (pg_stat_activity_count) > 0")),
        graph("Postgres transactions", "Per second, all databases",
              ("committed", f"sum(rate(pg_stat_database_xact_commit{RATE}))"), ("rolled back", f"sum(rate(pg_stat_database_xact_rollback{RATE}))"), unit="ops"),
        graph("Postgres cache hits", "Share of blocks found in memory; well below 99% means slow disk reads",
              ("hit ratio", f'sum(rate(pg_stat_database_blks_hit{{datname="uber_core"}}{RATE})) / (sum(rate(pg_stat_database_blks_hit{{datname="uber_core"}}{RATE})) + sum(rate(pg_stat_database_blks_read{{datname="uber_core"}}{RATE})) > 0)'), unit="percentunit"),
        graph("Longest open transaction", "Alert at 60 s: it holds locks and a pooled connection",
              ("{{datname}}", 'max by (datname) (pg_stat_activity_max_tx_duration{state=~"active|idle in transaction"})'), unit="s", limit=60),
        graph("PgBouncer: requests waiting for a connection", "Should stay 0",
              ("waiting", "sum(pgbouncer_pools_client_waiting_connections)")),
        graph("PgBouncer: real Postgres connections", "At most 40 + 5 in reserve (infra/pgbouncer.ini has the rule)",
              ("busy", "sum(pgbouncer_pools_server_active_connections)"), ("idle", "sum(pgbouncer_pools_server_idle_connections)"), limit=45),
        graph("Redis memory", "redis: sessions, locks, sockets (512 MB). redis-ratelimit: counters (64 MB)",
              ("{{instance}}", "redis_memory_used_bytes"), unit="bytes"),
        graph("Redis commands", "Per second", ("{{instance}}", f"sum by (instance) (rate(redis_commands_processed_total{RATE}))"), unit="ops"),
        graph("Redis lookups", "Hits found a key, misses did not",
              ("hits", f'sum(rate(redis_keyspace_hits_total{{instance="redis:6379"}}{RATE}))'), ("misses", f'sum(rate(redis_keyspace_misses_total{{instance="redis:6379"}}{RATE}))'), unit="ops"),
        graph("Evicted keys", "Must be 0 on the app's Redis", ("{{instance}}", f"sum by (instance) (rate(redis_evicted_keys_total{RATE}))"), unit="ops"),
        stat("Newest copy of the database", "One every day", 'min(backup_age_seconds{what="taken"})', "s", width=4, warn=25 * 3600, bad=26 * 3600),
        stat("Last restored", "Each copy is restored into an empty database, to see that it works", 'min(backup_age_seconds{what="restored"})', "s", width=4, warn=25 * 3600, bad=27 * 3600),
        stat("Changes since then are saved", "As they happen", 'max(pg_replication_slots_active{slot_name="backup"}) or vector(0)', width=4, words={"0": ("no", BAD), "1": ("yes", GOOD)}),
        graph("Room on the disk", "Postgres, its copy, the backups and Kafka share it: without room all of them stop. Alerts at 15% and 5%",
              ("free", "min(disk_free_bytes / disk_total_bytes)"), unit="percentunit", limit=0.15)),

    "kafka": dashboard("kafka", "6. Kafka",
        stat("Brokers", "1 locally", "max(kafka_brokers)", width=6),
        stat("Partitions missing copies", "Should be 0", "sum(kafka_topic_partition_under_replicated_partition)", width=6, bad=1),
        stat("Messages waiting", "All consumer groups together", "sum(kafka_consumergroup_lag) or vector(0)", width=6, warn=1000, bad=10000),
        stat("Topics", "Without Kafka's own", 'count(kafka_topic_partitions{topic!~"__.*"})', width=6),
        graph("Messages written per topic", "driver.location from the Go gateway; trip.events from the outbox; .DLT: what nobody could process",
              ("{{topic}}", f'sum by (topic) (rate(kafka_topic_partition_current_offset{{topic!~"__.*"}}{RATE}))'), unit="ops"),
        graph("Consumer lag", "Messages written but not yet processed; growing means the consumer is too slow or stopped",
              ("{{consumergroup}} {{topic}}", "sum by (consumergroup, topic) (kafka_consumergroup_lag)"), limit=10000)),

    "prices": dashboard("prices", "7. Prices and surge",
        stat("Surge is calculated", "No: positions are missing or the last round is over 2 minutes old, and every price is normal",
             "min(surge_active)", width=6, words={"0": ("no", WARN), "1": ("yes", GOOD)}),
        stat("Highest surge now", "1 = the normal price; the law allows at most 2", "max(surge_max)", width=6, warn=1.5, bad=2),
        stat("Hexagons above the normal price", "Of about 0.74 km² each", "max(surge_hexagons)", width=6),
        stat("Prices per second", "Asked by riders", f"sum(rate(pricing_quotes_total{RATE}))", "reqps", width=6),
        graph("Highest surge by city", "Moves by at most 0.2 every 30 s; dashed: the legal limit",
              ("{{city}}", "max by (city) (surge_max)"), limit=2),
        graph("Prices", "How many riders saw a raised price",
              ("normal", f'sum(rate(pricing_quotes_total{{surge="no"}}{RATE}))'), ("with surge", f'sum(rate(pricing_quotes_total{{surge="yes"}}{RATE}))'), unit="reqps"),
        graph("Driver positions read for surge", "old: more than 2 minutes, not used; unreadable: another format than expected; not stored: Redis did not answer",
              *[(r.replace("_", " "), f'sum(rate(surge_positions_total{{result="{r}"}}{RATE}))') for r in ("stored", "old", "unreadable", "not_stored")], unit="ops"),
        graph("Where routes come from", "waited: another request was already asking for the same trip. Only a miss asks the map service",
              *[(r, f'sum(rate(route_cache_total{{result="{r}"}}{RATE}))') for r in ("memory", "waited", "redis", "miss")], unit="reqps")),

    "trips": dashboard("trips", "8. Trips and dispatch",
        stat("Looking for a driver", "Trips without a driver right now", "max(trips_searching)"),
        stat("On the road", "Trips with a driver that have not ended", "max(trips_riding)"),
        stat("Found nobody", "Share of the bookings of the last 10 minutes that ended because no driver came",
             '(sum(increase(trips_changes_total{reason="no_driver_found"}[10m])) or vector(0)) / (sum(increase(trips_changes_total{status="requested"}[10m])) > 0) or vector(0)',
             "percentunit", warn=0.2, bad=0.5),
        stat("Oldest event not sent", "How long a change of a trip has been waiting for Kafka; normally under a second",
             "max(outbox_oldest_waiting_seconds)", "s", warn=10, bad=60),
        stat("Nobody searches for", "How long the longest waiting trip should have been looked at; normally 0", "max(dispatch_overdue_seconds)", "s", warn=15, bad=30),
        stat("Dead letters (1 h)", "Records nobody could process. After the reason is fixed: make dlt-replay TOPIC=trip.events",
             'sum(increase(kafka_topic_partition_current_offset{topic=~".+[.]DLT"}[1h])) or vector(0)', bad=1),
        graph("Trips", "Bookings and what became of them",
              ("booked", f'sum(rate(trips_changes_total{{status="requested"}}{RATE}))'), ("driver found", f'sum(rate(trips_changes_total{{status="driver_assigned"}}{RATE}))'),
              ("completed", f'sum(rate(trips_changes_total{{status="completed"}}{RATE}))'),
              ("cancelled by somebody", f'sum(rate(trips_changes_total{{status="cancelled",reason!="no_driver_found"}}{RATE}))'),
              ("no driver found", f'sum(rate(trips_changes_total{{reason="no_driver_found"}}{RATE}))'), unit="ops"),
        graph("Time until a driver has accepted", "From the booking; after 3 minutes the search ends",
              ("half of the riders wait less than", f"histogram_quantile(0.5, sum by (le) (rate(trips_time_to_driver_seconds_bucket{RATE})))"),
              ("9 of 10", f"histogram_quantile(0.9, sum by (le) (rate(trips_time_to_driver_seconds_bucket{RATE})))"), unit="s"),
        graph("Offers to drivers", "taken: another trip was faster; not reached: no connection to the phone; expired: no answer in 15 s",
              *[(r.replace("_", " "), f'sum(rate(dispatch_offers_total{{result="{r}"}}{RATE}))') for r in ("made", "accepted", "declined", "expired", "taken", "not_reached")], unit="ops"),
        graph("Searches", "allowed: how many searches one pod may do at once, normally 50. Few: searches fail, or the pod has just started",
              ("allowed at once, the most careful pod", "min(dispatch_allowed)"), ("trips without a driver", "max(trips_searching)")),
        graph("Booking requests", "repeated: the app asked again and got the same trip; the others were refused",
              *[(r.replace("_", " "), f'sum(rate(trips_bookings_total{{result="{r}"}}{RATE}))') for r in ("created", "repeated", "trip_active", "quote_used", "key_reused")], unit="reqps"),
        graph("Calls to the gateway that failed", "Offers and news that did not arrive on a phone because the gateway did not answer",
              *[(m, f'sum(rate(gateway_calls_seconds_count{{method="{m}",result="failed"}}{RATE}))') for m in ("offer", "event", "tracking")], unit="ops"),
        graph("News on phones", "not reached: the phone is not connected and asks when it is back; late: older than 2 minutes, not shown",
              *[(r.replace("_", " "), f'sum(rate(trip_pushes_total{{result="{r}"}}{RATE}))') for r in ("delivered", "not_reached", "failed", "repeated", "late")], unit="ops"),
        graph("Ride PINs", "wrong: often a typing mistake; locked: five wrong ones, the rider needs a new PIN",
              *[(r, f'sum(rate(trips_pin_entries_total{{result="{r}"}}{RATE}))') for r in ("ok", "wrong", "locked")], unit="ops"),
        graph("Prices brought to a booking", "invalid: not signed by us; expired: older than 3 minutes",
              *[(r, f'sum(rate(pricing_quotes_checked_total{{result="{r}"}}{RATE}))') for r in ("ok", "expired", "invalid")], unit="ops"),
        graph("Events of the outbox", "failed: Kafka did not take it; it is sent again",
              *[(r, f'sum(rate(outbox_events_total{{result="{r}"}}{RATE}))') for r in ("published", "failed")], unit="ops"),
        graph("Drivers sent home", "Their phone sent no position for 15 minutes", ("drivers per second", f"sum(rate(driver_silent_offline_total{RATE}))"), unit="ops")),

    "accounts": dashboard("accounts", "9. Accounts and codes",
        *[stat(f"{name} arriving", "Share of the codes and notices of the last 10 minutes that a provider has taken",
               f'(sum(increase(auth_messages_total{{channel="{channel}",result="delivered"}}[10m])) or vector(0)) / (sum(increase(auth_messages_total{{channel="{channel}"}}[10m])) > 0) or vector(1)',
               "percentunit", width=6) for name, channel in (("SMS", "sms"), ("Mails", "email"))],
        stat("Waiting to be sent", "Records in Kafka that a worker has not read yet", 'sum(kafka_consumergroup_lag{topic="auth.otp.dispatch"}) or vector(0)', width=6, warn=20, bad=100),
        stat("Notices lost (1 h)", "\"Your password was changed\" and the like: Kafka or Redis did not answer at that moment",
             "sum(increase(auth_notices_lost_total[1h]))", width=6, warn=1),
        graph("Codes and notices", "delivered: a provider took it; failed: none did, in three rounds; late: too old, or replaced, before it could be sent",
              ("{{channel}} {{result}}", f"sum by (channel, result) (rate(auth_messages_total{RATE}))"), unit="ops"),
        graph("Tries that a provider refused", "One failing provider is no harm: the next one in the list takes over",
              ("{{channel}} {{provider}}", f"sum by (channel, provider) (rate(auth_message_provider_errors_total{RATE}))"), unit="ops"),
        graph("Time until a message is sent", "From the request to the provider's yes, 95 of 100; codes live for 5 minutes",
              ("{{channel}}", f"histogram_quantile(0.95, sum by (le, channel) (rate(auth_message_delay_seconds_bucket{RATE})))"), unit="s", limit=15),
        graph("Requests for a code", "repeated: the same code again; too soon, limited: this address had enough; budget empty: everybody together had enough; queue down: Kafka or Redis",
              *[(r.replace("_", " "), f'sum(rate(auth_codes_requests_total{{result="{r}"}}{RATE}))') for r in ("sent", "repeated", "too_soon", "limited", "budget_empty", "queue_down")], unit="ops"),
        graph("Typed codes", "locked: five wrong ones, a new code is needed; none: expired, or never asked for",
              *[(r, f'sum(rate(auth_codes_checks_total{{result="{r}"}}{RATE}))') for r in ("right", "wrong", "locked", "none")], unit="ops"),
        graph("CAPTCHA checks", "refused: missing, forged or already used; unavailable: Cloudflare did not answer, and nobody gets a code",
              *[(r, f'sum(rate(auth_captcha_checks_total{{result="{r}"}}{RATE}))') for r in ("passed", "refused", "unavailable")], unit="ops"),
        graph("Logins", "wrong: a wrong password or an unknown number; the others had to solve a CAPTCHA first, because too many tries failed for this phone, from this address, or of everybody together (an attack)",
              ("wrong", f"sum(rate(auth_login_wrong_total{RATE}))"),
              *[(f"CAPTCHA: {w}", f'sum(rate(auth_login_challenges_total{{why="{w}"}}{RATE}))') for w in ("phone", "address", "everybody")], unit="ops"),
        graph("Users logged out everywhere", "Per hour, by reason. Their tokens and sockets end at once",
              ("{{why}}", "sum by (why) (increase(auth_sessions_ended_total[1h]))"))),

    "payments": dashboard("payments", "10. Payments and history",
        stat("Differences in the books (7 days)", "Trips, ledger and the provider's statement are compared every night. Anything but 0 is a mistake that somebody has to look at",
             "max(payments_reconciliation_differences)", width=6, bad=1),
        stat("Last comparison", "Since the end of the last day that was compared: 4 to 28 hours is normal", "min(payments_reconciliation_age_hours)", "h", width=6, warn=29, bad=30),
        stat("Oldest open order", "Money of which nobody knows yet where it is", "max(payments_orders_oldest_seconds)", "s", width=6, warn=120, bad=900),
        stat("Payment provider circuit breaker", "0 closed (normal), 1 open (the provider is failing: rides go on, payments wait), 2 testing",
             "max(payment_provider_circuit_state)", width=6, bad=1),
        graph("Payments", "pending: a trip is over, or the rider pays again; failed: declined, the rider owes it; waived: support let it go",
              *[(s, f'sum(rate(payments_changes_total{{status="{s}"}}{RATE}))') for s in ("pending", "paid", "failed", "waived")], unit="ops"),
        graph("Finished trips that wait for their payment to start", "Events in Kafka that the reader \"payments\" has not seen yet",
              ("events", 'sum(kafka_consumergroup_lag{consumergroup="payments"}) or vector(0)')),
        graph("Calls to the provider", "failed: no answer, or not a usable one; the order is sent again with the same ID",
              *[(f"{call} {result}", f'sum(rate(payments_provider_calls_seconds_count{{call="{call}",result="{result}"}}{RATE}))')
                for call in ("submit", "look") for result in ("ok", "failed")], unit="ops"),
        graph("Time of a call to the provider", "95 of 100 are faster",
              ("p95", f"histogram_quantile(0.95, sum by (le) (rate(payments_provider_calls_seconds_bucket{RATE})))"), unit="s", limit=3),
        graph("Messages of the provider", "repeated: seen before, nothing happens; forged and too old: refused; unreadable: signed, but not what we expect",
              *[(r.replace("_", " "), f'sum(rate(payments_webhooks_total{{result="{r}"}}{RATE}))') for r in ("accepted", "repeated", "forged", "too_old", "unreadable")], unit="ops"),
        graph("What its answers changed", "mismatch: another amount than we asked for; too late: \"declined\" after \"paid\"; unknown: not our order",
              *[(r.replace("_", " "), f'sum(rate(payments_provider_answers_total{{result="{r}"}}{RATE}))') for r in ("applied", "processing", "repeated", "too_late", "mismatch", "unknown")], unit="ops"),
        graph("What had to be repaired", "given up: refunds the bank refused ten times, not sent any more; twice: refunds that went out twice; found: finished trips whose news was lost",
              ("refunds given up", "max(payments_refunds_given_up)"), ("refunds twice (1 h)", "sum(increase(payments_refunds_twice_total[1h]))"),
              ("trips found (1 h)", "sum(increase(payments_missed_trips_total[1h]))")),
        graph("Who answers history", "own change: the user has just changed something; behind, failed: the copy cannot; refused: too many at once for the main database",
              *[(r.replace("_", " "), f'sum(rate(replica_reads_total{{result="{r}"}}{RATE}))') for r in ("replica", "own_change", "behind", "failed", "refused")], unit="ops"),
        graph("How far the copy is behind", "Measured once a second, so about 1 s is as good as it gets; a gap means unknown", ("seconds", "max(replica_lag_seconds)"), unit="s", limit=5),
        graph("Ratings", "Per hour", ("{{stars}} stars", "sum by (stars) (increase(ratings_given_total[1h]))"))),

    "goals": dashboard("goals", "11. Service goals",
        *[stat(name, f"{goal}. Shown: how much of the errors allowed for 30 days the last 7 days alone have used up. 23 % is the same pace as the goal",
               f'max(slo:burn:7d{{slo="{slo}"}}) * 7 / 30', "percentunit", width=width, warn=0.23, bad=1)
          for slo, name, goal, width in GOALS],
        graph("How fast the budget is used up: last hour", "1: exactly as fast as allowed. The alert comes at 14.4, if the last 5 minutes look the same",
              *[(name, f'max(slo:burn:1h{{slo="{slo}"}})') for slo, name, _, _ in GOALS], limit=14.4),
        graph("Last 6 hours", "The alert comes at 6, if the last 30 minutes look the same; above 1 for days, a mail without hurry",
              *[(name, f'max(slo:burn:6h{{slo="{slo}"}})') for slo, name, _, _ in GOALS], limit=6),
        graph("Share that went wrong", "Of all events of the last 5 minutes; no line: no traffic",
              *[(name, f'max(slo:bad:rate5m{{slo="{slo}"}} / (slo:total:rate5m{{slo="{slo}"}} > 0))') for slo, name, _, _ in GOALS], unit="percentunit"),
        graph("Events", "What the shares are made of", *[(name, f'max(slo:total:rate5m{{slo="{slo}"}})') for slo, name, _, _ in GOALS], unit="ops"),
        graph("Time of a booking", "At core-platform. The goal is an answer within 1 s",
              *[(f"{int(q * 100)} of 100 faster", f'histogram_quantile({q}, sum by (le) (rate(http_server_requests_seconds_bucket{{uri="/api/v1/trips",method="POST"}}{RATE})))') for q in (0.5, 0.99)],
              unit="s", limit=1),
        graph("Until somebody looks for a driver", "From the moment it was due: a booking, a driver who says no, or one who does not answer. The goal is 1 s",
              *[(f"{int(q * 100)} of 100 faster", f"histogram_quantile({q}, sum by (le) (rate(dispatch_delay_seconds_bucket{RATE})))") for q in (0.5, 0.99)], unit="s", limit=1),
        graph("Until a payment is decided", "From the order to the provider until its answer is in our books. The goal is a minute",
              *[(f"{int(q * 100)} of 100 faster", f"histogram_quantile({q}, sum by (le) (rate(payments_decision_seconds_bucket{RATE})))") for q in (0.5, 0.99)], unit="s", limit=60),
        stat("Time left in the tables for trips", "Until the first month without a partition: from then on nobody could book. A job keeps it above 88 days",
             "min(trips_partitions_left_seconds)", "s", width=12)),

    "safety": dashboard("safety", "12. Safety",
        stat("Urgent cases", "Somebody may need help right now, and no person has looked yet", 'max(safety_cases_waiting{urgent="yes"})', width=6, bad=1),
        stat("Waiting for", "The oldest urgent case", "max(safety_cases_oldest_urgent_seconds)", "s", width=6, warn=60, bad=120),
        stat("Other cases", "Possible fraud, to be looked at in the next days. Nobody is blocked by them", 'max(safety_cases_waiting{urgent="no"})', width=6),
        stat("Rides nobody watches", "No position of these cars has arrived yet. One or two that have just begun are normal",
             "clamp_min(max(safety_rides_going) - sum(safety_rides_watched), 0)", width=6),
        graph("Rides", "With a passenger; watched: their positions are checked", ("going on", "max(safety_rides_going)"), ("watched", "sum(safety_rides_watched)")),
        graph("Positions checked", "unreadable: not in our format, left out", *[(r, f'sum(rate(safety_positions_total{{result="{r}"}}{RATE}))') for r in ("used", "unreadable")], unit="ops"),
        graph("Riders asked or in need", "Per hour. help: the rider pressed the button; the others are what the program has noticed",
              *[(k.replace("_", " "), f'sum(increase(safety_cases_opened_total{{kind="{k}"}}[1h]))') for k in ("help", "possible_crash", "route_left", "long_stop", "no_signal")]),
        graph("Signs of fraud", "Per hour. same pair: the same two again and again; no movement: a trip that did not move; ended elsewhere: far from where it should; too fast: faster than a car",
              *[(k.replace("_", " "), f'sum(increase(safety_cases_opened_total{{kind="{k}"}}[1h]))') for k in ("same_pair", "no_movement", "ended_elsewhere", "too_fast")]),
        graph("How cases ended", "Per hour. rider ok: they said that all is well. Many false alarms mean that the limits in application.yml (uber.safety) are too strict",
              *[(o.replace("_", " "), f'sum(increase(safety_cases_closed_total{{outcome="{o}"}}[1h]))') for o in ("rider_ok", "false_alarm", "helped", "confirmed")]),
        graph("Calls between rider and driver", "Lines without real numbers; failed: the provider of the numbers did not answer",
              *[(r, f'sum(rate(calls_lines_total{{result="{r}"}}{RATE}))') for r in ("ok", "failed")], unit="ops")),

    "security": dashboard("security", "13. Security",
        *[stat(f"Certificate of {name}", "Valid for this long. Renewed when 30 days are left (make certs-renew); without it nobody inside talks to it any more",
               query, "s", width=6, low=14 * 86400) for name, query in (
            ("core-platform", "min(ssl_chain_expiry_seconds)"), ("location-gateway", "min(gateway_certificate_expires_timestamp_seconds) - time()"),
            ("Envoy", "min(envoy_server_days_until_first_cert_expiring) * 86400"))],
        stat("Strangers, last day", "One of our services has called a port where it has no business: a mistake, or somebody has its key",
             "sum(increase(internal_calls_refused_total[1d])) + sum(increase(gateway_internal_calls_refused_total[1d]))", width=6, bad=1),
        stat("Users with an old key", "After a change of the key for personal data. The old key is needed until this is 0", "max(pii_other_key_users)", width=6),
        stat("Users nobody can reach", "Their number fits none of our keys", "max(pii_unreadable_users)", width=6, bad=1),
        stat("Refused by Redis, last day", "Wrong passwords, and commands or keys that a login has no right to. ACL LOG says who",
             " + ".join(f"sum(increase(redis_acl_access_denied_{what}_total[1d]))" for what in ("auth", "cmd", "key", "channel")), width=6, bad=1),
        stat("Bad tokens", "Refused by Envoy: expired, forged, or none at all. Guessed codes: dashboard 9", f'sum(rate(envoy_http_jwt_authn_denied{RATE}))', "reqps", width=6),
        graph("Not allowed, at core-platform", "401: no valid login; 403: the wrong role; 404: also somebody else's trip, which looks like one that does not exist",
              *[(code, f'sum(rate(http_server_requests_seconds_count{{status="{code}"}}{RATE}))') for code in ("401", "403", "404")], unit="reqps"),
        graph("Not let in, at location-gateway", "Phones that wanted to open a WebSocket, by reason. DEPENDENCY_UNAVAILABLE: the gateway does not have core-platform's keys yet",
              *[(r, f'sum(rate(gateway_ws_handshakes_total{{result="{r}"}}{RATE}))') for r in ("UNAUTHENTICATED", "TOKEN_IN_URL", "WEBSOCKET_REQUIRED", "GATEWAY_FULL", "DEPENDENCY_UNAVAILABLE")], unit="reqps")),
}


def main():
    stale = []
    for name, content in DASHBOARDS.items():
        path, text = OUT / f"{name}.json", json.dumps(content, indent=1) + "\n"
        if "--check" in sys.argv:
            if not path.exists() or path.read_text() != text:
                stale.append(path.name)
        else:
            path.write_text(text)
    if stale:
        sys.exit("Not up to date (run make dashboards): " + ", ".join(stale))


if __name__ == "__main__":
    main()
