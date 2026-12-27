"""sabotage.py CASE: breaks one protection. Only on the branch day-25: does a test notice?"""
import re, sys
from pathlib import Path
J = "services/core-platform/src/main/java/com/uber/"
G = "services/location-gateway/"
E = "infra/envoy/envoy.yaml"
def sub(file, old, new):
    p = Path(file); t = p.read_text(); assert t.count(old) >= 1, (file, old); p.write_text(t.replace(old, new, 1))
def rx(file, old, new):
    p = Path(file); t, n = re.subn(old, new, p.read_text(), count=1, flags=re.S); assert n == 1, (file, old); p.write_text(t)
def mvn(unit="NoUnit", it="NoIT"): return f"cd services/core-platform && ./mvnw -B -ntp -q verify -Dtest={unit} -Dit.test={it} -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false"
C = {
 "envoy-buffer": (lambda: rx(E, r"                  - name: envoy\.filters\.http\.buffer\n.*?max_request_bytes: 65536\n", ""), "make edge-verify"),
 "envoy-keys": (lambda: sub(E, "Jwks_remote_fetch_is_failed}'", "never'"), "make edge-verify"),
 "envoy-slow": (lambda: sub(E, "request_timeout: 10s", "request_timeout: 0s"), "make edge-verify"),
 "gateway-gap": (lambda: sub(G + "internal/auth/verifier.go", "return min(v.cfg.MinFetchGap, firstKeysGap)", "_ = firstKeysGap"), "make gateway-test"),
 "gateway-401": (lambda: sub(G + "internal/socket/hub.go", "if errors.Is(err, auth.ErrNoKeys) {", "if false && errors.Is(err, auth.ErrNoKeys) {"), "make gateway-test"),
 "pace": (lambda: sub(J + "common/resilience/Pace.java", "return (int) now;", "return most;"), mvn("PaceTest", "DispatchIT")),
 "breaker": (lambda: sub(J + "common/resilience/CircuitBreakers.java", "TIME_BASED", "COUNT_BASED"), mvn("CircuitBreakersTest")),
 "limit": (lambda: sub(J + "common/web/RequestLimit.java", "(begins ? refusedToBegin : refused).increment();\n            return false;", "return true;"), mvn("RequestLimitTest")),
 "rides-first": (lambda: sub(J + "common/web/RequestLimit.java", "if (!begins || toBegin.get(until)) {", "if (!begins || toBegin != null) {"), mvn("RequestLimitTest")),
 "login-flood": (lambda: sub(J + "auth/risk/LoginRisk.java", "return count(counts, 2) >= config.allFailThreshold() ? Optional.of(Reason.EVERYBODY) : Optional.empty();", "return Optional.empty();"), mvn(it="AuthApiIT")),
 "flood-busy": (lambda: sub(J + "auth/risk/PasswordCheck.java", "risk.recordFlood();", ""), mvn(it="AuthApiIT")),
 "rush": (lambda: sub(J + "common/web/RequestLimit.java", "if (rush.isOn()) {", "if (false) {"), mvn("RequestLimitTest")),
 "rush-late": (lambda: sub(J + "dispatch/Dispatcher.java", "rush.felt();", ""), mvn(it="DispatchIT")),
 "log": (lambda: rx(J + "common/logging/LogQueue.java", r"super\.append\(event\);", "console.doAppend(event);"), mvn("LogQueueTest")),
 "streams": (lambda: sub(J + "common/web/FewConnections.java", "http2.setMaxConcurrentStreamExecution(AT_ONCE);", "http2.setMaxConcurrentStreamExecution(20);"), mvn(it="EncryptedConnectionsIT")),
 "age": (lambda: sub(J + "common/db/BackupAge.java", "coalesce(max(b.finished_at), v.since)", "max(b.finished_at)"), mvn(it="BackupAgeIT")),
 "damage": (lambda: sub("infra/postgres/backup.sh", 'pg_verifybackup -q "$to" >&2 && ', ""), "make prod-up STAND_INS=yes && make ride && make backup-test"),
}
if len(sys.argv) < 2: print(list(C))
else: C[sys.argv[1]][0](); Path("/tmp/command").write_text(C[sys.argv[1]][1] + "\n")
