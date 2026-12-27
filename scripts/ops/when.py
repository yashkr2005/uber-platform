#!/usr/bin/env python3
"""Turns a time as people write it into one that Postgres cannot misread:
2026-12-27 18:30 (the time zone of this computer; +05:30 may be added) → 2026-12-27 13:00:00.000000+00"""
import datetime
import sys

try:
    at = datetime.datetime.fromisoformat(sys.argv[1]).astimezone(datetime.timezone.utc)   # without a zone: the one of this computer
except (IndexError, ValueError):
    sys.exit(f"{' '.join(sys.argv[1:])!r} is not a time like 2026-12-27 18:30")
if at > datetime.datetime.now(datetime.timezone.utc):
    sys.exit("That is in the future.")
print(at.strftime("%Y-%m-%d %H:%M:%S.%f+00"))
