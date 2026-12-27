#!/usr/bin/env python3
"""make backup-test: is a backup of the running database really the same database?

Takes one, restores it into an empty database next to the real one, and compares every row of
every table with what was there at that moment. Then it does to copies of the backup what happens
to disks, and looks whether that is noticed. The real database is only read; for the moment of the
comparison (some milliseconds) nobody can write to it.

Python standard library only.
"""
import json
import re
import sys
import time

sys.dont_write_bytecode = True
from testbed import docker, sql  # noqa: E402
from apps import ENV, check, failed, inspect, run  # noqa: E402

DB = ENV["POSTGRES_DB"]
# One line for each table: how many rows, and a sum over all that is in them.
ROWS = """SELECT relname || ' ' || (xpath('/row/f/text()', query_to_xml(format(
    'SELECT count(*) || '':'' || coalesce(sum(hashtextextended(t::text, 0)::numeric), 0) AS f FROM %I t', relname), false, true, '')))[1]
FROM pg_class WHERE relkind = 'r' AND relnamespace = 'public'::regnamespace ORDER BY relname"""


def backup(*words, seconds=600, **env):
    return run("docker", "exec", *(w for k, v in env.items() for w in ("-e", f"{k}={v}")), "uber-postgres-backup", "bash", "/backup.sh", *words, seconds=seconds)


def main():
    if inspect("uber-postgres-backup", "{{.State.Health.Status}}") != "healthy":
        sys.exit("The backup service is not running: make up, or make prod-up STAND_INS=yes")
    begin = time.time()
    code, text = backup("take")
    check(f"a copy of the whole database ({time.time() - begin:.0f} s)", code and text)

    # The copy itself does not know its own entry in the table backups: that comes with the changes.
    point = f"test_{int(time.time())}"
    tables = sql("SELECT string_agg(quote_ident(relname), ', ') FROM pg_class WHERE relkind IN ('r', 'p') AND NOT relispartition AND relnamespace = 'public'::regnamespace", DB)
    there = sql(f"BEGIN; SET lock_timeout = '10s'; LOCK TABLE {tables} IN SHARE MODE; {ROWS}; SELECT 'point ' || pg_create_restore_point('{point}'); COMMIT;", DB).split("\n")
    lsn, there = there[-1].split()[1], there[:-1]
    begin, seen = time.time(), ""
    while seen != "t" and time.time() < begin + 30:
        seen = sql(f"SELECT write_lsn >= '{lsn}' FROM pg_stat_replication WHERE application_name = 'uber_backup'", DB)
    check(f"a change is in the backup {1000 * (time.time() - begin):.0f} ms after it was made (that much is lost when the disk breaks)", seen != "t" and "it never came")

    begin = time.time()
    code, text = backup("prove", point, PROOF_QUERY=ROWS)
    back = [line for line in text.split("\n") if re.fullmatch(r"\w+ \d+:-?\d+", line)]
    check("it can be restored into an empty database", code and text)
    many = sum(int(line.split()[1].split(":")[0]) for line in there)
    check(f"every row of every table is the same ({many} rows in {len(there)} tables; restored in {time.time() - begin:.0f} s)",
          back != there and ([a for a in there if a not in back][:5], [b for b in back if b not in there][:5]))
    check("and there was something to compare", (many < 20 or len(there) < 20) and f"{many} rows in {len(there)} tables")

    folder = "/var/lib/postgresql/data/.damaged"
    real = docker("exec", "uber-postgres-backup", "bash", "-c", "ls -d /var/lib/postgresql/data/*/base | grep -E '/[0-9]+/base$' | xargs ls -td | head -1").removesuffix("/base")
    newest = docker("exec", "uber-postgres-backup", "bash", "-c", f"ls {real}/base | tail -1")
    for what, damage in {
        "one changed byte in the copy": f"f={folder}/base/{newest}/base.tar.zst; printf X | dd of=$f bs=1 seek=$(($(stat -c %s $f) / 2)) conv=notrunc 2>/dev/null",
        # zstd has a checksum of its own, so the one above never gets as far as Postgres' list of checksums.
        "a byte that was wrong before it was compressed": f"cd {folder}/base/{newest}; zstd -dq --rm base.tar.zst; printf X | dd of=base.tar bs=1 seek=$(($(stat -c %s base.tar) / 2)) conv=notrunc 2>/dev/null; zstd -q --rm base.tar",
        "a file of changes that is missing": f"ls {folder}/wal | grep -v history | tail -1 | xargs -I% rm {folder}/wal/%",
        "a copy that was cut off": f"f={folder}/base/{newest}/base.tar.zst; truncate -s $(($(stat -c %s $f) * 9 / 10)) $f",
    }.items():
        docker("exec", "uber-postgres-backup", "bash", "-c", f"rm -rf {folder}; mkdir -p {folder}/base; cp -a {real}/base/{newest} {folder}/base/; cp -a {real}/wal {folder}/; {damage}")
        code, text = backup("prove", point, BACKUP_FOLDER=folder)
        check(f"noticed: {what}", (not code or "backup_is_worthless" not in text) and text)
    docker("exec", "uber-postgres-backup", "rm", "-rf", folder)
    noted = json.loads(sql(f"SELECT row_to_json(b) FROM backups b WHERE name = '{newest}'", DB) or "{}")
    check("the table of backups knows that this one works", not noted.get("restored_at") and noted)
    sys.exit(bool(failed))


if __name__ == "__main__":
    main()
