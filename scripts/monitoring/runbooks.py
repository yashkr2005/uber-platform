#!/usr/bin/env python3
"""Checks that docs/RUNBOOKS.md is true: a wrong instruction at night costs more than none.

  runbooks.py           every alert has a chapter and every chapter an alert; every link leads
                        somewhere; every log message, make target and API path exists in the code
  runbooks.py --sql     prints its queries, each as an EXPLAIN, for the real database (make check)

Python standard library only.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
text = (ROOT / "docs/RUNBOOKS.md").read_text()
sql = [q for q in re.findall(r"`(SELECT [^`]+?);?`", text)]

if "--sql" in sys.argv:
    for query in sql:
        if "ensure_monthly_partitions" in query or "pg_terminate" in query:
            continue   # they change something
        print(f"EXPLAIN {re.sub(r'<pid>|…', '0', query).rstrip(';')};")
    sys.exit()

wrong = []
alerts = re.findall(r"^ *- alert: (\w+)", (ROOT / "infra/prometheus/alerts.yml").read_text(), re.M)
chapters = re.findall(r"^### (\w+)$", text, re.M)
wrong += [f"{a} has no chapter" for a in alerts if a not in chapters]
wrong += [f"the chapter {c} has no alert" for c in chapters if c not in alerts]
for name, body in re.findall(r"^### (\w+)\n(.*?)(?=^##|\Z)", text, re.M | re.S):
    wrong += [f"{name} does not say what to {what}" for what, word in {"think": "**Means:**", "look at": "**Look:**", "do": "**Do:**"}.items() if name in alerts and word not in body]

anchors = {re.sub(r"[^\w\- ]", "", h.lower()).replace(" ", "-") for h in re.findall(r"^#+ (.+)$", text, re.M)}
for target in re.findall(r"\]\(([^)]+)\)", text):
    if target.startswith("#"):
        if target[1:] not in anchors:
            wrong.append(f"the link {target} leads nowhere")
    elif not target.startswith("http") and not (ROOT / "docs" / target.split("#")[0]).exists():
        wrong.append(f"the file {target} does not exist")

code = "\n".join(p.read_text() for folder in ("services/core-platform/src/main", "services/location-gateway/internal", "services/location-gateway/cmd", "infra/postgres", "infra/envoy", "infra/tls")
                 for p in (ROOT / folder).rglob("*") if p.suffix in (".java", ".go", ".sh", ".yml", ".yaml", ".sql"))
names = code + (ROOT / "infra/docker-compose.prod.yml").read_text() + (ROOT / "infra/prometheus/alerts.yml").read_text()
for word in sorted(set(re.findall(r"`([a-z]+(?:_[a-z]+){2,})`", text))):   # log messages look like this
    if word not in names and not word.startswith("pg_"):   # those are Postgres' own
        wrong.append(f"nothing in the code is called {word}")
targets = set(re.findall(r"^([a-z][\w-]*):", (ROOT / "Makefile").read_text(), re.M))
wrong += [f"there is no make {t}" for t in sorted(set(re.findall(r"`make ([a-z-]+)", text))) if t not in targets]
for path in sorted(set(re.findall(r"(?:GET|POST) (/api/v1/[\w/{}-]+)", text))):
    # In one piece, or as the path of the class and that of the method.
    if f'"{path}"' not in code and not any(f'"{path[:i]}"' in code and f'"{path[i:]}"' in code for i in range(10, len(path))):
        wrong.append(f"there is no {path}")

if wrong:
    sys.exit("docs/RUNBOOKS.md is not true any more:\n  " + "\n  ".join(wrong))
print(f"Every one of the {len(alerts)} alerts has a runbook; its {len(sql)} queries are tried by make check.")
