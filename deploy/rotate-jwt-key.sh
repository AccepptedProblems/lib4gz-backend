#!/bin/bash
# ============================================================
# Replace the key that signs access tokens (JWT_SECRET_KEY)
#
# Makes a new random key, stores it in Google Secret Manager, moves both
# services onto it, then switches the older versions off. The key goes from
# openssl straight into gcloud: it is never shown, and never written to a
# file or to the shell history.
#
#   ./deploy/rotate-jwt-key.sh
#
# What people notice: every access token stops working at once. A signed-in
# browser gets a new one with its refresh token by itself. A Tangerine Fisher
# game running now is interrupted, as on any restart of the live service.
#
# Run it at a quiet hour, and never while a push to production is building:
# the two deploys conflict and one fails.
#
# If it stops half way, run it again. Until both services are on the same
# version, one of them refuses the tokens the other gives out.
# ============================================================

set -euo pipefail

# ---- CONFIGURE THESE ----
PROJECT_ID="library4gz"
REGION="asia-southeast1"
SECRET="JWT_SECRET_KEY"
# Every service that reads the key. They must end on the same version.
SERVICES=("libforgzbe" "libforgzbe-live")
# 48 random bytes, which Base64 writes as 64 characters. JwtProvider decodes Base64.
KEY_BYTES=48
# --------------------------

for TOOL in gcloud openssl; do
  if ! command -v "$TOOL" >/dev/null; then
    echo "$TOOL is not installed." >&2
    exit 1
  fi
done

echo "==> Checking that no build is running..."
RUNNING=$(gcloud builds list --ongoing --project="$PROJECT_ID" --format='value(id)')
if [ -n "$RUNNING" ]; then
  echo "A build is running (${RUNNING//$'\n'/, }). Wait for it to finish, then run this again." >&2
  exit 1
fi

echo "==> Checking that both services exist..."
for SERVICE in "${SERVICES[@]}"; do
  gcloud run services describe "$SERVICE" \
    --region="$REGION" --project="$PROJECT_ID" --format='value(metadata.name)' >/dev/null
done

# The versions switched on now. They are switched off at the end, once nothing reads them.
OLD_VERSIONS=$(gcloud secrets versions list "$SECRET" \
  --project="$PROJECT_ID" --filter='state=ENABLED' --format='value(name.basename())')

echo
echo "This replaces $SECRET for: ${SERVICES[*]}"
echo "Every access token stops working, and a live game running now is interrupted."
read -rp "Type 'rotate' to go on: " ANSWER
if [ "$ANSWER" != "rotate" ]; then
  echo "Nothing was changed."
  exit 0
fi

trap 'echo "Stopped before the end. Run this script again: the services may be on different keys." >&2' ERR

echo "==> Adding a new random key..."
NEW_VERSION=$(openssl rand -base64 "$KEY_BYTES" | tr -d '\n' |
  gcloud secrets versions add "$SECRET" --data-file=- \
    --project="$PROJECT_ID" --format='value(name.basename())')
if ! [[ "$NEW_VERSION" =~ ^[0-9]+$ ]]; then
  echo "Could not read the new version's number (got '$NEW_VERSION')." >&2
  false
fi
echo "    version $NEW_VERSION"

# Each service is given the version by its number, not "latest". "latest" is read when an
# instance starts, so two instances started on either side of a new version would hold
# different keys. A number also changes the service's settings, which is what makes Cloud Run
# start a new revision. The next run of deploy.sh or deploy-live.sh writes "latest" again,
# which is this same version for as long as this script made the newest one.
for SERVICE in "${SERVICES[@]}"; do
  echo "==> Moving $SERVICE to version $NEW_VERSION..."
  gcloud run services update "$SERVICE" \
    --region="$REGION" --project="$PROJECT_ID" \
    --update-secrets "${SECRET}=${SECRET}:${NEW_VERSION}"
done

# Switched off, not destroyed: `gcloud secrets versions enable` brings one back.
for OLD in $OLD_VERSIONS; do
  echo "==> Switching off version $OLD..."
  gcloud secrets versions disable "$OLD" --secret="$SECRET" --project="$PROJECT_ID"
done

trap - ERR
echo "==> Done. Both services sign and check tokens with version $NEW_VERSION."
