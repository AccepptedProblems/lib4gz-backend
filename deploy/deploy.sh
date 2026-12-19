#!/bin/bash
# ============================================================
# Build and deploy to Google Cloud Run
# Secrets are pulled from Google Secret Manager at runtime
# ============================================================

set -e

# Cloud Build uploads the current directory and needs the Dockerfile in it: run from the repo root.
cd "$(dirname "$0")/.."

# ---- CONFIGURE THESE ----
PROJECT_ID="library4gz"
SERVICE_NAME="libforgzbe"
REGION="asia-southeast1"
REPO="lib4gz"
IMAGE="${REGION}-docker.pkg.dev/${PROJECT_ID}/${REPO}/lib4gz"
# Tangerine Fisher's live service (deploy-live.sh), as the browser reaches it.
FISHER_LIVE_URL="wss://libforgzbe-live-7006272624.asia-southeast1.run.app"
# --------------------------

echo "==> Ensuring Artifact Registry repo exists..."
gcloud artifacts repositories create "$REPO" \
  --repository-format=docker \
  --location="$REGION" \
  --project="$PROJECT_ID" 2>/dev/null || true

echo "==> Building and pushing image with Cloud Build..."
gcloud builds submit --tag "$IMAGE" --project="$PROJECT_ID"

echo "==> Deploying to Cloud Run..."
gcloud run deploy "$SERVICE_NAME" \
  --image "$IMAGE" \
  --platform managed \
  --region "$REGION" \
  --port 8080 \
  --allow-unauthenticated \
  --set-secrets "SUPABASE_PROJECT_REF=SUPABASE_PROJECT_REF:latest,SUPABASE_DB_PASSWORD=SUPABASE_DB_PASSWORD:latest,JWT_SECRET_KEY=JWT_SECRET_KEY:latest,BREVO_API_KEY=BREVO_API_KEY:latest,GOOGLE_CLIENT_ID=GOOGLE_CLIENT_ID:latest,R2_ACCESS_KEY_ID=R2_ACCESS_KEY_ID:latest,R2_SECRET_ACCESS_KEY=R2_SECRET_ACCESS_KEY:latest" \
  --set-env-vars "STORAGE_PROVIDER=r2,MAIL_PROVIDER=${MAIL_PROVIDER:-brevo},MAIL_FROM_NAME=${MAIL_FROM_NAME:-Lib4GZ},MAIL_FROM_ADDRESS=${MAIL_FROM_ADDRESS:-no-reply@library4gz.com},FISHER_LIVE_URL=${FISHER_LIVE_URL}" \
  --memory 1Gi \
  --scaling=auto \
  --min-instances 0 \
  --max-instances 3 \
  --project="$PROJECT_ID"

echo "==> Deployment complete!"
gcloud run services describe "$SERVICE_NAME" --region="$REGION" --project="$PROJECT_ID" --format='value(status.url)'
