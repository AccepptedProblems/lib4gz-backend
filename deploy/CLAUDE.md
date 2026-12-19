# deploy

Owns: getting the backend onto Google Cloud Run, and running it locally with the real
secrets. Run nothing here unless the owner asks for a deploy.

## Facts

- Target: project `library4gz`, region `asia-southeast1`, two services from one image:
  `libforgzbe` (the main server, `deploy.sh`) and `libforgzbe-live` (Tangerine Fisher's live
  server, `deploy-live.sh`).
- A release is a push. A push to `production` on GitHub deploys by itself: a Cloud Build
  trigger runs four steps: build the `Dockerfile`, push the image, update `libforgzbe`, then
  update `libforgzbe-live` with the same image ("Deploy live"). So a push needs the owner's
  word as a deploy does, a push that carries a migration applies it to the real database, and
  a push restarts the live service: a game running then is interrupted and resumes after the
  restart wait.
- The trigger changes the image only, of both services. Secrets, environment variables,
  memory and instance limits stay as the last run of `deploy.sh` (for `libforgzbe`) and
  `deploy-live.sh` (for `libforgzbe-live`) set them.
- `deploy.sh` builds with Cloud Build, pushes to Artifact Registry and deploys the working
  tree, pushed or not, to `libforgzbe` only: afterwards the two services run different images
  until the next push or a run of `deploy-live.sh`. Run it only for a change to `libforgzbe`'s
  settings (`FISHER_LIVE_URL` included), and never while the trigger's build of a push is
  running: the two deploys conflict and one fails. `gcloud builds list --project library4gz`
  shows a running build.
- `deploy-live.sh` is needed only to change the live service's settings or to recreate it.
  It builds no image: it reads the image `libforgzbe` runs now and deploys that same image as
  `libforgzbe-live`, at 1Gi, one CPU, `--scaling=auto`, 0 to 1 instances, concurrency 1000, timeout 3600 s, with `FISHER_LIVE_ENABLED=true`,
  `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=3` and the live JVM flags. It never sets
  `FISHER_LIVE_URL`. It stops if the image cannot be read, and prints the live address last.
  Its `--set-env-vars` list is split on `|` (gcloud's `^|^` form) because the flags hold
  spaces: no value there may hold a `|`.
- `FISHER_LIVE_URL` is set on `libforgzbe`, and `deploy.sh` carries it (`wss://` plus the
  live service's project-number host). Google gives the service a second address form,
  `https://libforgzbe-live-<hash>-as.a.run.app`, for the same service. The trigger leaves
  the variable as it is.
- Limits of the live service. It is capped at one instance (`--max-instances 1`): rooms live in
  memory: more than one instance would split a room. A socket is cut after 60 minutes by the
  platform's request timeout (`--timeout 3600`). The instance sleeps at zero, so the first join
  after a quiet spell waits for a cold start. CPU is throttled while no request
  is open.
- `deploy.sh` always sets `FISHER_LIVE_URL`, which turns rooms on. To create the services from
  nothing, run `deploy.sh`, then `deploy-live.sh` (it copies `libforgzbe`'s image). Between
  the two runs an Open room succeeds and its room cannot be reached.
- Secrets come from Google Secret Manager at runtime: `SUPABASE_PROJECT_REF`,
  `SUPABASE_DB_PASSWORD`, `JWT_SECRET_KEY`, `BREVO_API_KEY`, `GOOGLE_CLIENT_ID`, and the two
  photo storage secrets `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY`. The R2 bucket's name and
  account id are plain values in `application.yaml`, not secrets.
- `STORAGE_PROVIDER=r2` is the one plain environment variable `deploy.sh` adds for photo
  storage. `deploy-live.sh` sets neither it nor the two secrets: the live service serves no
  upload and starts without them. `deploy.sh` fails, and the old revision keeps
  serving, when any secret it names is missing, has no version, or cannot be read by the Cloud
  Run service account (the project number's `-compute@developer.gserviceaccount.com`, as
  `setup-secrets.sh` builds it). Before the first run with the two storage secrets, create
  them, add a version to each, and grant that account `roles/secretmanager.secretAccessor` on
  each, as the loop in `setup-secrets.sh` does.
- `MAIL_PROVIDER`, `MAIL_FROM_NAME` and `MAIL_FROM_ADDRESS` are plain environment
  variables set by `deploy.sh` and `deploy-live.sh`, with defaults `brevo`, `Lib4GZ`,
  `no-reply@library4gz.com`.
- `setup-secrets.sh` only adds versions. A secret that does not exist yet must be created
  first: `gcloud secrets create <NAME> --replication-policy=automatic --project=library4gz`.
- `run-local.sh [gradle task]` pulls the seven secrets and runs `bootRun`. It needs
  `gcloud auth login` with access to the project. It does not pull `MAIL_PROVIDER`, so a
  local run prints one-time codes to the console unless the shell or a `.env` file sets it. It
  does not pull `STORAGE_PROVIDER` either, so a local run keeps photo storage off (photo calls
  answer 503) unless the shell or a `.env` file sets `r2`.
- A new secret must be added in four places: `setup-secrets.sh`, `--set-secrets` in
  `deploy.sh` and in `deploy-live.sh`, and the list in `run-local.sh`. The two storage
  secrets are the exception: `deploy-live.sh` leaves them out. Also add it to
  `../.env.example`.
- Neither script sets `API_DOCS_ENABLED`, so production does not serve the API
  document. Keep it that way.
- This folder is left out of the Docker and Cloud Build contexts.
- The image carries no JVM flag: both services run the same image, and `libforgzbe` keeps the
  JVM's defaults. Tangerine Fisher's live service takes its flags from its own environment
  variable `JAVA_TOOL_OPTIONS`, which the JVM reads by itself. They live twice, as
  `LIVE_JAVA_TOOL_OPTIONS` in `deploy-live.sh` and in `scripts/fisher-local.sh` (the value a
  local live process is given): a change to one is a change to both. Never move them into the
  `Dockerfile`.
- `deploy.sh` sets `libforgzbe` to 1Gi, the owner's decision; `scripts/fisher-local.sh` copies
  that size as `-XX:MaxRAM=1g` for a local main process. The running service changes size only
  when `deploy.sh` runs or with `gcloud run services update libforgzbe --memory 1Gi`; a push
  leaves its size alone. Never give the main service 512Mi: at rest the server takes about
  460 MiB, and at 512 MiB the platform killed it for memory 16 times in the week to 2026-12-13.
- `libforgzbe-live` runs at 1 GiB and one CPU, the owner's
  decision; `scripts/fisher-local.sh` copies that size for a local run: its `--memory 1g`
  default for a live container and `-XX:MaxRAM=1g` for a live process of this machine. Never
  give the live service 512Mi: in a Linux container
  held to one CPU and 512 MiB, with those flags, the kernel killed the live server for memory
  within about 20 s of the first sign-ins; at 1 GiB, 30 rooms of 30 held, with a memory peak of
  860 to 893 MB.
