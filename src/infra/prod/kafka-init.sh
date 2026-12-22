#!/bin/bash
# kafka-init.sh (T119, production) — creates every Kafka topic the platform's event-driven
# choreography depends on, then exits. Adapted from src/infra/kafka-init.sh (T009).
# Runs only in the `full` compose profile, as the one-shot `kafka-init` job.
#
# Pattern: Infrastructure as Code — topic topology (names, partition counts, replication
# factors) is a file in version control, reviewed in a PR like any other change, instead of a
# command an operator remembers to type once against a live cluster and never writes down.
#
# Pattern: Idempotent Operations — `--if-not-exists` makes re-running this script a no-op instead
# of an error. Plain English: "make sure this topic exists" rather than "create this topic". Without
# it, a second `docker compose up` on a machine that already has the topics would exit non-zero on
# the very first `--create`, and Compose would report the whole job as failed even though the
# topics are exactly as intended. Idempotency is what lets a deploy script re-run this safely.
set -euo pipefail

# What changed from the dev script, and why:
#   1. Bootstrap address is kafka:9092, the ONLY listener the production broker has. The dev broker
#      had two (a host one advertising localhost:9092 and an internal one on 29092) so dev scripts
#      had to pick the right one; prod has no host listener at all, so there is nothing to pick
#      wrongly. Kafka's client protocol connects to the bootstrap address only to fetch metadata,
#      then reconnects to whatever address the broker ADVERTISES; here those are the same name.
#   2. The binary path is /opt/kafka/bin/kafka-topics.sh. The apache/kafka image does not put its
#      scripts on PATH (the old Bitnami image did), so a bare `kafka-topics.sh` is "command not
#      found" here.
# The address comes from the environment (set by compose from KAFKA_BOOTSTRAP) so the only place a
# broker address is configured is .env. The :? form is a fail-fast guard clause: no silent default.
BOOTSTRAP_SERVER="${KAFKA_BOOTSTRAP:?KAFKA_BOOTSTRAP must be set (compose passes it from .env)}"

# Event names are past tense (facts that already happened), not commands — that is what makes this
# Event-Driven Architecture rather than Kafka used as a disguised RPC layer: producers never expect
# or wait for a reply.
TOPICS=(
  "user.verified"
  "connection.requested"
  "connection.accepted"
  "connection.expired"
  "chat.closed"
  "rating.submitted"
  "trust.score.updated"
  "report.filed"
)

# 3 partitions / replication factor 1 for every topic. A single broker cannot replicate past 1
# (the same reason the broker's offsets and transaction-log replication factors are 1 in the
# compose file). Partitions give consumer parallelism; a multi-broker production cluster would raise
# replication to survive a broker loss, but that is a topology change, not a script tweak.
PARTITIONS=3
REPLICATION_FACTOR=1

for topic in "${TOPICS[@]}"; do
  echo "Ensuring Kafka topic exists: ${topic}"
  /opt/kafka/bin/kafka-topics.sh \
    --bootstrap-server "${BOOTSTRAP_SERVER}" \
    --create \
    --if-not-exists \
    --topic "${topic}" \
    --partitions "${PARTITIONS}" \
    --replication-factor "${REPLICATION_FACTOR}"
done

echo "Kafka topic initialization complete — ${#TOPICS[@]} topics ensured."
