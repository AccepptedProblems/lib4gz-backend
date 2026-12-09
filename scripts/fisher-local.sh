#!/bin/bash
# ============================================================
# Tangerine Fisher on this machine: the main and the live process from the built jar, on the throwaway
# Postgres (the fisher-pg container), never on the real database.
#
#   scripts/fisher-local.sh --db <name> [--main-port 18080] [--live-port 18081] [--logs <dir>]
#                           [--java-opts "<flags>"] [--live-env NAME=VALUE ...]
#                           [--container <image> [--cpus 1] [--memory 1g] [--pg-network <network>]]
#                           [--allow-8080] [-- <command> ...]
#
# With a command, it starts both processes, runs the command and stops both when it ends, passing on its
# exit code. Without one, it keeps both running until Ctrl-C. Both stop, and the command with everything it
# started, on any failure, on Ctrl-C, and on SIGTERM or SIGHUP sent to the launcher alone.
#
# The guard: it starts nothing unless the datasource is the fisher-pg container's database <db>, a database of
# your own (not postgres, not a template): jdbc:postgresql://localhost:55432/<db> from this machine, and from
# inside a container only jdbc:postgresql://host.docker.internal:55432/<db>, or jdbc:postgresql://fisher-pg:5432/<db>
# on a Docker network fisher-pg is on (--pg-network). Every setting is passed explicitly in a cleared environment
# (env -i, or a container given only these variables), with a token key made for this run alone, from an empty
# working directory, so no .env file, no shell variable and no secret reaches either process. Both listen on
# 127.0.0.1 only. Build first: ./gradlew bootJar, or with --container an image built from the repository's
# Dockerfile.
#
# --java-opts takes only these JVM flags, each with a number or a size: -Xss -Xms -Xmx -XX:MaxRAMPercentage=
# -XX:MaxGCPauseMillis= -XX:ReservedCodeCacheSize= -XX:TieredStopAtLevel= -XX:NativeMemoryTracking=, and
# -XX:+UseG1GC -XX:+UseSerialGC. --live-env takes only SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE,
# SERVER_TOMCAT_THREADS_MAX and MALLOC_ARENA_MAX (numbers), and LOGGING_LEVEL_COM_EXAMPLE_LIB4GZ_FISHER_LIVE and
# LOGGING_LEVEL_COM_ZAXXER_HIKARI (a level name). Everything else is refused.
#
# Ports 8080 and 8081 are refused unless --allow-8080 is given: it is for browser play,
# where the web app's local build talks to :8080 and the live server on :8081. Load runs never need it.
#
# --container runs the live process as a container of <image> held to --cpus and --memory (swap off), as Cloud
# Run holds the live service; the main process stays a process of this machine. The container is removed at the
# end; its state (OOMKilled, exit code) is written to <logs>/live-container.json first.
#
# The command gets: FISHER_LOCAL_MAIN (the main process's REST root), FISHER_LOCAL_DB_URL (for pg),
# FISHER_LOCAL_JWT_KEY (the run's key, to sign test tokens), FISHER_LOCAL_LOGS (the run's folder: main.log,
# live.log, main-gc.log, live-gc.log), FISHER_LOCAL_MAIN_PID, FISHER_LOCAL_LIVE_T0 (when the live process or
# container was started, epoch ms), and FISHER_LOCAL_LIVE_PID or, with --container, FISHER_LOCAL_LIVE_CONTAINER.
# ============================================================
set -u
set -f   # no glob expansion of anything given on the command line
# The docker CLI talks to this machine's own daemon, whatever the caller's shell says.
unset DOCKER_HOST DOCKER_CONTEXT

# The live service's JVM flags, sized for the 1 GiB the owner chose for it: the value the live process is given in
# a local run as JAVA_TOOL_OPTIONS. The live service gets the same environment variable from
# deploy/deploy-live.sh, whose LIVE_JAVA_TOOL_OPTIONS must equal this one; they are never part of the image: the same
# image runs the main service on the JVM's defaults.
LIVE_JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=37.5 -XX:+UseG1GC -XX:MaxGCPauseMillis=50"

usage() { sed -n '2,/^# =====/p' "$0" | sed 's/^# \{0,1\}//; /^=====/d'; }

DB=""
MAIN_PORT=18080
LIVE_PORT=18081
LOGS=""
JAVA_OPTS_EXTRA=""
LIVE_ENV=()
IMAGE=""
CPUS=1
MEMORY=1g
PG_NETWORK=""
ALLOW_8080=""
need() { [ $# -ge 2 ] || { echo "fisher-local: $1 needs a value" >&2; exit 2; }; }
while [ $# -gt 0 ]; do
  case "$1" in
    --db) need "$@"; DB="$2"; shift 2 ;;
    --main-port) need "$@"; MAIN_PORT="$2"; shift 2 ;;
    --live-port) need "$@"; LIVE_PORT="$2"; shift 2 ;;
    --logs) need "$@"; LOGS="$2"; shift 2 ;;
    --java-opts) need "$@"; JAVA_OPTS_EXTRA="$JAVA_OPTS_EXTRA $2"; shift 2 ;;
    --live-env) need "$@"; LIVE_ENV+=("$2"); shift 2 ;;
    --container) need "$@"; IMAGE="$2"; shift 2 ;;
    --cpus) need "$@"; CPUS="$2"; shift 2 ;;
    --memory) need "$@"; MEMORY="$2"; shift 2 ;;
    --pg-network) need "$@"; PG_NETWORK="$2"; shift 2 ;;
    --allow-8080) ALLOW_8080=1; shift ;;
    -h|--help) usage; exit 0 ;;
    --) shift; break ;;
    *) echo "fisher-local: unknown argument $1" >&2; exit 2 ;;
  esac
done

refuse() { echo "fisher-local: refused. $1" >&2; exit 2; }

# ---- The guard: these exact datasources, or nothing starts ----
[[ "$DB" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || refuse "Pass --db <name>, a database name; got '$DB'."
[[ "$DB" =~ ^(postgres|template[0-9]*)$ ]] && refuse "'$DB' is not a database of your own."
DATASOURCE_URL="jdbc:postgresql://localhost:55432/$DB"
[[ "$DATASOURCE_URL" =~ ^jdbc:postgresql://localhost:55432/[A-Za-z_][A-Za-z0-9_]*$ ]] \
  || refuse "The datasource must be jdbc:postgresql://localhost:55432/<name>; got '$DATASOURCE_URL'."
# Port 55432 of this machine must be fisher-pg's own, and nothing else's.
docker port fisher-pg 5432/tcp 2>/dev/null | grep -qE ':55432$' \
  || refuse "Port 55432 is not the fisher-pg container's Postgres."
LIVE_DATASOURCE_URL="$DATASOURCE_URL"
if [ -n "$IMAGE" ]; then
  [[ "$IMAGE" =~ ^[a-z0-9][a-z0-9._/-]*(:[A-Za-z0-9_.-]+)?$ ]] || refuse "'$IMAGE' is not an image name."
  if [ -n "$PG_NETWORK" ]; then
    [[ "$PG_NETWORK" =~ ^[A-Za-z0-9][A-Za-z0-9_.-]*$ ]] || refuse "'$PG_NETWORK' is not a network name."
    docker inspect -f '{{json .NetworkSettings.Networks}}' fisher-pg 2>/dev/null | grep -q "\"$PG_NETWORK\"" \
      || refuse "fisher-pg is not on the network '$PG_NETWORK'."
    LIVE_DATASOURCE_URL="jdbc:postgresql://fisher-pg:5432/$DB"
  else
    LIVE_DATASOURCE_URL="jdbc:postgresql://host.docker.internal:55432/$DB"
  fi
  [[ "$LIVE_DATASOURCE_URL" =~ ^jdbc:postgresql://(host\.docker\.internal:55432|fisher-pg:5432)/[A-Za-z_][A-Za-z0-9_]*$ ]] \
    || refuse "A container's datasource must be host.docker.internal:55432 or fisher-pg:5432; got '$LIVE_DATASOURCE_URL'."
  [[ "$CPUS" =~ ^[0-9]+(\.[0-9]+)?$ && "$MEMORY" =~ ^[0-9]+[mg]$ ]] || refuse "--cpus takes a number, --memory e.g. 1g."
  docker image inspect "$IMAGE" >/dev/null 2>&1 || refuse "No image '$IMAGE' on this machine."
elif [ -n "$PG_NETWORK" ]; then
  refuse "--pg-network goes with --container."
fi

# Extra settings may tune logs, the pool and the process's memory, never the datasource or a secret: exact names.
for v in "${LIVE_ENV[@]+"${LIVE_ENV[@]}"}"; do
  [[ "$v" =~ ^(SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE|SERVER_TOMCAT_THREADS_MAX|MALLOC_ARENA_MAX)=[0-9]{1,4}$ ]] && continue
  [[ "$v" =~ ^(LOGGING_LEVEL_COM_EXAMPLE_LIB4GZ_FISHER_LIVE|LOGGING_LEVEL_COM_ZAXXER_HIKARI)=(TRACE|DEBUG|INFO|WARN|ERROR|OFF)$ ]] && continue
  refuse "--live-env takes SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE, SERVER_TOMCAT_THREADS_MAX or MALLOC_ARENA_MAX with a number, or LOGGING_LEVEL_COM_EXAMPLE_LIB4GZ_FISHER_LIVE or LOGGING_LEVEL_COM_ZAXXER_HIKARI with a level, only; got '${v%%=*}'."
done
# Extra JVM flags may size the memory, the threads' stacks, the code cache and the collector: exact flags.
SIZE='[0-9]{1,6}[kKmMgG]?'
[[ "$JAVA_OPTS_EXTRA" =~ [[:cntrl:]] ]] && refuse "--java-opts takes flags separated by spaces only."
read -r -a JAVA_OPTS_ARR <<< "$JAVA_OPTS_EXTRA"
for o in "${JAVA_OPTS_ARR[@]+"${JAVA_OPTS_ARR[@]}"}"; do
  [[ "$o" =~ ^-X(ss|ms|mx)$SIZE$ ]] && continue
  [[ "$o" =~ ^-XX:ReservedCodeCacheSize=$SIZE$ ]] && continue
  [[ "$o" =~ ^-XX:MaxRAMPercentage=[0-9]{1,2}(\.[0-9]{1,3})?$ ]] && continue
  [[ "$o" =~ ^-XX:MaxGCPauseMillis=[0-9]{1,5}$ ]] && continue
  [[ "$o" =~ ^-XX:TieredStopAtLevel=[0-4]$ ]] && continue
  [[ "$o" =~ ^-XX:NativeMemoryTracking=(off|summary|detail)$ ]] && continue
  [[ "$o" =~ ^-XX:\+Use(G1|Serial)GC$ ]] && continue
  refuse "--java-opts takes -Xss, -Xms, -Xmx, -XX:ReservedCodeCacheSize=, -XX:MaxRAMPercentage=, -XX:MaxGCPauseMillis=, -XX:TieredStopAtLevel=, -XX:NativeMemoryTracking=, -XX:+UseG1GC and -XX:+UseSerialGC only; got '$o'."
done

[[ "$MAIN_PORT" =~ ^[0-9]{4,5}$ && "$LIVE_PORT" =~ ^[0-9]{4,5}$ && "$MAIN_PORT" != "$LIVE_PORT" ]] \
  && (( MAIN_PORT >= 1024 && MAIN_PORT <= 65535 && LIVE_PORT >= 1024 && LIVE_PORT <= 65535 )) \
  || refuse "Two different ports from 1024 to 65535, please."
for p in "$MAIN_PORT" "$LIVE_PORT"; do
  if [[ "$p" == 8080 || "$p" == 8081 ]] && [ -z "$ALLOW_8080" ]; then
    refuse "Port $p is the browser play's; a load run uses others (pass --allow-8080 for the browser play only)."
  fi
  if lsof -nP -iTCP:"$p" -sTCP:LISTEN >/dev/null 2>&1; then
    refuse "Port $p is taken: $(lsof -nP -iTCP:"$p" -sTCP:LISTEN | tail -1 | awk '{print $1, $2}')."
  fi
done

ROOT="$(cd "$(dirname "$0")/.." && pwd)" || exit 2
JAR=$(find "$ROOT/build/libs" -maxdepth 1 -name '*.jar' ! -name '*-plain.jar' 2>/dev/null | head -1)
[ -n "$JAR" ] || refuse "No jar in build/libs. Run ./gradlew bootJar first."
JAVA_HOME_21=$(/usr/libexec/java_home -v 21 2>/dev/null)
JAVA_BIN="$JAVA_HOME_21/bin/java"
[ -n "$JAVA_HOME_21" ] && env -i "$JAVA_BIN" -version 2>&1 | grep -q 'version "21' || refuse "Java 21 not found."

if [ -z "$LOGS" ]; then
  LOGS=$(mktemp -d "${TMPDIR:-/tmp}/fisher-local.XXXXXX") || refuse "mktemp could not make a logs folder."
fi
mkdir -p "$LOGS" || refuse "Could not make the logs folder '$LOGS'."
RUN="$(cd "$LOGS" && pwd)" || refuse "Could not enter the logs folder '$LOGS'."
# The processes' working directory: new and empty, so Spring's optional .env import and ./config find nothing.
WORK=$(mktemp -d "$RUN/work.XXXXXX") || refuse "mktemp could not make a working directory in $RUN."
[ -n "$WORK" ] && [ -d "$WORK" ] && [ -z "$(ls -A "$WORK")" ] || refuse "The working directory '$WORK' is not a new empty folder."

# A token key for this run alone: both processes and the test's own tokens use it, nothing else does.
KEY=$(env -i /usr/bin/openssl rand -base64 32) && [ -n "$KEY" ] || refuse "openssl could not make a key."
now_ms() { env -i /usr/bin/perl -MTime::HiRes=time -e 'printf "%d\n", time * 1000'; }

SETTINGS=(
  SPRING_DATASOURCE_USERNAME=postgres
  SPRING_DATASOURCE_PASSWORD=pg
  JWT_SECRET_KEY="$KEY"
  SUPABASE_PROJECT_REF=unused-local      # the placeholders with no default; the datasource wins
  SUPABASE_DB_PASSWORD=unused-local
  MAIL_PROVIDER=log
  MAIL_FROM_NAME=Lib4GZ-local
  MAIL_FROM_ADDRESS=
  BREVO_API_KEY=
  GOOGLE_CLIENT_ID=
  API_DOCS_ENABLED=false
  SPRING_JPA_SHOW_SQL=false              # a statement printed per query would weigh on what is measured
)
LIVE_SETTINGS=(
  "${SETTINGS[@]}"
  SPRING_DATASOURCE_URL="$LIVE_DATASOURCE_URL"
  SERVER_PORT="$LIVE_PORT" FISHER_LIVE_ENABLED=true FISHER_LIVE_URL=
  SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=3
  JAVA_TOOL_OPTIONS="$LIVE_JAVA_TOOL_OPTIONS"
  "${LIVE_ENV[@]+"${LIVE_ENV[@]}"}"
)
# A process of this machine is held to its service's size by flags (the main service runs at 512 MiB on Cloud Run;
# the live service has 1 GiB, the owner's choice, set by deploy/deploy-live.sh; one CPU each); a container reads its
# limits from its cgroup. Neither caps the CPU of a process.
MAIN_JVM=(-XX:MaxRAM=512m -XX:ActiveProcessorCount=1)
LIVE_JVM=(-XX:MaxRAM=1g -XX:ActiveProcessorCount=1)
echo "fisher-local: live JAVA_TOOL_OPTIONS $LIVE_JAVA_TOOL_OPTIONS"

# Every child started in the background gets a process group of its own (set -m around each start): the launcher
# stops each one, and the command with everything it started.
MAIN_PID=""
LIVE_PID=""
CONTAINER=""
LOGGER_PID=""
CMD_PID=""
stop_all() {
  trap '' INT TERM HUP
  trap - EXIT
  if [ -n "$CMD_PID" ]; then
    kill -TERM -- "-$CMD_PID" 2>/dev/null
    for _ in $(seq 1 20); do kill -0 -- "-$CMD_PID" 2>/dev/null || break; sleep 0.25; done
    kill -KILL -- "-$CMD_PID" 2>/dev/null
  fi
  if [ -n "$CONTAINER" ]; then
    docker stop -t 20 "$CONTAINER" >/dev/null 2>&1
    docker inspect -f '{"oomKilled":{{.State.OOMKilled}},"exitCode":{{.State.ExitCode}},"error":"{{.State.Error}}","startedAt":"{{.State.StartedAt}}","finishedAt":"{{.State.FinishedAt}}"}' \
      "$CONTAINER" > "$RUN/live-container.json" 2>/dev/null
    echo "fisher-local: live container state $(cat "$RUN/live-container.json" 2>/dev/null)"
    docker rm -f "$CONTAINER" >/dev/null 2>&1
  fi
  for pid in $LIVE_PID $MAIN_PID; do kill -TERM "$pid" 2>/dev/null; done
  for _ in $(seq 1 40); do
    alive=""
    for pid in $LIVE_PID $MAIN_PID; do kill -0 "$pid" 2>/dev/null && alive=1; done
    [ -z "$alive" ] && break
    sleep 0.5
  done
  for pid in $LIVE_PID $MAIN_PID $LOGGER_PID; do kill -KILL "$pid" 2>/dev/null; done
  echo "fisher-local: both processes stopped. Logs in $RUN"
}
trap 'stop_all' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

# Waits until [log] says the application started, or [alive] fails.
await_started() {
  local name="$1" log="$2"; shift 2
  for _ in $(seq 1 240); do
    grep -q 'Started Lib4gzApplication' "$log" 2>/dev/null && { echo "fisher-local: $name is up."; return 0; }
    "$@" || { echo "fisher-local: $name died; the end of $log:" >&2; tail -30 "$log" >&2; return 1; }
    sleep 0.5
  done
  echo "fisher-local: $name did not start in 120 s." >&2
  return 1
}
container_running() { [ "$(docker inspect -f '{{.State.Running}}' "$CONTAINER" 2>/dev/null)" = true ]; }

echo "fisher-local: main process on 127.0.0.1:$MAIN_PORT, datasource $DATASOURCE_URL"
set -m
(cd "$WORK" || exit 2; exec env -i PATH=/usr/bin:/bin HOME="$WORK" LANG=en_US.UTF-8 "${SETTINGS[@]}" \
  SPRING_DATASOURCE_URL="$DATASOURCE_URL" SERVER_ADDRESS=127.0.0.1 \
  SERVER_PORT="$MAIN_PORT" FISHER_LIVE_ENABLED=false FISHER_LIVE_URL="ws://127.0.0.1:$LIVE_PORT" \
  "$JAVA_BIN" "${MAIN_JVM[@]}" -Xlog:gc:file="$RUN/main-gc.log":uptime,time "${JAVA_OPTS_ARR[@]+"${JAVA_OPTS_ARR[@]}"}" -jar "$JAR" \
  > "$RUN/main.log" 2>&1) &
MAIN_PID=$!
set +m
await_started main "$RUN/main.log" kill -0 "$MAIN_PID" || exit 1

if [ -n "$IMAGE" ]; then
  CONTAINER="fisher-live-$(env -i /usr/bin/openssl rand -hex 4)"
  echo "fisher-local: live container $CONTAINER of $IMAGE, --cpus $CPUS --memory $MEMORY, on 127.0.0.1:$LIVE_PORT, datasource $LIVE_DATASOURCE_URL"
  ENV_ARGS=()
  for v in "${LIVE_SETTINGS[@]}"; do ENV_ARGS+=(-e "$v"); done
  NET_ARGS=()
  [ -n "$PG_NETWORK" ] && NET_ARGS=(--network "$PG_NETWORK")
  # JDK_JAVA_OPTIONS (the java launcher's own) adds the GC log and --java-opts, for the measurement alone, beside
  # the service's own flags. Inside the container the server listens on the container's address; only
  # 127.0.0.1 of this machine reaches it.
  FISHER_LOCAL_LIVE_T0=$(now_ms)
  docker run -d --name "$CONTAINER" --cpus "$CPUS" --memory "$MEMORY" --memory-swap "$MEMORY" \
    "${NET_ARGS[@]+"${NET_ARGS[@]}"}" -p "127.0.0.1:$LIVE_PORT:$LIVE_PORT" -v "$RUN:/logs" \
    "${ENV_ARGS[@]}" -e "JDK_JAVA_OPTIONS=-Xlog:gc,gc+init:file=/logs/live-gc.log:uptime,time ${JAVA_OPTS_ARR[*]+"${JAVA_OPTS_ARR[*]}"}" \
    "$IMAGE" > /dev/null || exit 1
  set -m
  docker logs -f "$CONTAINER" > "$RUN/live.log" 2>&1 &
  LOGGER_PID=$!
  set +m
  await_started live "$RUN/live.log" container_running || exit 1
  export FISHER_LOCAL_LIVE_CONTAINER="$CONTAINER"
else
  echo "fisher-local: live process on 127.0.0.1:$LIVE_PORT, datasource $DATASOURCE_URL"
  FISHER_LOCAL_LIVE_T0=$(now_ms)
  set -m
  (cd "$WORK" || exit 2; exec env -i PATH=/usr/bin:/bin HOME="$WORK" LANG=en_US.UTF-8 "${LIVE_SETTINGS[@]}" \
    SERVER_ADDRESS=127.0.0.1 \
    "$JAVA_BIN" "${LIVE_JVM[@]}" -Xlog:gc,gc+init:file="$RUN/live-gc.log":uptime,time "${JAVA_OPTS_ARR[@]+"${JAVA_OPTS_ARR[@]}"}" -jar "$JAR" \
    > "$RUN/live.log" 2>&1) &
  LIVE_PID=$!
  set +m
  await_started live "$RUN/live.log" kill -0 "$LIVE_PID" || exit 1
fi

export FISHER_LOCAL_MAIN="http://127.0.0.1:$MAIN_PORT/api"
export FISHER_LOCAL_DB_URL="postgres://postgres:pg@localhost:55432/$DB"
export FISHER_LOCAL_JWT_KEY="$KEY"
export FISHER_LOCAL_LOGS="$RUN"
export FISHER_LOCAL_MAIN_PID="$MAIN_PID"
export FISHER_LOCAL_LIVE_PID="$LIVE_PID"
export FISHER_LOCAL_LIVE_T0

if [ $# -gt 0 ]; then
  # In the background, in a group of its own, so a signal to the launcher is handled at once and stops it all.
  set -m
  "$@" &
  CMD_PID=$!
  set +m
  wait "$CMD_PID"
  exit $?
fi
echo "fisher-local: running. Ctrl-C stops both."
wait
