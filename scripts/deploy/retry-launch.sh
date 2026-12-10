#!/usr/bin/env bash
# Retry-until-success loop that launches the VM directly through the Compute
# API, instead of going through a Resource Manager (Terraform) job.
#
# Why this exists next to retry-apply.sh:
#  - A Terraform job runs init + plan + apply (about a minute) just to be
#    refused. A direct LaunchInstance call is refused in a second or two, so we
#    can poll often enough to catch a short window of free capacity before
#    someone else takes it.
#  - Trade-off: a VM created this way is not tracked by the Resource Manager
#    stack. After success, delete the stack (it owns nothing) so state and
#    reality do not disagree.
#
# Concepts demonstrated:
#  - Polling with backoff and jitter. Fixed intervals from many clients line up
#    and collide; random jitter spreads the load. A 429 triggers a longer wait.
#  - Classify errors, do not retry blindly. Only the capacity error is
#    retried. A bad OCID, an auth error or a quota error is a real bug, so we
#    stop and show it instead of looping forever.
#  - Check-then-act guard so a re-run cannot create a second VM.
#
# Usage:
#   source scripts/deploy/retry-launch.env
#   bash scripts/deploy/retry-launch.sh
set -u

# Config comes from the environment, never hardcoded. Fail fast if missing.
: "${COMPARTMENT_ID:?source scripts/deploy/retry-launch.env first}"
: "${AVAILABILITY_DOMAIN:?}"
: "${SUBNET_ID:?}"
: "${IMAGE_ID:?}"
: "${SSH_PUBLIC_KEY_FILE:?}"
OCPUS="${OCPUS:-1}"
MEMORY_GB="${MEMORY_GB:-6}"
BOOT_VOLUME_GB="${BOOT_VOLUME_GB:-100}"
DISPLAY_NAME="${DISPLAY_NAME:-karwan-vm}"
INTERVAL="${INTERVAL_SECONDS:-30}"
JITTER="${JITTER_SECONDS:-10}"
RATE_WAIT="${RATE_LIMIT_WAIT_SECONDS:-120}"

export OCI_CLI_SUPPRESS_FILE_PERMISSIONS_WARNING=True

ts() { date '+%F %T'; }

[ -f "$SSH_PUBLIC_KEY_FILE" ] || { echo "SSH public key not found: $SSH_PUBLIC_KEY_FILE"; exit 1; }

# The Windows oci.exe needs Windows-style paths for file:// and key files.
winpath() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else echo "$1"; fi; }

# Shape config is passed to the CLI as a JSON file.
SHAPE_FILE="$(mktemp "${TMPDIR:-/tmp}/shape.XXXXXX.json")"
trap 'rm -f "$SHAPE_FILE"' EXIT
printf '{"ocpus": %s, "memoryInGBs": %s}\n' "$OCPUS" "$MEMORY_GB" > "$SHAPE_FILE"

# Guard (check-then-act): is there already a non-terminated instance with this
# name? Prints it and returns 0 if so; returns 1 if not; returns 2 if the
# check itself failed. Used at startup AND after any ambiguous failure, because
# a timed-out launch request may have reached the service and succeeded.
instance_exists() {
  local found
  found=$(oci compute instance list \
    --compartment-id "$COMPARTMENT_ID" \
    --display-name "$DISPLAY_NAME" \
    --query "data[?\"lifecycle-state\"!='TERMINATED'].id" 2>&1) || return 2
  if echo "$found" | grep -q 'ocid1.instance'; then
    echo "$found"
    return 0
  fi
  return 1
}

instance_exists
case $? in
  0) echo "$(ts) an instance named $DISPLAY_NAME already exists, nothing to do."; exit 0 ;;
  2) echo "$(ts) could not list instances (auth or permissions problem?)"; exit 1 ;;
esac

echo "$(ts) starting: ${OCPUS} OCPU / ${MEMORY_GB} GB, every ~${INTERVAL}s (+0..${JITTER}s jitter)"

attempt=0
while true; do
  attempt=$((attempt + 1))

  OUT=$(oci compute instance launch \
    --compartment-id "$COMPARTMENT_ID" \
    --availability-domain "$AVAILABILITY_DOMAIN" \
    --shape VM.Standard.A1.Flex \
    --shape-config "file://$(winpath "$SHAPE_FILE")" \
    --image-id "$IMAGE_ID" \
    --subnet-id "$SUBNET_ID" \
    --assign-public-ip true \
    --boot-volume-size-in-gbs "$BOOT_VOLUME_GB" \
    --display-name "$DISPLAY_NAME" \
    --ssh-authorized-keys-file "$(winpath "$SSH_PUBLIC_KEY_FILE")" \
    --no-retry 2>&1)
  RC=$?

  if [ "$RC" -eq 0 ]; then
    echo "$(ts) attempt $attempt: SUCCESS"
    echo "$OUT"
    echo "Next: copy the instance OCID, then swap the ephemeral IP for karwan-ip (T111 step 9)."
    exit 0
  fi

  # Classify the failure.
  if echo "$OUT" | grep -qi 'TooManyRequests'; then
    echo "$(ts) attempt $attempt: rate limited (429), waiting ${RATE_WAIT}s"
    sleep "$RATE_WAIT"
    continue
  fi

  if echo "$OUT" | grep -Eqi 'out of (host )?capacity'; then
    echo "$(ts) attempt $attempt: out of capacity"
    sleep $((INTERVAL + RANDOM % (JITTER + 1)))
    continue
  fi

  # Ambiguous failure: a network timeout or dropped connection tells us nothing
  # about whether the VM was created. Verify the real state, then carry on.
  if echo "$OUT" | grep -Eqi 'RequestException|timed out|ConnectTimeout|ConnectionError|Connection reset|ServiceUnavailable|InternalError'; then
    echo "$(ts) attempt $attempt: ambiguous failure (timeout or transient), verifying state"
    FOUND=$(instance_exists); RC2=$?
    if [ "$RC2" -eq 0 ]; then
      echo "$(ts) instance exists, the launch actually succeeded:"
      echo "$FOUND"
      echo "Next: swap the ephemeral IP for karwan-ip (T111 step 9)."
      exit 0
    fi
    sleep $((INTERVAL + RANDOM % (JITTER + 1)))
    continue
  fi

  echo "$(ts) attempt $attempt: failed for a reason other than capacity; stopping."
  echo "$OUT"
  exit 1
done
