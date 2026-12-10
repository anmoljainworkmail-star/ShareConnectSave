#!/usr/bin/env bash
# Retry-until-success loop for a Resource Manager stack that keeps failing
# with "Out of host capacity" (Oracle's free ARM pool is oversubscribed).
#
# Concepts demonstrated:
#  - Declarative infrastructure is safe to re-apply (idempotent): once the VM
#    exists in Terraform state, another Apply has nothing to create, so this
#    loop can never produce a duplicate VM.
#  - Polling with a fixed backoff against a scarce resource. The interval is
#    minutes, not seconds, so we do not hammer the API or hit rate limits.
#  - Fail fast on the unexpected: only the known capacity error is retried.
#    Any other failure (permissions, bad config) stops the loop, because
#    retrying a real bug forever just hides it.
#
# Required: OCI CLI configured (`oci setup config`) and STACK_OCID exported.
# Config comes from the environment, never hardcoded:
#   STACK_OCID        (required) OCID of the Resource Manager stack
#   INTERVAL_SECONDS  (optional) wait between attempts, default 600
#   MAX_ATTEMPTS      (optional) default 200
set -u

STACK_ID="${STACK_OCID:?set STACK_OCID first (export STACK_OCID=ocid1.ormstack...)}"
INTERVAL="${INTERVAL_SECONDS:-600}"
MAX_ATTEMPTS="${MAX_ATTEMPTS:-200}"

# Silence the Windows file-permission warning for the OCI config file.
export OCI_CLI_SUPPRESS_FILE_PERMISSIONS_WARNING=True

ts() { date '+%F %T'; }

for attempt in $(seq 1 "$MAX_ATTEMPTS"); do
  JOB_ID=$(oci resource-manager job create-apply-job \
    --stack-id "$STACK_ID" \
    --execution-plan-strategy AUTO_APPROVED \
    --query 'data.id' --raw-output) || {
      echo "$(ts) attempt $attempt: could not start job, will retry"
      sleep "$INTERVAL"
      continue
    }

  echo "$(ts) attempt $attempt: job $JOB_ID started"

  # Wait for the job to reach a terminal state.
  while true; do
    STATE=$(oci resource-manager job get --job-id "$JOB_ID" \
      --query 'data."lifecycle-state"' --raw-output)
    case "$STATE" in SUCCEEDED|FAILED|CANCELED) break ;; esac
    sleep 20
  done

  echo "$(ts) attempt $attempt: $STATE"

  if [ "$STATE" = "SUCCEEDED" ]; then
    echo "VM created. Next: swap the ephemeral IP for the reserved one (T111 step 9)."
    exit 0
  fi

  # Only keep retrying if the failure was the capacity error.
  LOGS=$(oci resource-manager job get-job-logs --job-id "$JOB_ID" --all 2>&1 || true)
  if ! echo "$LOGS" | grep -qi "out of host capacity"; then
    echo "$(ts) failed for a reason other than capacity; stopping. Read job $JOB_ID logs in the console."
    exit 1
  fi

  echo "$(ts) capacity error, sleeping ${INTERVAL}s"
  sleep "$INTERVAL"
done

echo "gave up after $MAX_ATTEMPTS attempts"
exit 1
