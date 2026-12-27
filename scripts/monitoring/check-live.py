#!/usr/bin/env python3
"""Checks the running monitoring stack (part of `make check`).

Every query behind a dashboard panel or an alert rule is sent to the real
Prometheus, and every metric name in it must exist there: a typo, or a metric
renamed by an upgrade, otherwise shows as an empty graph or an alert that can
never fire. Prints one "ok <what>" or "bad <what>: <why>" line per check.

Asks through Grafana, the only one of them with an open port in production. Reads
GRAFANA_ADMIN_PASSWORD from the environment. Standard library only.
"""
import base64
import json
import os
import pathlib
import re
import time
import urllib.error
import urllib.parse
import urllib.request

GRAFANA = "http://localhost:3000"
PROM, ALERTS = f"{GRAFANA}/api/datasources/proxy/uid/prometheus", f"{GRAFANA}/api/datasources/proxy/uid/alertmanager"
PASSWORD = os.environ["GRAFANA_ADMIN_PASSWORD"]
DASHBOARDS = pathlib.Path(__file__).resolve().parents[2] / "infra/grafana/dashboards"
RULES = pathlib.Path(__file__).resolve().parents[2] / "infra/prometheus/alerts.yml"

# Started by hand (make core-run, make gateway-run); their metrics can only be
# checked while they run.
BY_HAND = {"core-platform": ("http_server_", "hikaricp_", "jvm_", "auth_", "redis_circuit_", "osrm_circuit_", "route_", "driver_", "pricing_", "surge_",
                              "trips_", "trip_", "dispatch_", "outbox_", "payments_", "payment_provider_", "replica_", "ratings_", "safety_", "calls_",
                              "pii_", "ssl_", "internal_calls_", "gateway_calls_"),   # before the gateway's own gateway_*
           "location-gateway": ("gateway_", "go_", "process_")}
# Metrics that only appear once something happened.
APPEAR_LATER = {
    "kafka_consumergroup_lag": "no consumer group yet",
    "envoy_vhost_route_upstream_rq_xx": "nobody has logged in, booked or opened a socket yet",
    "envoy_cluster_ratelimit_over_limit": "no request was over a global limit yet",
    "envoy_cluster_ratelimit_failure_mode_allowed": "the rate limit service never failed yet",
}


def get(url, password=PASSWORD):
    request = urllib.request.Request(url)
    if password is not None:
        request.add_header("Authorization", "Basic " + base64.b64encode(f"admin:{password}".encode()).decode())
    try:
        with urllib.request.urlopen(request, timeout=10) as r:
            return r.status, json.load(r)
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.load(e)
        except ValueError:
            return e.code, {}


def report(what, problems):
    print(f"bad {what}: {'; '.join(problems)}" if problems else f"ok {what}")


def metric_names(expr):
    """The metric names in a PromQL expression."""
    expr = re.sub(r'"[^"]*"', "", expr)
    expr = re.sub(r"\{[^}]*\}|\[[^\]]*\]", " ", expr)
    expr = re.sub(r"\b(by|without|on|ignoring|group_left|group_right)\s*\([^)]*\)", " ", expr)
    words = re.findall(r"[a-zA-Z_:][a-zA-Z0-9_:]*(?!\w*\s*\()", expr)
    return {w for w in words if "_" in w and not re.search(rf"\b{w}\s*\(", expr)} | ({"up"} & set(words))


def main():
    _, targets = get(f"{PROM}/api/v1/targets?state=active")
    targets = targets["data"]["activeTargets"]
    up = {t["labels"]["job"] for t in targets if t["health"] == "up"}
    for t in targets:
        job, where = t["labels"]["job"], t["labels"]["instance"]
        if job in BY_HAND and t["health"] != "up":
            print(f"ok Prometheus knows {job} (not running now, so its metrics are not checked)")
        else:
            report(f"Prometheus reads {job} ({where})", [] if t["health"] == "up" else [t["lastError"]])

    known, patience = set(), time.time() + 35   # just started, Prometheus has not read everything: it comes by every 15 s

    def exists(name):
        while name not in known:
            known.update(get(f"{PROM}/api/v1/label/__name__/values")[1]["data"])
            if name in known or time.time() > patience:
                break
            time.sleep(3)
        return name in known

    def problems(expr):
        found = []
        query = expr.replace("$__rate_interval", "1m")
        status, answer = get(f"{PROM}/api/v1/query?" + urllib.parse.urlencode({"query": query}))
        if status != 200:
            found.append(f"{answer.get('error')} in {expr}")
        for name in sorted(metric_names(query) - {"ALERTS"} - set(APPEAR_LATER)):
            owner = next((job for job, prefixes in BY_HAND.items() if name.startswith(prefixes)), None)
            if (owner is None or owner in up) and not exists(name):
                found.append(f"no metric {name}")
        return found

    _, rules = get(f"{PROM}/api/v1/rules")
    rules = [r for g in rules["data"]["groups"] for r in g["rules"]]
    in_file = set(re.findall(r'^\s*- (?:{ )?(?:alert|record): "?([\w:]+)', RULES.read_text(), re.M))
    loaded = {r["name"] for r in rules}
    report("Prometheus runs the rules of infra/prometheus/alerts.yml",
           [f"not loaded: {n} (make up reloads)" for n in sorted(in_file - loaded)] +
           [f"no longer in the file: {n}" for n in sorted(loaded - in_file)])
    report(f"all {len(rules)} rules are loaded and use metrics that exist",
           ([] if rules else ["no rules"]) + [p for r in rules for p in problems(r["query"])])
    _, managers = get(f"{PROM}/api/v1/alertmanagers")
    report("Prometheus is connected to Alertmanager", [] if managers["data"]["activeAlertmanagers"] else ["it is not"])
    status, _ = get(f"{ALERTS}/api/v2/status")
    report("Alertmanager answers", [] if status == 200 else [f"HTTP {status}"])

    for path in sorted(DASHBOARDS.glob("*.json")):
        d = json.loads(path.read_text())
        found = [p for panel in d["panels"] for t in panel["targets"] for p in problems(t["expr"])]
        status, _ = get(f"{GRAFANA}/api/dashboards/uid/{d['uid']}")
        if status != 200:
            found.append(f"not in Grafana (HTTP {status})")
        report(f"dashboard \"{d['title']}\": in Grafana, all {len(d['panels'])} panels use metrics that exist", found)

    status, _ = get(f"{GRAFANA}/api/search", None)
    report("Grafana shows nothing without logging in", [] if status == 401 else [f"HTTP {status}"])
    status, _ = get(f"{PROM}/api/v1/query?query=up", None)
    report("... and lets nobody ask Prometheus through it", [] if status == 401 else [f"HTTP {status}"])
    status, _ = get(f"{GRAFANA}/api/search", "admin")
    report("Grafana refuses the default password admin/admin", [] if status == 401 else [f"HTTP {status}"])


if __name__ == "__main__":
    main()
