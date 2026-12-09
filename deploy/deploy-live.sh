#!/bin/bash
# ============================================================
# Deploy Tangerine Fisher's live service to Google Cloud Run
# It runs the image libforgzbe runs now: no image is built here
# Secrets are pulled from Google Secret Manager at runtime
# ============================================================

set -euo pipefail

# ---- CONFIGURE THESE ----
PROJECT_ID="library4gz"
MAIN_SERVICE="libforgzbe"
SERVICE_NAME="libforgzbe-live"
REGION="asia-southeast1"
# The live JVM flags, sized for 1 GiB: the same value as LIVE_JAVA_TOOL_OPTIONS in scripts/fisher-local.sh.
LIVE_JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=37.5 -XX:+UseG1GC -XX:MaxGCPauseMillis=50"
# --------------------------

echo "==> Reading the image ${MAIN_SERVICE} runs..."
IMAGE=$(gcloud run services describe "$MAIN_SERVICE" \
  --region="$REGION" \
  --project="$PROJECT_ID" \
  --format='value(spec.template.spec.containers[0].image)')
if [ -z "$IMAGE" ]; then
  echo "Could not read the image of ${MAIN_SERVICE}." >&2
  exit 1
fi
echo "    $IMAGE"

# The list is split on '|' (gcloud's ^|^ form), not on commas: the JVM flags hold spaces, and a value
# with a comma would otherwise be cut. No value here may hold a '|'. FISHER_LIVE_URL is never set here.
ENV_VARS="^|^MAIL_PROVIDER=${MAIL_PROVIDER:-brevo}|MAIL_FROM_NAME=${MAIL_FROM_NAME:-Lib4GZ}|MAIL_FROM_ADDRESS=${MAIL_FROM_ADDRESS:-no-reply@library4gz.com}"
ENV_VARS+="|FISHER_LIVE_ENABLED=true|SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=3|JAVA_TOOL_OPTIONS=${LIVE_JAVA_TOOL_OPTIONS}"

echo "==> Deploying ${SERVICE_NAME} to Cloud Run..."
gcloud run deploy "$SERVICE_NAME" \
  --image "$IMAGE" \
  --platform managed \
  --region "$REGION" \
  --port 8080 \
  --allow-unauthenticated \
  --set-secrets "SUPABASE_PROJECT_REF=SUPABASE_PROJECT_REF:latest,SUPABASE_DB_PASSWORD=SUPABASE_DB_PASSWORD:latest,JWT_SECRET_KEY=JWT_SECRET_KEY:latest,BREVO_API_KEY=BREVO_API_KEY:latest,GOOGLE_CLIENT_ID=GOOGLE_CLIENT_ID:latest" \
  --set-env-vars "$ENV_VARS" \
  --memory 1Gi \
  --cpu 1 \
  --scaling=auto \
  --min-instances 0 \
  --max-instances 1 \
  --concurrency 1000 \
  --timeout 3600 \
  --project="$PROJECT_ID"

echo "==> Deployment complete! The service's address (deploy.sh's FISHER_LIVE_URL names the same service by its project-number address, as wss://):"
gcloud run services describe "$SERVICE_NAME" --region="$REGION" --project="$PROJECT_ID" --format='value(status.url)'
