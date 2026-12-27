#!/usr/bin/env python3
"""What did core-platform use its CPU time for? Reads a recording of Java's Flight Recorder.

  PROFILE=yes make load-test RATE=10
  PROFILE=yes make attacks

Python standard library only; Java's own program "jfr" reads the file, in a container.
"""
import datetime
import json
import pathlib
import re
import subprocess
import sys

from apps import PATH  # noqa: E402

JDK = re.search(r"image: (eclipse-temurin:\S+)", (pathlib.Path(__file__).parents[1] / "infra/docker-compose.yml").read_text())[1]   # the payment simulator's
# Who asked for the work: the first of these that is found, from the innermost call outwards.
PARTS = (
    ("our own code", r"com\.uber\."), ("password hashing", r"org\.bouncycastle\."), ("TLS", r"sun\.security\.ssl\.|com\.sun\.crypto|sun\.nio\.ch\.SSL|org\.apache\.tomcat\.util\.net\.SecureNio"),
    ("tokens and permissions", r"org\.springframework\.security\.|com\.nimbusds\."), ("traces", r"io\.opentelemetry\.|io\.micrometer\.(tracing|observation)|org\.springframework\.boot\.opentelemetry"),
    ("metrics", r"io\.micrometer\.|io\.prometheus\."), ("logging", r"ch\.qos\.logback|org\.slf4j|org\.springframework\.boot\.logging"), ("JSON", r"tools\.jackson\.|com\.fasterxml\."),
    ("database", r"org\.postgresql\.|com\.zaxxer\.|org\.hibernate\.|org\.springframework\.(jdbc|orm|data\.jpa|transaction)"), ("Redis", r"io\.lettuce\.|org\.springframework\.data\.redis"),
    ("Kafka", r"org\.apache\.kafka\.|org\.springframework\.kafka"), ("gRPC and network", r"io\.grpc\.|io\.netty\."), ("web server", r"org\.apache\.(tomcat|coyote|catalina)"),
    ("Spring", r"org\.springframework\."), ("Java itself", r""),
)
THREADS = (("Java compiles", r"C[12] Compiler"), ("garbage collection", r"^(G1|GC |VM )"), ("password hashing", r"^argon2"), ("requests and jobs", r"^ForkJoinPool|^tomcat|^VirtualThread"),
           ("Kafka", r"kafka"), ("Redis, gRPC", r"lettuce|grpc|netty"), ("the recorder", r"JFR|Flight"))


def events(file, *names):
    done = subprocess.run(["docker", "run", "--rm", "--network", "none", "-v", f"{file.parent}:/out:ro", JDK, "jfr", "print", "--json", "--stack-depth", "200",
                           "--events", ",".join(names), f"/out/{file.name}"], capture_output=True, text=True, env={"PATH": PATH, "HOME": str(pathlib.Path.home())})
    if done.returncode:
        raise SystemExit(f"{file} ({file.stat().st_size} bytes) cannot be read: {done.stdout[-300:]} {done.stderr[-300:]}")
    return json.loads(done.stdout)["recording"]["events"]


def table(title, counts, many=14):
    whole = sum(counts.values()) or 1
    print(f"\n  {title}")
    for name, n in sorted(counts.items(), key=lambda x: -x[1])[:many]:
        print(f"  {100 * n / whole:5.1f} %  {name}")


def show(file):
    threads, parts, ours, leaves, minutes = {}, {}, {}, {}, {}
    loads, samples = events(file, "jdk.ThreadCPULoad"), events(file, "jdk.ExecutionSample")
    at = lambda event: datetime.datetime.fromisoformat(event["values"]["startTime"][:26].rstrip("Z") + "+00:00").timestamp()  # noqa: E731
    begin, end = min(map(at, loads)), max(map(at, loads))
    for event in loads:
        values, compiles = event["values"], re.search(THREADS[0][1], (event["values"].get("eventThread") or {}).get("osName") or "")
        minute = minutes.setdefault(int((at(event) - begin) // 60), [0, 0])
        minute[not compiles] += values["user"] + values["system"]
    print("\nHow much of core-platform's CPU time Java needs to compile it, minute by minute since the start")
    print("  " + "  ".join(f"{100 * c / ((c + o) or 1):.0f} %" for _, (c, o) in sorted(minutes.items())))
    middle = (begin + end) / 2   # the tables are about a program that has been running for a while
    loads, samples = [e for e in loads if at(e) > middle], [e for e in samples if at(e) > middle]
    for event in loads:
        values = event["values"]
        name = (values.get("eventThread") or {}).get("osName") or (values.get("eventThread") or {}).get("javaName") or "?"
        group = next((g for g, pattern in THREADS if re.search(pattern, name)), "others: " + re.sub(r"[-#]?\d+", "", name))
        threads[group] = threads.get(group, 0) + values["user"] + values["system"]
    for event in samples:
        frames = [f'{f["method"]["type"]["name"]}.{f["method"]["name"]}'.replace("/", ".") for f in ((event["values"].get("stackTrace") or {}).get("frames") or [])]
        if not frames:
            continue
        part = next((p for f in frames for p, pattern in PARTS[:-1] if re.match(pattern, f)), PARTS[-1][0])
        parts[part] = parts.get(part, 0) + 1
        leaves[frames[0]] = leaves.get(frames[0], 0) + 1
        mine = next((f for f in frames if f.startswith("com.uber.") and "Filter" not in f and "RequestLimit" not in f and "$$" not in f), "none of our methods (web server, filters, libraries)")
        ours[mine] = ours.get(mine, 0) + 1
    print("\nWhat core-platform used its CPU time for, in the second half of the test")
    table("by thread, everything included", threads)
    table("requests and jobs, by the library that did the work", parts)
    table("the same, by our method that asked for it", ours, 20)
    table("the same, by the innermost method", leaves)


if __name__ == "__main__":
    sys.dont_write_bytecode = True
    show(pathlib.Path(sys.argv[1]).resolve())
