#!/bin/bash
# ============================================================
# Keeps libforgzbe awake: a Cloud Scheduler job that calls it every 10 minutes.
# Cloud Run keeps an idle instance for up to 15 minutes after its last request and
# bills nothing for that idle time, so a call every 10 minutes holds one instance warm.
# Run it to create the job, or again to recreate it after a change here.
# ============================================================

set -e

# ---- CONFIGURE THESE ----
PROJECT_ID="library4gz"
REGION="asia-southeast1"
JOB="libforgzbe-warm-ping"
SCHEDULE="*/10 * * * *"
# The call is the browser's preflight check on the sign-in address. The server answers it 200
# from its CORS rules alone: no sign-in, no database, and no address added for the ping.
URI="https://libforgzbe-7006272624.asia-southeast1.run.app/api/v1/auth/login"
# Must be an origin security.json's cors.allowedOriginPatterns lets in, or the answer is 403.
ORIGIN="https://w4gz-b4867.web.app"
# --------------------------

echo "==> Ensuring the Cloud Scheduler API is on..."
gcloud services enable cloudscheduler.googleapis.com --project="$PROJECT_ID"

echo "==> Recreating job $JOB..."
gcloud scheduler jobs delete "$JOB" --location="$REGION" --project="$PROJECT_ID" --quiet 2>/dev/null || true

# Created through the Scheduler API: `gcloud scheduler jobs create http` has no OPTIONS method.
# 60 s covers a cold start (about 20 s). No retries: the next run is 10 minutes away anyway.
PARENT="projects/${PROJECT_ID}/locations/${REGION}"
curl -sS --fail-with-body -X POST "https://cloudscheduler.googleapis.com/v1/${PARENT}/jobs" \
  -H "Authorization: Bearer $(gcloud auth print-access-token)" \
  -H "Content-Type: application/json" \
  -d @- <<EOF
{
  "name": "${PARENT}/jobs/${JOB}",
  "description": "Keeps libforgzbe awake (deploy/setup-warm-ping.sh)",
  "schedule": "${SCHEDULE}",
  "timeZone": "Asia/Ho_Chi_Minh",
  "attemptDeadline": "60s",
  "retryConfig": { "retryCount": 0 },
  "httpTarget": {
    "uri": "${URI}",
    "httpMethod": "OPTIONS",
    "headers": { "Origin": "${ORIGIN}", "Access-Control-Request-Method": "POST" }
  }
}
EOF
echo

echo "==> Done. Run it once now with:"
echo "    gcloud scheduler jobs run $JOB --location=$REGION --project=$PROJECT_ID"
