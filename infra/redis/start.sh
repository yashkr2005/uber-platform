#!/bin/sh
# Writes the list of Redis users from users.acl (their rights) and the environment
# (their passwords, stored as SHA-256 only), then starts Redis as the image would.
set -eu
umask 077
users=/tmp/users.acl
: > "$users"
while read -r word name rights; do
  [ "$word" = user ] || continue
  if [ "$name" = default ]; then
    echo "user default $rights" >> "$users"
    continue
  fi
  # REDIS_PASSWORD_CORE for "core". A user without a password here does not exist.
  password=$(printenv "REDIS_PASSWORD_$(echo "$name" | tr '[:lower:]' '[:upper:]')" || true)
  [ -n "$password" ] || continue
  echo "user $name on #$(printf %s "$password" | sha256sum | cut -d' ' -f1) $rights" >> "$users"
done < /users.acl
[ "$(id -u)" != 0 ] || chown redis "$users"   # the image goes on as this user
for secret in $(env | sed -n 's/^\(REDIS_PASSWORD_[A-Z]*\)=.*/\1/p'); do unset "$secret"; done
exec docker-entrypoint.sh "$@" --aclfile "$users"
