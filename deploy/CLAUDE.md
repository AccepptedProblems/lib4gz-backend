# deploy

Owns: getting the backend onto Google Cloud Run, and running it locally with the real
secrets. Run nothing here unless the owner asks for a deploy.

## Facts

- Target: project `library4gz`, region `asia-southeast1`, two services from one image:
  `libforgzbe` (the main server, `deploy.sh`) and `libforgzbe-live` (Tangerine Fisher's live
  server, `deploy-live.sh`).
- A release is a push. A push to `production` on GitHub deploys by itself: a Cloud Build
  trigger builds the `Dockerfile` and updates the service to the new image, in about six
  minutes. So a push needs the owner's word as a deploy does, and a push that carries a
  migration applies it to the real database.
- The trigger changes the image only, and of `libforgzbe` only. Secrets, environment
  variables, memory and instance limits stay as the last run of `deploy.sh` set them.
  `libforgzbe-live` keeps the image and settings its last run of `deploy-live.sh` gave it.
- `deploy.sh` builds with Cloud Build, pushes to Artifact Registry and deploys the working
  tree, pushed or not. Run it only for a change to those settings, and never while the
  trigger's build of a push is running: the two deploys conflict and one fails.
  `gcloud builds list --project library4gz` shows a running build.
- `deploy-live.sh` builds no image: it reads the image `libforgzbe` runs now and deploys that
  same image as `libforgzbe-live`, at 1Gi, one CPU, `--scaling=auto`, 0 to 1 instances,
  concurrency 1000, timeout 3600 s, with `FISHER_LIVE_ENABLED=true`,
  `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=3` and the live JVM flags. It never sets
  `FISHER_LIVE_URL`. It stops if the image cannot be read, and prints the live address last.
  Its `--set-env-vars` list is split on `|` (gcloud's `^|^` form) because the flags hold
  spaces: no value there may hold a `|`.
- The live address lives in `deploy.sh` alone, as `FISHER_LIVE_URL` (`wss://` plus the live
  service's host), and `deploy.sh` sets it on `libforgzbe`. A live address Google gives that
  differs from it is corrected in `deploy.sh`.
- Order: `libforgzbe` first, then `deploy-live.sh` (it copies the main service's image), then
  the address is switched on `libforgzbe`. Run `deploy.sh` only once `libforgzbe-live` exists:
  it turns rooms on with that address.
- Secrets come from Google Secret Manager at runtime: `SUPABASE_PROJECT_REF`,
  `SUPABASE_DB_PASSWORD`, `JWT_SECRET_KEY`, `BREVO_API_KEY`, `GOOGLE_CLIENT_ID`.
- `MAIL_PROVIDER`, `MAIL_FROM_NAME` and `MAIL_FROM_ADDRESS` are plain environment
  variables set by `deploy.sh` and `deploy-live.sh`, with defaults `brevo`, `Lib4GZ`,
  `no-reply@library4gz.com`.
- `setup-secrets.sh` only adds versions. A secret that does not exist yet must be created
  first: `gcloud secrets create <NAME> --replication-policy=automatic --project=library4gz`.
- `run-local.sh [gradle task]` pulls the five secrets and runs `bootRun`. It needs
  `gcloud auth login` with access to the project. It does not pull `MAIL_PROVIDER`, so a
  local run prints one-time codes to the console unless the shell or a `.env` file sets it.
- A new secret must be added in four places: `setup-secrets.sh`, `--set-secrets` in
  `deploy.sh` and in `deploy-live.sh`, and the list in `run-local.sh`. Also add it to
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
- `libforgzbe` runs at 512Mi. `libforgzbe-live` runs at 1 GiB and one CPU, the owner's
  decision; `scripts/fisher-local.sh` copies that size for a local run: its `--memory 1g`
  default for a live container and `-XX:MaxRAM=1g` for a live process of this machine. Never
  give the live service 512Mi: in a Linux container
  held to one CPU and 512 MiB, with those flags, the kernel killed the live server for memory
  within about 20 s of the first sign-ins; at 1 GiB, 30 rooms of 30 held, with a memory peak of
  860 to 893 MB.
