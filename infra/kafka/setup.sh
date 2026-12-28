#!/bin/sh
# =============================================================================
# Creates the topics and says who may do what with them (rights.txt). Safe to repeat:
# what is there already stays. Runs once after Kafka is healthy (compose: kafka-init).
#
# Kafka knows a service by the name in its certificate (User:core-platform), so
# there are no passwords. What is not allowed here is refused, for everybody but
# the broker itself (super.users).
# =============================================================================
set -e
# Each call below starts a whole Java program, a dozen in all. After a lost disk nobody pays until the
# last one has ended (docs/RUNBOOKS.md), so they start light: half the work for the computer. The first
# one leaves the loaded classes in a file for all others.
export KAFKA_JVM_PERFORMANCE_OPTS="-XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:+AutoCreateSharedArchive -XX:SharedArchiveFile=/tmp/kafka-tools.jsa"
export KAFKA_JMX_OPTS=" "   # nobody watches these from outside, and with it the file would not fit
B="--bootstrap-server ${BROKER:-kafka:29092} --command-config /client.properties"

topic() { # NAME RETENTION [more settings]
  name=$1 retention=$2; shift 2
  /opt/kafka/bin/kafka-topics.sh $B --create --if-not-exists --topic "$name" --partitions 12 \
    --replication-factor "${REPLICAS:-1}" --config retention.ms="$retention" "$@"
}
# topic              retention
# driver.location    2 h    (key: driver ID, so each driver's positions stay in order)
# trip.events        7 d    (key: trip_id, written by the outbox relay)
# trip.events.DLT    14 d   (same partition count as its source topic)
# safety.alerts      30 d   (key: the case; no places and no names)
# auth.otp.dispatch  5 min  (key: request ID; "send this message", without the message)
topic driver.location 7200000
topic trip.events 604800000
topic trip.events.DLT 1209600000
topic safety.alerts 2592000000
topic auth.otp.dispatch 300000
# Kafka deletes whole files, never the one being written, and starts a
# new one after 7 days by default: with little traffic, drivers' positions
# would stay for a week. 30-minute files make 2 h mean at most about 2.5 h.
# (--alter, so that topics created before this line get it too.)
/opt/kafka/bin/kafka-configs.sh $B --alter --topic driver.location --add-config segment.ms=1800000
# A code is worthless after 5 minutes, and so is the record about it: 1-minute files,
# looked at every minute, make 5 min mean at most about 7.
/opt/kafka/bin/kafka-configs.sh $B --alter --topic auth.otp.dispatch --add-config segment.ms=60000,retention.ms=300000

# One call per name and operation, not per line: each starts a whole Java program.
sed 's/#.*//' /rights.txt | awk 'NF == 4 { key = $1 " " $2; if (!(key in names)) order[++n] = key; names[key] = names[key] " --" $3 " " $4 }
                                 END { for (i = 1; i <= n; i++) print order[i] names[order[i]] }' > /tmp/rights
set -f   # "*" is a name here, not the files of this folder
while read -r who operation what; do
  # shellcheck disable=SC2086  # $what is several arguments
  /opt/kafka/bin/kafka-acls.sh $B --add --allow-principal "User:$who" --operation "$operation" $what </dev/null >/dev/null
done < /tmp/rights

echo "Kafka topics:"
/opt/kafka/bin/kafka-topics.sh $B --list
