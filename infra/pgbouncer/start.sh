#!/bin/sh
# Adds the monitoring login to PgBouncer's user list, then starts the image's
# normal entrypoint (which adds the app's login the same way). The passwords
# come from infra/.env and exist only inside the container.
set -eu
users=/etc/pgbouncer/userlist.txt
touch "$users"
if ! grep -q '^"uber_monitor"' "$users"; then
  printf '"uber_monitor" "%s"\n' "$MONITOR_DB_PASSWORD" >> "$users"
fi
exec /entrypoint.sh "$@"
