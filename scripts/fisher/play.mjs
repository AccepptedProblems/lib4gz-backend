// Tangerine Fisher's load test: pretend players for every room of seed.mjs's manifest, all rooms at once, each
// person on a WebSocket of their own, speaking the plan's Live messages as a browser does. Run it through
// ../fisher-local.sh after seed.mjs:
//
//   node play.mjs --manifest <manifest.json> [--rooms 30] [--workers 6] [--lobby-ms 30000] [--seed 1]
//
// Per room: the teacher opens a room over REST, connects and watches; 30 students read the open room over REST,
// connect, pick a fish and tap at the limit (4 a second) through the lobby; the teacher starts; every student taps at
// the limit through the start countdown, answers every question by a plan drawn from a seeded random source, and taps
// at the limit through every break.
// A few open a second connection, one of them in a break, a few drop and come back. The script keeps its own count of every score and checks it against every `reveal`, the
// final `ended` and the ranking read over REST; any close it did not cause fails the run.
//
// Hook answers come from the script's own taps. Every hook tap is followed by a ping on the same connection, and the
// server's receive time of the tap is bounded: at least the server's clock when it was sent, at most the pong's `now`
// and the server's clock when its swim arrived here. Server-clock readings come from `pong.now`: each pong bounds the
// offset between this machine's clock and the server's (pongs within 30 s are used). From those bounds against the
// clock's start, the question's end, the fish's earlier bite and the tap limit, each tap must be taken, must be
// dropped, or may be either; a tap that must be taken needs its swim, one that must be dropped must have none, and a
// swim's `at` must lie in its tap's bounds. The player's outcome, hook and points come from the last tap taken, over
// every way the taps that may be either went, and the server's reveal line must be one of those, its points within
// the bounds. The server's own stamps (`swim.at`, `opensAt`) are checked against its line as well, exactly. A net
// answer's receive time is bounded the same way: after the server-clock reading before the send, before the reading
// after its `locked`. Where the server's points lie in the bounds, the script counts the server's figure. Everything
// else (outcome, streak, net torn or pulled, places) is exact. Mismatches are counted per class.
//
// A question's end comes from its reveal's nextAt. A hook question that ends before its deadline must have every
// member the script knows connected bitten, and end at the last of those bites. A net question's deadline follows from
// the answers taken and must match the last `clock`; it ends at that deadline, at the answer that pulled the deadline
// in, or before it at the last answer once every member the script knows connected has answered. A hook tap with
// neither a swim nor a pong is undecidable; more than UNDECIDABLE_MAX_SHARE of them fails the run.
//
// Reads from the launcher: FISHER_LOCAL_MAIN, FISHER_LOCAL_LOGS, FISHER_LOCAL_MAIN_PID, FISHER_LOCAL_LIVE_T0 (the cold
// start is measured from it to the first `joined`), and FISHER_LOCAL_LIVE_PID or
// FISHER_LOCAL_LIVE_CONTAINER: a live container is sampled from its cgroup (memory, CPU, throttling) and its java's
// /proc (threads, write system calls), and the run is summed up per phase: the lobby, while every room taps, and
// the game.
// Writes <FISHER_LOCAL_LOGS>/play-result.json and prints a summary. Exits 1 on any mismatch, on a live server killed
// for memory or gone at the end, on too many undecidable hook taps, and unless every final score was checked.

import { execFile } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { monitorEventLoopDelay } from 'node:perf_hooks';
import { fileURLToPath } from 'node:url';
import { isMainThread, parentPort, Worker, workerData } from 'node:worker_threads';

const HOOKS = [[260, 330], [620, 330], [980, 330], [1340, 330]];
/** The hook spots a question uses: the indexes of its options that are not null. */
const usedSpots = (options) => options.flatMap((o, h) => (o === null ? [] : [h]));
/** The spots a question of [count] options must use: the server's `Rules.usedHooks`. */
const SPOTS_FOR = { 2: [1, 2], 3: [0, 1, 2], 4: [0, 1, 2, 3] };
const TAP_MS = 250;            // the limit: 4 taps a second
const SIGNING_IN = 8;          // connections a worker lets sign in at once; 6 workers stay under max-unsigned (50)
const REVEAL_MS = 5000;        // the plan's reveal-ms: a reveal's nextAt is its question's end plus this
const BREAK_MS = 10000;         // the plan's break-ms: a break starts at a reveal's nextAt and ends this much later
const START_MS = 4000;         // the plan's start-ms: the start countdown, a break marked first before question 1
const MISS_CAP = 200;          // mismatches kept per room and class; every one is counted
// Hook taps with neither a swim nor a pong have an open-ended receive time, so nothing about them is checked. The
// last good run had 0 of 6,601, and a run with a 5 s stall of the host 12 (0.18%). A server that withheld the pong
// of every tap it dropped near the end would leave about 5% of the taps so: more than 0.5% fails the run.
const UNDECIDABLE_MAX_SHARE = 0.005;
/** One swim, whoever sends it: the server sends a fish's swim again, unchanged, at a hook question's open and a break's start. */
const swimKey = (w) => `${w.at}|${w.from.x},${w.from.y}|${w.to.x},${w.to.y}`;
const now = () => performance.timeOrigin + performance.now();
const sleep = (ms) => new Promise((r) => setTimeout(r, Math.max(0, ms)));

/** The plan's Points row, in whole numbers. */
function points(e, c) {
  const x = Math.min(Math.max(e, 0), c);
  return 500 + Math.floor((1000 * (c - x) + c) / (2 * c));
}

/** The plan's Matching row: NFC, trimmed, inner spaces made one, case ignored, accents kept. */
const matchText = (s) => s.normalize('NFC').trim().replace(/\s+/g, ' ').toLowerCase();

function rng(seed) {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function arg(name, fallback) {
  const i = process.argv.indexOf(`--${name}`);
  return i > 0 ? process.argv[i + 1] : fallback;
}

async function rest(main, method, url, token, body) {
  const res = await fetch(`${main}${url}`, {
    method,
    headers: { access_token: token, ...(body ? { 'Content-Type': 'application/json' } : {}) },
    body: body ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  if (!res.ok) throw new Error(`${method} ${url} answered ${res.status}: ${text.slice(0, 200)}`);
  return text ? JSON.parse(text) : null;
}

const fisher = (courseId) => `/v1/courses/${courseId}/games/tangerine-fisher`;

const pct = (xs, p) => {
  if (!xs.length) return null;
  const s = [...xs].sort((a, b) => a - b);
  return s[Math.min(s.length - 1, Math.ceil((p / 100) * s.length) - 1)];
};

// =====================================================================================================
// The main thread: cleans up, starts the workers, samples the live process, reads the logs, sums up.
// =====================================================================================================

async function mainThread() {
  const manifestPath = arg('manifest');
  const MAIN = process.env.FISHER_LOCAL_MAIN;
  const LOGS = process.env.FISHER_LOCAL_LOGS;
  if (!manifestPath || !MAIN || !LOGS) {
    console.error('play: needs --manifest and the launcher\'s FISHER_LOCAL_MAIN and FISHER_LOCAL_LOGS.');
    process.exit(2);
  }
  const manifest = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
  const roomCount = Number(arg('rooms', manifest.rooms.length));
  const workers = Number(arg('workers', 6));
  const lobbyMs = Number(arg('lobby-ms', 30000));
  const seed = Number(arg('seed', 1));
  const rooms = manifest.rooms.slice(0, roomCount);

  // A room left open by an earlier run blocks its course: its host closes it.
  for (const r of rooms) {
    const open = await rest(MAIN, 'GET', `${fisher(r.courseId)}/rooms/open`, r.teacher.token);
    if (open.room) await rest(MAIN, 'DELETE', `${fisher(r.courseId)}/rooms/${open.room.id}`, r.teacher.token);
  }

  const received = new Map();   // worker -> frames received so far
  const marks = { lobbyStart: [], lobbyEnd: [], firstJoined: [] };
  const sampler = process.env.FISHER_LOCAL_LIVE_CONTAINER
    ? startContainerSampler(process.env.FISHER_LOCAL_LIVE_CONTAINER, Number(process.env.FISHER_LOCAL_MAIN_PID), received)
    : startSampler(Number(process.env.FISHER_LOCAL_LIVE_PID), Number(process.env.FISHER_LOCAL_MAIN_PID));
  const started = Date.now();
  const self = fileURLToPath(import.meta.url);
  const results = [];
  const workerStats = [];
  await Promise.all(Array.from({ length: workers }, (_, w) => new Promise((resolve) => {
    const mine = rooms.filter((_, i) => i % workers === w);
    if (!mine.length) return resolve();
    const worker = new Worker(self, { workerData: { rooms: mine, main: MAIN, lobbyMs, seed: seed * 1000 + w } });
    worker.on('message', (m) => {
      if (m.progress !== undefined) received.set(w, m.progress);
      if (m.mark) marks[m.mark].push(m.t);
      if (m.firstJoined) marks.firstJoined.push(m.firstJoined);
      if (m.room) results.push(m.room);
      if (m.stats) workerStats.push(m.stats);
    });
    worker.on('error', (e) => {
      results.push({ courseId: `worker ${w}`, finished: false, mismatches: { worker: [`worker crashed: ${e.stack}`] }, mismatchCounts: { worker: 1 } });
      resolve();
    });
    worker.on('exit', resolve);
  })));
  const wallMs = Date.now() - started;
  const samples = await sampler.stop();
  const liveState = await liveAtEnd();

  const gameIds = new Set(results.map((r) => r.gameId).filter(Boolean));
  const expectedScores = rooms.reduce((n, r) => n + r.students.length, 0);
  const summary = summarise({ results, workerStats, samples, wallMs, gameIds, LOGS, roomCount, lobbyMs, expectedScores });
  const t0 = Number(process.env.FISHER_LOCAL_LIVE_T0);
  const firstJoined = marks.firstJoined.length ? Math.min(...marks.firstJoined) : null;
  summary.coldStart = {
    liveStartToFirstJoinedMs: t0 && firstJoined ? firstJoined - t0 : null,
    liveReadyAfterS: liveReadySeconds(path.join(LOGS, 'live.log')),
    scriptStartToFirstJoinedMs: firstJoined ? firstJoined - started : null,
  };
  if (!t0) summary.failures.push('FISHER_LOCAL_LIVE_T0 is not set: run this through scripts/fisher-local.sh');
  if (samples.container) summary.container = containerSummary(samples, marks, started + wallMs);
  // A live server killed or gone fails the run in its own right, whatever the rooms saw.
  summary.liveAtEnd = liveState;
  if (liveState.oomKilled) summary.failures.push('the kernel killed the live container for memory (OOMKilled)');
  if (summary.container?.oomKills) summary.failures.push(`the live container's cgroup counted ${summary.container.oomKills} OOM kills`);
  if (!liveState.running) summary.failures.push(`the live server was not running at the end: ${JSON.stringify(liveState)}`);
  fs.writeFileSync(path.join(LOGS, 'play-result.json'), JSON.stringify({ summary, results, workerStats, samples }, null, 1));
  print(summary);
  process.exit(summary.failures.length ? 1 : 0);
}

/** Whether the live server still runs at the end, and for a container whether the kernel killed it for memory. */
async function liveAtEnd() {
  const container = process.env.FISHER_LOCAL_LIVE_CONTAINER;
  if (!container) {
    try {
      process.kill(Number(process.env.FISHER_LOCAL_LIVE_PID), 0);
      return { running: true };
    } catch {
      return { running: false };
    }
  }
  const out = await new Promise((res) => execFile('docker', ['inspect', '-f', '{{.State.Running}} {{.State.OOMKilled}} {{.State.ExitCode}}', container],
    (err, o) => res(err ? '' : o.trim())));
  const [running, oomKilled, exitCode] = out.split(' ');
  return { running: running === 'true', oomKilled: oomKilled === 'true', exitCode: exitCode === undefined ? null : Number(exitCode) };
}

/** "process running for X" of the live log's start line: from the JVM's start to the server's readiness. */
function liveReadySeconds(file) {
  const m = readLog(file).map((l) => /Started Lib4gzApplication.*\(process running for ([\d.]+)\)/.exec(l)).find(Boolean);
  return m ? Number(m[1]) : null;
}

/** Every 2 s: the live process's RSS, CPU time and threads; the main process's RSS. */
function startSampler(livePid, mainPid) {
  const samples = [];
  let flags = null;
  const run = (cmd, args) => new Promise((res) => execFile(cmd, args, (err, out) => res(err ? '' : out)));
  const tick = async () => {
    const t = Date.now();
    const [live, threads, main] = await Promise.all([
      run('ps', ['-o', 'rss=,time=', '-p', String(livePid)]),
      run('ps', ['-M', '-p', String(livePid)]),
      run('ps', ['-o', 'rss=', '-p', String(mainPid)]),
    ]);
    const [rss, time] = live.trim().split(/\s+/);
    if (!rss) return;
    const [mm, ss] = time.split(':');
    samples.push({
      t, liveRssKb: Number(rss), liveCpuS: Number(mm) * 60 + Number(ss),
      liveThreads: Math.max(0, threads.trim().split('\n').length - 1), mainRssKb: Number(main.trim()) || null,
    });
  };
  const timer = setInterval(tick, 2000);
  tick();
  run('/usr/libexec/java_home', ['-v', '21']).then((home) =>
    run(`${home.trim()}/bin/jcmd`, [String(livePid), 'VM.flags']).then((out) => { flags = out.trim(); }));
  return {
    stop: async () => {
      clearInterval(timer);
      await tick();
      return { samples, liveVmFlags: flags };
    },
  };
}

/**
 * Every second, a live container's own counts: the cgroup's memory (current, peak, anon, file, OOM kills) and CPU
 * (usage, periods throttled and time throttled), and its java's (pid 1) resident size, threads and write system
 * calls; with the frames the pretend players have received so far.
 */
function startContainerSampler(container, mainPid, received) {
  const samples = [];
  const run = (cmd, args) => new Promise((res) => execFile(cmd, args, (err, out) => res(err ? '' : out)));
  const script = 'cd /sys/fs/cgroup && echo "current $(cat memory.current)" && echo "peak $(cat memory.peak)" && ' +
    'cat memory.stat memory.events cpu.stat && grep -E "^(VmRSS|Threads):" /proc/1/status && cat /proc/1/io';
  const tick = async () => {
    const t = Date.now();
    const frames = [...received.values()].reduce((a, b) => a + b, 0);
    const [out, main] = await Promise.all([
      run('docker', ['exec', container, 'sh', '-c', script]),
      run('ps', ['-o', 'rss=', '-p', String(mainPid)]),
    ]);
    if (!out) return;
    const v = {};
    for (const line of out.split('\n')) {
      const m = /^(\w+):?\s+(\d+)/.exec(line);
      if (m && !(m[1] in v)) v[m[1]] = Number(m[2]);
    }
    samples.push({
      t, frames, memCurrent: v.current, memPeak: v.peak, anon: v.anon, file: v.file, kernel: v.kernel, sock: v.sock,
      oomKill: v.oom_kill, cpuUsec: v.usage_usec, periods: v.nr_periods, throttled: v.nr_throttled,
      throttledUsec: v.throttled_usec, rssKb: v.VmRSS, threads: v.Threads, syscw: v.syscw,
      mainRssKb: Number(main.trim()) || null,
    });
  };
  const timer = setInterval(tick, 1000);
  tick();
  return {
    stop: async () => {
      clearInterval(timer);
      await tick();
      return { samples, container: true };
    },
  };
}

/** The container's numbers for the whole run, the lobby (while every room taps) and the game. */
function containerSummary(samples, marks, endT) {
  const s = samples.samples;
  const mb = (b) => (b == null ? null : Math.round(b / 1048576));
  const span = (from, to) => {
    const a = s.find((x) => x.t >= from);
    const b = [...s].reverse().find((x) => x.t <= to);
    if (!a || !b || b.t <= a.t) return null;
    const secs = (b.t - a.t) / 1000;
    const inside = s.filter((x) => x.t >= a.t && x.t <= b.t);
    const frames = b.frames - a.frames;
    const writes = b.syscw - a.syscw;
    return {
      seconds: +secs.toFixed(1),
      cpuPercentOfOneCore: Math.round((b.cpuUsec - a.cpuUsec) / 1e4 / secs),
      periods: b.periods - a.periods,
      throttledPeriods: b.throttled - a.throttled,
      throttledMs: Math.round((b.throttledUsec - a.throttledUsec) / 1000),
      framesReceivedPerSecond: Math.round(frames / secs),
      writeCallsPerSecond: Math.round(writes / secs),
      framesPerWrite: writes ? +(frames / writes).toFixed(2) : null,
      memCurrentMaxMb: mb(Math.max(...inside.map((x) => x.memCurrent))),
      threadsMax: Math.max(...inside.map((x) => x.threads)),
    };
  };
  const last = s[s.length - 1] ?? {};
  const lobbyFrom = marks.lobbyStart.length ? Math.max(...marks.lobbyStart) : null;
  const lobbyTo = marks.lobbyEnd.length ? Math.min(...marks.lobbyEnd) : null;
  const gameFrom = marks.lobbyEnd.length ? Math.max(...marks.lobbyEnd) + 1500 : null;
  return {
    memoryPeakMb: mb(last.memPeak),
    memCurrentMaxMb: mb(Math.max(...s.map((x) => x.memCurrent))),
    anonMaxMb: mb(Math.max(...s.map((x) => x.anon ?? 0))),
    fileAtMaxMb: mb(s.reduce((a, x) => (x.memCurrent > a.memCurrent ? x : a), s[0] ?? {}).file),
    rssMaxMb: Math.round(Math.max(...s.map((x) => x.rssKb ?? 0)) / 1024),
    oomKills: last.oomKill ?? null,
    threadsMax: Math.max(...s.map((x) => x.threads ?? 0)),
    throttledPeriods: last.throttled - (s[0]?.throttled ?? 0),
    throttledMs: Math.round((last.throttledUsec - (s[0]?.throttledUsec ?? 0)) / 1000),
    whole: s.length > 1 ? span(s[0].t, endT) : null,
    lobby: lobbyFrom != null && lobbyTo > lobbyFrom ? span(lobbyFrom, lobbyTo) : null,
    game: gameFrom != null ? span(gameFrom, endT) : null,
  };
}

function summarise({ results, workerStats, samples, wallMs, gameIds, LOGS, roomCount, lobbyMs, expectedScores }) {
  const failures = [];
  const finished = results.filter((r) => r.finished).length;
  if (finished !== roomCount) failures.push(`${finished} of ${roomCount} rooms finished`);
  // Every class of mismatch is counted on its own, so one class cannot hide another behind a cap.
  const mismatchesByClass = {};
  const mismatchSamples = {};
  for (const r of results) {
    for (const [cls, n] of Object.entries(r.mismatchCounts ?? {})) mismatchesByClass[cls] = (mismatchesByClass[cls] ?? 0) + n;
    for (const [cls, list] of Object.entries(r.mismatches ?? {})) {
      const kept = (mismatchSamples[cls] ??= []);
      for (const m of list) if (kept.length < 5) kept.push(`${r.courseId}: ${m}`);
    }
  }
  const mismatchCount = Object.values(mismatchesByClass).reduce((a, b) => a + b, 0);
  if (mismatchCount) failures.push(`${mismatchCount} mismatches (${Object.entries(mismatchesByClass).map(([c, n]) => `${c} ${n}`).join(', ')})`);
  const unexpected = results.flatMap((r) => (r.unexpectedCloses ?? []).map((c) => `${r.courseId}: ${c}`));
  if (unexpected.length) failures.push(`${unexpected.length} closes the script did not cause`);
  const closes = {};
  for (const r of results) for (const [code, n] of Object.entries(r.closes ?? {})) closes[code] = (closes[code] ?? 0) + n;

  // ---- The live process's log: each question's planned and real end ----
  const liveLog = readLog(path.join(LOGS, 'live.log'));
  const ends = [];
  const endAt = new Map();
  for (const line of liveLog) {
    const m = /Tangerine Fisher game (\S+) question (\d+): planned end (\d+), real end (\d+), late (-?\d+) ms/.exec(line);
    if (m && gameIds.has(m[1])) {
      ends.push(Number(m[5]));
      endAt.set(`${m[1]}#${m[2]}`, logTime(line));
    }
  }
  const expectedEnds = roomCount * 10;
  if (ends.length !== expectedEnds) failures.push(`${ends.length} end lines logged, ${expectedEnds} expected`);
  const over100 = ends.filter((l) => l > 100).length;
  if (over100) failures.push(`${over100} questions ended more than 100 ms late`);

  // ---- Saves: from a question's end to its save's answer (with LiveRoom at DEBUG) ----
  const saveMs = [];
  const pendingSave = new Map(endAt);
  for (const line of liveLog) {
    const m = /save \d+ \((QUESTION_END|END)\) of game (\S+) answered (\w+)/.exec(line);
    if (!m || !gameIds.has(m[2])) continue;
    for (const [key, t] of pendingSave) {
      if (key.startsWith(`${m[2]}#`) && t != null && logTime(line) >= t) {
        saveMs.push(logTime(line) - t);
        pendingSave.delete(key);
        break;
      }
    }
    if (m[3] !== 'OK') failures.push(`a save answered ${m[3]}: ${line.slice(0, 160)}`);
  }
  const hikari = liveLog.map((l) => /waiting=(\d+)/.exec(l)).filter(Boolean).map((m) => Number(m[1]));
  const poolTimeouts = liveLog.filter((l) => /Connection is not available/.test(l)).length;
  if (poolTimeouts) failures.push(`${poolTimeouts} pool timeouts on the live process`);

  // ---- Memory ----
  const oom = ['live.log', 'main.log'].flatMap((f) => readLog(path.join(LOGS, f)).filter((l) => /OutOfMemoryError/.test(l)));
  if (oom.length) failures.push(`OutOfMemoryError: ${oom[0].slice(0, 160)}`);
  const gc = parseGc(path.join(LOGS, 'live-gc.log'));
  const gcInit = parseGcInit(path.join(LOGS, 'live-gc.log'));
  const liveErrors = liveLog.filter((l) => / ERROR /.test(l));
  const mainErrors = readLog(path.join(LOGS, 'main.log')).filter((l) => / ERROR /.test(l));
  if (liveErrors.length) failures.push(`${liveErrors.length} ERROR lines in the live log`);
  if (mainErrors.length) failures.push(`${mainErrors.length} ERROR lines in the main log`);

  const s = samples.samples;
  const cpu = [];
  const cpuS = (x) => (x.liveCpuS !== undefined ? x.liveCpuS : x.cpuUsec / 1e6);
  for (let i = 1; i < s.length; i++) cpu.push((100 * (cpuS(s[i]) - cpuS(s[i - 1]))) / ((s[i].t - s[i - 1].t) / 1000));
  const scores = results.reduce((a, r) => ({
    finalChecked: a.finalChecked + (r.finalChecked ?? 0), lines: a.lines + (r.linesChecked ?? 0),
  }), { finalChecked: 0, lines: 0 });
  if (scores.finalChecked !== expectedScores) failures.push(`${scores.finalChecked} of ${expectedScores} final scores equal the script's own count`);
  const tapsAll = results.reduce((a, r) => ({ sent: a.sent + (r.taps?.sent ?? 0), undecidable: a.undecidable + (r.taps?.undecidable ?? 0) }), { sent: 0, undecidable: 0 });
  const undecidableMax = Math.floor(UNDECIDABLE_MAX_SHARE * tapsAll.sent);
  if (tapsAll.undecidable > undecidableMax) {
    failures.push(`${tapsAll.undecidable} of ${tapsAll.sent} hook taps had neither a swim nor a pong (at most ${undecidableMax}, ${100 * UNDECIDABLE_MAX_SHARE}%)`);
  }
  const spread = (xs) => ({ median: pct(xs, 50), p95: pct(xs, 95), max: xs.length ? Math.max(...xs) : null, n: xs.length });
  const widths = results.flatMap((r) => r.netWidths ?? []);
  const hookWidths = results.flatMap((r) => r.hookWidths ?? []);
  const taps = results.reduce((a, r) => {
    for (const [k, v] of Object.entries(r.taps ?? {})) a[k] = (a[k] ?? 0) + v;
    return a;
  }, {});
  return {
    failures,
    roomsFinished: `${finished} of ${roomCount}`,
    finalScores: `${scores.finalChecked} of ${expectedScores} final scores checked equal the script's own count`,
    hookTapsUndecidable: `${tapsAll.undecidable} of ${tapsAll.sent} hook taps had neither a swim nor a pong (at most ${undecidableMax})`,
    wallSeconds: Math.round(wallMs / 1000),
    lobbySeconds: lobbyMs / 1000,
    finalScoresChecked: scores.finalChecked,
    finalScoresExpected: expectedScores,
    revealLinesChecked: scores.lines,
    mismatchCount,
    mismatchesByClass,
    mismatches: mismatchSamples,
    netPointBoundsWidth: { ...spread(widths), answers: widths.length },
    hookPointBoundsWidth: { ...spread(hookWidths), answers: hookWidths.length },
    hookTaps: { ...taps, answersWithMoreThanOneWay: results.reduce((n, r) => n + (r.hookAmbiguous ?? 0), 0) },
    hookTapReceiveBoundsMs: spread(results.flatMap((r) => r.tapBoundsMs ?? [])),
    closesByCode: closes,
    unexpectedCloses: unexpected.slice(0, 40),
    lateMs: {
      lines: ends.length, min: ends.length ? Math.min(...ends) : null, median: pct(ends, 50), p95: pct(ends, 95),
      max: ends.length ? Math.max(...ends) : null, over100,
    },
    saveAfterEndMs: { saves: saveMs.length, median: pct(saveMs, 50), p95: pct(saveMs, 95), max: saveMs.length ? Math.max(...saveMs) : null },
    hikariWaitingMax: hikari.length ? Math.max(...hikari) : null,
    poolTimeouts,
    live: {
      maxHeap: gcInit.maxHeap ?? (/MaxHeapSize=(\d+)/.exec(samples.liveVmFlags ?? '')?.[1] ? `${Math.round(Number(/MaxHeapSize=(\d+)/.exec(samples.liveVmFlags)[1]) / 1048576)} MB` : null),
      gc: gcInit.gc ?? /UseSerialGC|UseG1GC|UseParallelGC|UseZGC/.exec(samples.liveVmFlags ?? '')?.[0] ?? null,
      cpusSeen: gcInit.cpus,
      memorySeen: gcInit.memory,
      peakRssMb: s.length && s[0].liveRssKb !== undefined ? Math.round(Math.max(...s.map((x) => x.liveRssKb)) / 1024) : null,
      heap: gc,
      threadsMax: s.length ? Math.max(...s.map((x) => x.liveThreads ?? x.threads)) : null,
      threadsLast: s.length ? (s[s.length - 1].liveThreads ?? s[s.length - 1].threads) : null,
      cpuSeconds: s.length ? +(cpuS(s[s.length - 1]) - cpuS(s[0])).toFixed(1) : null,
      cpuPercentOfOneCore: { median: cpu.length ? Math.round(pct(cpu, 50)) : null, p95: cpu.length ? Math.round(pct(cpu, 95)) : null, max: cpu.length ? Math.round(Math.max(...cpu)) : null },
      errorLines: liveErrors.slice(0, 5),
    },
    main: { peakRssMb: s.length ? Math.round(Math.max(...s.map((x) => x.mainRssKb ?? 0)) / 1024) : null, errorLines: mainErrors.slice(0, 5) },
    client: {
      eventLoopDelayMaxMs: workerStats.length ? Math.max(...workerStats.map((w) => w.loopMaxMs)) : null,
      eventLoopDelayP99Ms: workerStats.length ? Math.max(...workerStats.map((w) => w.loopP99Ms)) : null,
      framesReceived: workerStats.reduce((n, w) => n + w.received, 0),
      framesSent: workerStats.reduce((n, w) => n + w.sent, 0),
      lobbyTaps: results.reduce((n, r) => n + (r.lobbyTaps ?? 0), 0),
      lobbySwimsReceived: results.reduce((n, r) => n + (r.lobbySwims ?? 0), 0),
      breakTaps: results.reduce((n, r) => n + (r.breakTaps ?? 0), 0),
      breakSwimsReceived: results.reduce((n, r) => n + (r.breakSwims ?? 0), 0),
      refusals: results.reduce((a, r) => { for (const [k, v] of Object.entries(r.refusals ?? {})) a[k] = (a[k] ?? 0) + v; return a; }, {}),
    },
  };
}

function readLog(file) {
  try {
    return fs.readFileSync(file, 'utf8').split('\n');
  } catch {
    return [];
  }
}

function logTime(line) {
  const t = Date.parse(/^\S+/.exec(line)?.[0] ?? '');   // an ISO time with its offset or Z
  return Number.isNaN(t) ? null : t;
}

/** What the JVM saw at boot, from `-Xlog:gc+init`: the collector, the CPUs, the memory and the heap's ceiling. */
function parseGcInit(file) {
  const lines = readLog(file);
  const find = (re) => lines.map((l) => re.exec(l)).find(Boolean);
  return {
    gc: find(/Using (\w+)/)?.[1] ?? null,
    cpus: find(/CPUs: (\d+) total, (\d+) available/)?.slice(1).join(' of ') ?? null,
    memory: find(/Memory: (\S+)/)?.[1] ?? null,
    maxHeap: find(/Heap Max Capacity: (\S+)/)?.[1] ?? null,
  };
}

/** Serial or G1 pause lines of -Xlog:gc: `Pause Young (...) 60M->20M(123M) 3.4ms`. */
function parseGc(file) {
  const pauses = readLog(file).map((l) => /Pause (\w+).*? (\d+)M->(\d+)M\((\d+)M\) ([\d.]+)ms/.exec(l)).filter(Boolean);
  if (!pauses.length) return null;
  const n = (i) => pauses.map((m) => Number(m[i]));
  return {
    pauses: pauses.length,
    full: pauses.filter((m) => m[1] === 'Full').length,
    peakUsedBeforeGcMb: Math.max(...n(2)),
    maxLiveAfterGcMb: Math.max(...n(3)),
    maxCommittedMb: Math.max(...n(4)),
    maxPauseMs: Math.max(...n(5)),
    totalPauseMs: Math.round(n(5).reduce((a, b) => a + b, 0)),
  };
}

function print(s) {
  console.log('\n==== Tangerine Fisher load test ====');
  console.log(JSON.stringify(s, null, 2));
  console.log(`Rooms finished: ${s.roomsFinished}. Final scores: ${s.finalScores}.`);
  console.log(`Undecidable hook taps: ${s.hookTapsUndecidable}.`);
  console.log(`Mismatches by class: ${JSON.stringify(s.mismatchesByClass)}`);
  console.log(s.failures.length ? `FAILED: ${s.failures.join('; ')}` : 'PASSED');
}

// =====================================================================================================
// A worker: a few rooms, every person on a socket of their own.
// =====================================================================================================

const stats = { received: 0, sent: 0 };
const pongs = [];   // { sent, recv, server }, in the order received: each bounds the offset between the two clocks
let firstJoinedSent = false;

/**
 * The offset (server = local + offset) as [lo, hi] around local time [t], from the pongs received within 30 s of
 * it (every pong when none is), so a slow drift between the two clocks cannot narrow the bounds wrongly. The
 * server's `now` is its clock in whole milliseconds, rounded down: the true reading lies in [now, now + 1), taken
 * between the ping's send and the pong's receipt here.
 */
const OFFSET_WINDOW_MS = 30000;
function offsetAt(t) {
  const first = (x) => {   // the first pong received at or after x
    let a = 0;
    let b = pongs.length;
    while (a < b) {
      const m = (a + b) >> 1;
      if (pongs[m].recv < x) a = m + 1;
      else b = m;
    }
    return a;
  };
  let from = first(t - OFFSET_WINDOW_MS);
  let to = first(t + OFFSET_WINDOW_MS);
  if (from >= to) [from, to] = [0, pongs.length];
  let lo = -Infinity;
  let hi = Infinity;
  let pLo = null;
  let pHi = null;
  for (let i = from; i < to; i++) {
    const p = pongs[i];
    if (p.server - p.recv > lo) [lo, pLo] = [p.server - p.recv, p];
    if (p.server + 1 - p.sent < hi) [hi, pHi] = [p.server + 1 - p.sent, p];
  }
  return [lo, hi, pLo, pHi];
}
const serverToLocal = (t) => {
  const [lo, hi] = offsetAt(now());
  return t - (Number.isFinite(lo) && Number.isFinite(hi) ? (lo + hi) / 2 : 0);
};

/** When a swim to a hook arrives: its time plus its length, rounded up, as the server works it out. */
function arrival(w, speed = 600) {
  const dx = w.to.x - w.from.x;
  const dy = w.to.y - w.from.y;
  return w.at + Math.ceil((Math.sqrt(dx * dx + dy * dy) * 1000) / speed);
}

/** Every combination of the given lists' items, one from each. */
const product = (lists) => lists.reduce((acc, l) => acc.flatMap((a) => l.map((x) => [...a, x])), [[]]);

let signingIn = 0;
const signInQueue = [];
async function signInSlot() {
  if (signingIn < SIGNING_IN) {
    signingIn++;
    return;
  }
  await new Promise((r) => signInQueue.push(r));
  signingIn++;
}
function releaseSignIn() {
  signingIn--;
  signInQueue.shift()?.();
}

/** One socket of one person. */
class Conn {
  constructor(room, who, url) {
    this.room = room;
    this.who = who;
    this.url = url;
    this.pings = [];      // { sent, cb }: pings not yet answered, in order
    this.awaiting = [];   // hook taps sent on this connection whose pong has not come: the next swim echo is the first's
    this.expected = new Set([4004]);   // a game that ends closes every connection with 4004
    this.closedWith = null;
  }

  open() {
    return new Promise((resolve, reject) => {
      const ws = new WebSocket(this.url);
      this.ws = ws;
      let joined = false;
      ws.onopen = () => this.send({ t: 'auth', token: this.who.token });
      ws.onmessage = (ev) => {
        stats.received++;
        this.lastHeard = now();
        this.heard = (this.heard ?? 0) + 1;
        const text = ev.data;
        const m = JSON.parse(text);
        if (m.t === 'pong') {
          const p = this.pings.shift();
          if (p) {
            const recv = now();
            pongs.push({ sent: p.sent, recv, server: m.now });
            p.cb?.(m.now, recv);
          }
          return;
        }
        if (m.t === 'joined' && !joined) {
          joined = true;
          if (!firstJoinedSent) {
            firstJoinedSent = true;
            parentPort.postMessage({ firstJoined: Date.now() });
          }
          this.pingTimer = setInterval(() => this.ping(), 4000 + Math.floor(this.who.rand() * 2000));
          this.ping();
          resolve(m);
        }
        this.room.onMessage(this, m, text);
      };
      ws.onclose = (ev) => {
        clearInterval(this.pingTimer);
        this.closedWith = ev.code;
        this.awaiting = [];   // their pongs will not come
        this.pings = [];
        this.room.onClose(this, ev.code, ev.reason);
        if (!joined) reject(new Error(`closed ${ev.code} before joined: ${ev.reason}`));
      };
      ws.onerror = () => {};
    });
  }

  get open_() {
    return this.ws && this.ws.readyState === WebSocket.OPEN;
  }

  send(m) {
    if (!this.open_) return false;
    this.ws.send(JSON.stringify(m));
    stats.sent++;
    return true;
  }

  /** A ping; [cb] gets the pong's `now` and its receipt time here. */
  ping(cb) {
    const sent = now();   // read before the send: this thread can be held up between the two
    if (this.send({ t: 'ping' })) this.pings.push({ sent, cb });
  }

  /** The script's own close: expected. */
  close() {
    this.expected.add(1000).add(1005);
    this.ws.close(1000, 'bye');
  }
}

class Room {
  constructor(spec, main, lobbyMs, seed) {
    this.spec = spec;
    this.main = main;
    this.lobbyMs = lobbyMs;
    this.rand = rng(seed);
    this.mismatches = {};       // class -> the first MISS_CAP texts
    this.mismatchCounts = {};   // class -> how many
    this.taps = { sent: 0, mustTake: 0, mustDrop: 0, either: 0, echoed: 0, undecidable: 0 };
    this.tapBoundsMs = [];      // each resolved hook tap: the width of its bounds on the server's receive time
    this.hookWidths = [];       // each right hook answer: the width of the points its own taps allow
    this.hookAmbiguous = 0;     // hook answers whose own taps allow more than one outcome or hook
    this.unexpectedCloses = [];
    this.closes = {};
    this.refusals = {};
    this.netWidths = [];
    this.linesChecked = 0;
    this.finalChecked = 0;
    this.lobbyTaps = 0;
    this.lobbySwims = 0;
    this.breakTaps = 0;
    this.breakSwims = 0;
    this.breaks = {};         // n -> the teacher's `break` before question n, the start countdown before question 1
    this.qs = {};             // n -> the teacher's question message
    this.counts = {};         // n -> the largest `of` of a count
    this.clocks = {};         // n -> the net deadline of the question's last `clock`
    this.reveals = {};        // n -> { m, text }
    this.checked = new Set();
    this.points = new Map();
    this.streak = new Map();
    this.lastFastest = null;
    this.lastNone = [];       // the hook question's no-answers: slimed in the next question
    this.pRight = spec.questions.map(() => 0.3 + 0.45 * this.rand());
    this.students = spec.students.map((s, i) => ({
      ...s, i, rand: rng(seed * 100 + i + 1), conns: [], conn: null, look: null,
      member: new Set(), swims: {}, locked: {}, answers: {}, reveals: {}, ended: null, timers: [],
      cur: 0, phase: 'lobby', blankFirst: {}, taps: {}, replacing: false, deferred: [], seenSwims: new Set(),
      away: [],   // the script's drops, { from, to } here: from before the close is sent, to after the return's joined
    }));
    for (const s of this.students) {
      this.points.set(s.id, 0);
      this.streak.set(s.id, 0);
    }
    this.teacher = { ...spec.teacher, rand: rng(seed * 100), conns: [] };
  }

  /** A mismatch of class [cls]: every one is counted, the first MISS_CAP of each class kept. */
  miss(cls, text) {
    this.mismatchCounts[cls] = (this.mismatchCounts[cls] ?? 0) + 1;
    const list = (this.mismatches[cls] ??= []);
    if (list.length < MISS_CAP) list.push(text);
  }

  // ---- Connecting ----

  async connect(who) {
    await signInSlot();
    try {
      const conn = new Conn(this, who, this.liveUrl);
      who.conns.push(conn);
      const joined = await conn.open();
      return [conn, joined];
    } finally {
      releaseSignIn();
    }
  }

  /** A second connection, or a return after a drop: the newest becomes the person's connection. */
  async reconnect(s, replacing) {
    if (replacing) {
      replacing.expected.add(4002);   // before the new one signs in: the close can come first
      s.replacing = true;             // a hook tap waits for the new connection: the old one may no longer count
    }
    try {
      const [conn, joined] = await this.connect(s);
      const away = s.away[s.away.length - 1];
      if (!replacing && away && away.to === null) away.to = now();
      this.onJoinedAgain(s, conn, joined);
    } finally {
      s.replacing = false;
      s.deferred.splice(0).forEach((f) => f());
    }
  }

  onJoinedAgain(s, conn, joined) {
    s.conn = conn;
    const snap = joined.snapshot;
    for (const w of snap.swims) if (w.player === s.id) s.seenSwims.add(swimKey(w));
    if (snap.question) {
      const q = snap.question;
      if ((snap.phase === 'lead-in' || snap.phase === 'question') && q.kind === 'choice') {
        const others = snap.swims.filter((w) => w.player !== s.id);
        if (others.length) this.miss('hidden-phase', `${s.id}'s snapshot in question ${q.n} holds ${others.length} other fish`);
      }
      for (const w of snap.swims) if (w.player === s.id) this.ownSwim(s, q.n, w);
      if (snap.phase === 'lead-in' || snap.phase === 'question') {
        // Back in a question this connection never saw open: not a member, so whatever it tries must not count.
        if (s.cur !== q.n) {
          s.cur = q.n;
          s.phase = 'q';
          this.clearTimers(s);
          this.plan(s, q);
        }
      } else if (snap.phase === 'reveal') {
        s.phase = 'reveal';
      }
    } else if (snap.phase === 'break') {
      if (!snap.break) this.miss('break', `${s.id}'s snapshot in a break has no break`);
      else this.startBreak(s, snap.break);
    }
  }

  /** [s] taps a spot at the limit from now until shortly before the break ends, or until the next question. */
  startBreak(s, m) {
    s.phase = 'break';
    this.clearTimers(s);
    const last = serverToLocal(m.until - 300);
    const tick = () => {
      if (s.phase !== 'break' || now() > last) return;
      if (!s.replacing && s.conn.send({ t: 'tap', x: 20 + s.rand() * 1560, y: 200 + s.rand() * 680 })) this.breakTaps++;
      s.timers.push(setTimeout(tick, TAP_MS));
    };
    tick();
  }

  // ---- Messages ----

  onMessage(conn, m, text) {
    if (conn.who === this.teacher) return this.teacherMessage(m, text);
    const s = conn.who;
    if (m.t === 'joined') return;   // handled where the connection was opened
    if (m.t === 'swim' && m.player === s.id) this.matchEcho(s, conn, m);
    if (s.conn !== conn) return;    // an older connection, being closed
    switch (m.t) {
      case 'question':
        s.cur = m.n;
        s.phase = 'q';
        s.member.add(m.n);
        this.clearTimers(s);
        this.plan(s, m);
        break;
      case 'swim':
        if (m.player === s.id) {
          if (s.phase === 'q') this.ownSwim(s, s.cur, m);
        } else if (s.phase === 'q' && this.spec.questions[s.cur - 1].kind === 'choice') {
          this.miss('hidden-phase', `${s.id} got ${m.player}'s swim in question ${s.cur}`);
        } else if (s.phase === 'lobby') {
          this.lobbySwims++;
        } else if (s.phase === 'break') {
          this.breakSwims++;
        }
        break;
      case 'locked':
        s.locked[s.cur] = m;
        if (s.answers[s.cur]) s.answers[s.cur].lockedAt = now();
        break;
      case 'refused': {
        this.refusals[m.reason] = (this.refusals[m.reason] ?? 0) + 1;
        const a = s.answers[s.cur];
        if (a && a.refusedReason === undefined && a.lockedAt === undefined && !a.blankPending) a.refusedReason = m.reason;
        else if (a?.blankPending) a.blankPending = false;
        else this.miss('refused', `${s.id} refused unexpectedly: ${m.reason}`);
        break;
      }
      case 'reveal':
        s.phase = 'reveal';
        s.reveals[m.n] = text;
        this.clearTimers(s);
        this.maybeCheck(m.n);
        break;
      case 'ended':
        s.ended = text;
        this.clearTimers(s);
        break;
      case 'break':
        this.startBreak(s, m);
        break;
      case 'paused':
      case 'resumed':
        this.miss('unexpected-message', `${s.id} got ${m.t}`);
        break;
      default:
        break;   // roster, count, clock
    }
  }

  /**
   * A swim of [s]'s own fish to a hook, on [conn]: the echo of the first hook tap sent on [conn] whose pong has
   * not come. The room handles a connection's messages in order, so a tap's swim comes after the pong of the tap
   * before it and before its own pong. A swim to a spot is a tap of the lobby, a break or a lead-in. A swim seen
   * before is the server sending the fish's swim again as it stands, at a hook question's open and a break's start:
   * a fish that bit stays at its hook.
   */
  matchEcho(s, conn, m) {
    const key = swimKey(m);
    if (s.seenSwims.has(key)) return;
    s.seenSwims.add(key);
    const hook = HOOKS.findIndex(([x, y]) => x === m.to.x && y === m.to.y);
    if (hook < 0) return;
    const rec = conn.awaiting[0];
    if (!rec || rec.echo) {
      this.miss('tap-unexplained', `${s.id}'s fish swam to hook ${hook} at ${m.at} with no tap of the script to explain it`);
      return;
    }
    rec.echo = m;
    rec.echoRecv = now();
    if (rec.hook !== hook) this.miss('tap-echo', `${s.id} tapped hook ${rec.hook} in question ${rec.n}, the fish swam to ${hook}`);
  }

  /**
   * [s] taps [hook] in question [n]: the send time is read before the send, and a ping follows on the same
   * connection, so its pong's `now` is a server reading taken after the tap was received. While a second
   * connection replaces the first the tap waits for it.
   */
  sendTap(s, n, hook) {
    if (s.replacing) {
      s.deferred.push(() => this.sendTap(s, n, hook));
      return;
    }
    const conn = s.conn;
    const sentAt = now();
    if (!conn.send({ t: 'tap', hook })) return;
    const rec = { n, hook, sentAt, echo: null, echoRecv: null, pongNow: null, pongRecv: null };
    (s.taps[n] ??= []).push(rec);
    this.taps.sent++;
    conn.awaiting.push(rec);
    conn.ping((serverNow, recv) => {
      rec.pongNow = serverNow;
      rec.pongRecv = recv;
      const i = conn.awaiting.indexOf(rec);
      if (i >= 0) conn.awaiting.splice(i, 1);
    });
  }

  teacherMessage(m, text) {
    switch (m.t) {
      case 'roster':
        this.roster = m.players;
        break;
      case 'question':
        this.qs[m.n] = m;
        this.checkBreak(m);
        // The rainbow and the slime come from the last reveal's check: a question that opens at once after a late
        // end arrives right behind that reveal, before its check would run.
        if (this.reveals[m.n - 1]) this.check(m.n - 1);
        this.checkQuestion(m);
        this.teacherQuestion?.(m);
        break;
      case 'count':
        this.counts[this.curN] = Math.max(this.counts[this.curN] ?? 0, m.of);
        break;
      case 'clock':
        this.clocks[this.curN] = m.deadline;
        break;
      case 'reveal':
        this.reveals[m.n] = { m, text };
        setTimeout(() => this.check(m.n), 3000);   // a student whose reveal never comes is not waited for
        this.maybeCheck(m.n);
        this.teacherReveal?.(m);
        break;
      case 'ended':
        this.endedMsg = { m, text };
        break;
      case 'break':
        this.breaks[(this.curN ?? 0) + 1] = m;
        break;
      case 'refused':
      case 'paused':
      case 'resumed':
        this.miss('unexpected-message', `the teacher got ${m.t}: ${text}`);
        break;
      default:
        break;
    }
    if (m.t === 'question') this.curN = m.n;
  }

  onClose(conn, code, reason) {
    this.closes[code] = (this.closes[code] ?? 0) + 1;
    if (!conn.expected.has(code) || (code === 4004 && !this.endedMsg)) {
      const s = conn.who;
      const kind = s === this.teacher ? 'teacher' : `student ${s.i}${s.conn === conn ? '' : ' (an older connection)'}`;
      this.unexpectedCloses.push(`${s.id} (${kind}) closed ${code} '${reason}' at ${new Date().toISOString()}, ` +
        `${conn.heard ?? 0} messages heard, the last ${conn.lastHeard ? Math.round(now() - conn.lastHeard) : '-'} ms before; ` +
        `ended seen: ${!!this.endedMsg}, question ${this.curN ?? 0}`);
    }
  }

  ownSwim(s, n, w) {
    const list = (s.swims[n] ??= []);
    if (!list.some((x) => x.at === w.at && x.to.x === w.to.x && x.to.y === w.to.y)) list.push(w);
  }

  clearTimers(s) {
    s.timers.forEach(clearTimeout);
    s.timers = [];
  }

  at(s, serverT, fn) {
    s.timers.push(setTimeout(fn, serverToLocal(serverT) - now()));
  }

  // ---- What a student does with a question ----

  plan(s, q) {
    const spec = this.spec.questions[q.n - 1];
    const r = s.rand();
    const opens = q.opensAt;
    const c = q.clockMs;
    const think = () => 300 + Math.floor(s.rand() * (c - 1500));
    const tap = (hook) => this.sendTap(s, q.n, hook);
    if (q.kind === 'choice') {
      const right = q.options.indexOf(spec.options[spec.correctIndex]);
      const used = usedSpots(q.options);
      const wrongs = used.filter((h) => h !== right);
      const wrong = () => wrongs[Math.floor(s.rand() * wrongs.length)];
      const forced = s.force?.[q.n];
      const kind = forced ?? (r < 0.45 ? 'right' : r < 0.65 ? 'wrong' : r < 0.75 ? 'none' : r < 0.85 ? 'toRight' : r < 0.9 ? 'toWrong' : r < 0.95 ? 'last100' : 'lateRight');
      const t = forced ? s.forceAt[q.n] : think();
      if (kind === 'right') this.at(s, opens + t, () => tap(right));
      if (kind === 'wrong') this.at(s, opens + t, () => tap(wrong()));
      if (kind === 'toRight' || kind === 'toWrong') {
        const first = kind === 'toRight' ? wrong() : right;
        const second = kind === 'toRight' ? right : wrong();
        this.at(s, opens + t, () => tap(first));
        this.at(s, opens + t + 200, () => tap(second));   // before arrival: a swim lasts at least 383 ms
      }
      if (kind === 'last100') this.at(s, opens + c - 10 - Math.floor(s.rand() * 80), () => tap(used[Math.floor(s.rand() * used.length)]));
      if (kind === 'lateRight') this.at(s, opens + c - 1200, () => tap(right));
    } else {
      const forced = s.force?.[q.n];
      const p = this.pRight[q.n - 1];
      const r2 = s.rand();
      const send = (text, blank = false) => {
        const a = (s.answers[q.n] ??= { n: q.n });
        if (blank) a.blankPending = true;
        else {
          a.text = text;
          a.sentAt = now();
        }
        s.conn.send({ t: 'answer', text });
      };
      const t = forced ? s.forceAt[q.n] : 500 + Math.floor(s.rand() * (c * 0.8));
      const rightText = () => (s.rand() < 0.3 ? spec.accepted[spec.accepted.length - 1] : `  ${spec.accepted[0].toUpperCase()}   `);
      if (forced === 'right' || r < p) this.at(s, opens + t, () => send(rightText()));
      else if (r2 < 0.3) this.at(s, opens + t, () => send(`guess ${s.i} ${q.n}`));
      else if (r2 < 0.6) this.at(s, opens + t, () => send('Fishbone'));      // the same wrong text, again and again
      else if (r2 < 0.7) {
        this.at(s, opens + t, () => send('   ', true));
        this.at(s, opens + t + 400, () => send('fish bone'));
      } else if (r2 < 0.8) this.at(s, opens + t, () => send(' ', true));
      // else: no answer
    }
  }

  // ---- Checks ----

  /**
   * Every question but the first follows a break that began at the last reveal's nextAt, lasted BREAK_MS, and
   * carried the rainbow and the slime this question carries; the first follows the start countdown, a break marked
   * `first` with no rainbow and nobody slimed. No other break is marked.
   */
  checkBreak(q) {
    const b = this.breaks[q.n];
    if (q.n === 1) {
      if (!b) return this.miss('break', 'no start countdown before the first question');
      if (b.first !== true || b.rainbow !== null || b.slimed.length) this.miss('break', `the start countdown is ${JSON.stringify(b)}`);
      if (q.opensAt < b.until) this.miss('break', `question 1 opens at ${q.opensAt}, inside the start countdown to ${b.until}`);
      return;
    }
    const before = this.reveals[q.n - 1]?.m;
    if (!b) return this.miss('break', `no break before question ${q.n}`);
    if ('first' in b) this.miss('break', `the break before question ${q.n} carries first`);
    if (!before || b.until !== before.nextAt + BREAK_MS) this.miss('break', `the break before question ${q.n} ends at ${b.until}, the reveal's nextAt is ${before?.nextAt}`);
    if (q.opensAt < b.until) this.miss('break', `question ${q.n} opens at ${q.opensAt}, inside the break to ${b.until}`);
    if (q.rainbow !== b.rainbow || JSON.stringify(q.slimed) !== JSON.stringify(b.slimed)) {
      this.miss('break', `question ${q.n} carries rainbow ${q.rainbow} and ${q.slimed.length} slimed, its break ${b.rainbow} and ${b.slimed.length}`);
    }
  }

  checkQuestion(q) {
    const spec = this.spec.questions[q.n - 1];
    if (q.of !== this.spec.questions.length || q.kind !== spec.kind || q.clockMs !== spec.clockMs || q.text !== spec.text) {
      this.miss('question', `question ${q.n} differs from the quiz: ${JSON.stringify(q).slice(0, 200)}`);
    }
    if (q.kind === 'choice') {
      const texts = q.options.filter((o) => o !== null);
      if (texts.sort().join('|') !== [...spec.options].sort().join('|')) this.miss('question', `question ${q.n}'s options`);
      if (q.options.length !== 4 || usedSpots(q.options).join() !== (SPOTS_FOR[spec.options.length] ?? []).join()) {
        this.miss('question', `question ${q.n}'s options ${JSON.stringify(q.options)} are not at the spots of ${spec.options.length} options`);
      }
    }
    if (q.kind === 'fill' && q.options !== undefined) this.miss('question', `fill question ${q.n} carries options`);
    if (q.rainbow !== this.lastFastest) this.miss('rainbow-slime', `question ${q.n}: rainbow ${q.rainbow}, expected ${this.lastFastest}`);
    if ([...q.slimed].sort().join() !== [...this.lastNone].sort().join()) this.miss('rainbow-slime', `question ${q.n}: slimed ${q.slimed.length}, expected ${this.lastNone.length}`);
  }

  maybeCheck(n) {
    if (!this.reveals[n]) return;
    const waiting = this.students.filter((s) => s.conn?.open_ && s.reveals[n] === undefined);
    // A little later: the pong of a tap sent just before the end may come after the reveal.
    if (!waiting.length) setTimeout(() => this.check(n), 300);
  }

  check(n) {
    if (this.checked.has(n) || !this.reveals[n]) return;
    this.checked.add(n);
    const { m: r, text } = this.reveals[n];
    const q = this.qs[n];
    const spec = this.spec.questions[n - 1];
    const lines = new Map(r.players.map((p) => [p.id, p]));
    if (lines.size !== this.students.length || this.students.some((s) => !lines.has(s.id))) this.miss('reveal', `reveal ${n}: players are not the room's`);
    for (const s of this.students) if (s.reveals[n] !== undefined && s.reveals[n] !== text) this.miss('reveal', `reveal ${n}: ${s.id}'s copy differs`);
    const members = this.students.filter((s) => s.member.has(n));
    if (this.counts[n] !== undefined && this.counts[n] !== members.length) this.miss('count', `question ${n}: count of ${this.counts[n]}, members ${members.length}`);
    if ((n === this.spec.questions.length) !== (r.nextAt === null)) this.miss('reveal', `reveal ${n}: nextAt ${r.nextAt}`);

    if (spec.kind === 'choice') this.checkHook(n, q, r, lines, members);
    else this.checkNet(n, q, r, spec, lines, members);

    for (const [id, line] of lines) {
      if (!this.points.has(id)) continue;
      if (line.points !== this.points.get(id)) this.miss('points', `question ${n}: ${id} has ${line.points} points, the script counts ${this.points.get(id)}`);
      if (line.streak !== this.streak.get(id)) this.miss('streak', `question ${n}: ${id} streak ${line.streak}, the script counts ${this.streak.get(id)}`);
    }
    this.checkPlaces(`reveal ${n}`, r.players);
    this.lastFastest = r.fastest;
  }

  /**
   * A hook question, counted from the script's own taps. Each tap's server receive time T is bounded: at least the
   * server's clock at the send (the send time here plus the offset's low bound, rounded down), at most the `now`
   * of the pong that answered the ping sent right after it, and at most the server's clock at its swim's receipt
   * (the receipt time plus the offset's high bound). From T against the clock's start, the question's end, the
   * bite of the fish's earlier swim and the tap limit, each tap must be taken, must be dropped, or may be either.
   * A tap that must be taken needs its swim, one that must be dropped must have none, and a swim's `at` must lie
   * within its tap's bounds. The player's outcome, hook and points then come from the last tap taken, over every
   * way the taps that may be either could have gone: the server's line must be one of them, its points within that
   * way's bounds. The server's own stamps are checked against its line as well, exactly.
   */
  /** Whether the server may have had [s] away at its time [T]: inside one of the script's drops, both ends widened. */
  awayAt(s, T) {
    return s.away.some((w) => T >= Math.floor(w.from + offsetAt(w.from)[0]) &&
      (w.to === null || T <= Math.ceil(w.to + offsetAt(w.to)[1])));
  }

  /** The time [s]'s fish bit in hook question [n]: the arrival of its last swim to a hook inside the clock. */
  biteOf(s, n, opens, deadline) {
    const echo = (s.taps[n] ?? []).filter((t) => t.echo).pop()?.echo;
    const swim = echo ?? (s.swims[n] ?? []).filter((w) => w.at >= opens && w.at < deadline).pop();
    return swim ? Math.min(arrival(swim), deadline) : null;
  }

  checkHook(n, q, r, lines, members) {
    const spec = this.spec.questions[n - 1];
    const right = q.options.indexOf(spec.options[spec.correctIndex]);
    const opens = q.opensAt;
    const deadline = opens + q.clockMs;
    if (r.right !== right || r.net !== null) this.miss('reveal', `reveal ${n}: right ${r.right} net ${r.net}, expected ${right}`);

    // The question's end: the reveal's nextAt less the reveal; for the last question the deadline, or the last bite
    // when every member bit. An end before the deadline must be earned: every member the script knows connected has
    // bitten by then, and the end is the last of their bites. A member dropped by the script may be away at the end;
    // the end then needs only to come after the bites of those surely connected (a drop can end it too).
    let endLo = deadline;
    let endHi = deadline;
    if (r.nextAt !== null) {
      endLo = endHi = r.nextAt - REVEAL_MS;
      if (endLo > deadline || endLo < opens) this.miss('reveal', `reveal ${n}: nextAt ${r.nextAt} puts the end outside the clock`);
      else if (endLo < deadline) {
        const end = endLo;
        const said = (s) => lines.get(s.id)?.outcome ?? 'none';
        const sure = members.filter((s) => !this.awayAt(s, end));
        const silent = sure.filter((s) => said(s) === 'none');
        const bites = sure.map((s) => this.biteOf(s, n, opens, deadline));
        const last = Math.max(...bites.filter((b) => b !== null));
        const early = `question ${n} ended at ${end}, ${deadline - end} ms before its deadline`;
        if (!members.some((s) => said(s) !== 'none')) this.miss('early-end', `${early}, with no member answered`);
        else if (silent.length) this.miss('early-end', `${early}, with ${silent.length} connected members unanswered: ${silent.map((s) => s.id).slice(0, 3)}`);
        else if (bites.some((b) => b === null)) {
          // A bite the script has no swim for: hook-outcome and hook-stamp report that member.
        } else if (last > end || (last !== end && sure.length === members.length)) {
          this.miss('early-end', `${early}, the last bite of its connected members at ${last}`);
        }
      }
    } else if (members.length && members.every((s) => lines.get(s.id)?.outcome !== 'none')) {
      const bites = members.map((s) => (s.taps[n] ?? []).filter((t) => t.echo).pop());
      if (bites.every(Boolean)) endLo = endHi = Math.min(deadline, Math.max(...bites.map((t) => arrival(t.echo))));
      else endLo = opens;
    }

    const own = new Map();   // id -> { cands, matched }
    for (const s of this.students) {
      const recs = s.taps[n] ?? [];
      recs.forEach((t, i) => {
        const [lo] = offsetAt(t.sentAt);
        t.Tlo = Math.floor(t.sentAt + lo);
        t.Thi = t.pongNow ?? Infinity;
        if (t.echo) t.Thi = Math.min(t.Thi, Math.floor(t.echoRecv + offsetAt(t.echoRecv)[1]));
        if (t.echo) this.taps.echoed++;
        if (Number.isFinite(t.Thi)) this.tapBoundsMs.push(t.Thi - t.Tlo);
        else this.taps.undecidable++;   // neither a swim nor a pong: its receive time has no upper bound
        if (t.echo && (t.echo.at < t.Tlo || t.echo.at > t.Thi)) {
          this.miss('tap-time', `question ${n}: ${s.id}'s tap received in [${t.Tlo}, ${t.Thi}], its swim stamped ${t.echo.at}`);
        }
        const why = [];
        if (!s.member.has(n)) why.push('drop');
        why.push(t.Tlo >= opens && t.Thi < endLo ? 'take' : t.Thi < opens || t.Tlo >= endHi ? 'drop' : 'either');
        const before = recs.slice(0, i);
        const prev = before.filter((x) => x.echo).pop();
        if (prev) {
          const bit = arrival(prev.echo);
          why.push(t.Thi < bit ? 'take' : t.Tlo >= bit ? 'drop' : 'either');
        }
        if (before.some((x) => !x.echo && !Number.isFinite(x.Thi))) why.push('either');   // an earlier tap's fate unknown
        if (before.filter((x) => x.echo && x.echo.at > t.Tlo - 1000).length >= 4) why.push('either');   // the limit
        t.cls = why.includes('drop') ? 'drop' : why.includes('either') ? 'either' : 'take';
        this.taps[{ take: 'mustTake', drop: 'mustDrop', either: 'either' }[t.cls]]++;
        if (t.cls === 'take' && !t.echo) {
          this.miss('tap-dropped', `question ${n}: ${s.id}'s tap of hook ${t.hook}, received in [${t.Tlo}, ${t.Thi}] of [${opens}, ${endLo}), was dropped`);
        }
        if (t.cls === 'drop' && t.echo) {
          this.miss('tap-taken', `question ${n}: ${s.id}'s tap of hook ${t.hook} (member ${s.member.has(n)}, received in [${t.Tlo}, ${t.Thi}]) was taken`);
        }
      });
      // Every way the taps could have gone: the last one taken is the answer.
      const cands = [];
      for (const taken of product(recs.map((t) => (t.cls === 'take' ? [true] : t.cls === 'drop' ? [false] : [true, false])))) {
        const j = taken.lastIndexOf(true);
        if (j < 0) {
          cands.push({ outcome: 'none', hook: null, range: [0, 0], e: null });
          continue;
        }
        const t = recs[j];
        const outcome = t.hook === right ? 'right' : 'wrong';
        cands.push({
          outcome, hook: t.hook,
          range: outcome === 'right' ? [points(t.Thi - opens, q.clockMs), points(t.Tlo - opens, q.clockMs)] : [0, 0],
          e: [t.Tlo - opens, t.Thi - opens],
        });
      }
      const line = lines.get(s.id);
      const matched = line && cands.find((c) => c.outcome === line.outcome && c.hook === (line.hook ?? null) &&
        line.gained >= c.range[0] && line.gained <= c.range[1]);
      if (line && !matched) {
        this.miss('hook-outcome', `question ${n}: ${s.id} ${line.outcome} hook ${line.hook} ${line.gained}, its own taps allow ` +
          cands.map((c) => `${c.outcome} hook ${c.hook} [${c.range}]`).join(' or '));
      }
      if (new Set(cands.map((c) => `${c.outcome}/${c.hook}`)).size > 1) this.hookAmbiguous++;
      if (matched?.outcome === 'right') this.hookWidths.push(matched.range[1] - matched.range[0]);
      if (s.locked[n]?.hook !== undefined && line && s.locked[n].hook !== line.hook) this.miss('hook-locked', `question ${n}: ${s.id} locked ${s.locked[n].hook}, the reveal says ${line.hook}`);
      own.set(s.id, { cands, matched, line });
    }

    // The server's own stamps: the player's last swim and the question's start give the points exactly.
    for (const s of this.students) {
      const swims = (s.swims[n] ?? []).filter((w) => w.at >= q.opensAt && w.at < deadline);
      if (!s.member.has(n) && swims.length) this.miss('hook-member', `question ${n}: ${s.id} is not a member and swam`);
      const last = swims[swims.length - 1];
      const hook = last ? HOOKS.findIndex(([x, y]) => x === last.to.x && y === last.to.y) : -1;
      if (last && hook < 0) this.miss('hook-stamp', `question ${n}: ${s.id} swam to no hook`);
      const outcome = !last ? 'none' : hook === right ? 'right' : 'wrong';
      const gained = outcome === 'right' ? points(last.at - opens, q.clockMs) : 0;
      const line = lines.get(s.id);
      if (!line) continue;
      if (!('hook' in line) || line.hook !== (last ? hook : null)) this.miss('hook-stamp', `reveal ${n}: ${s.id}'s hook ${line.hook}, swam to ${last ? hook : null}`);
      if (line.outcome !== outcome || line.gained !== gained) this.miss('hook-stamp', `question ${n}: ${s.id} ${line.outcome} ${line.gained}, its swims' stamps give ${outcome} ${gained}`);
    }

    // The script's count: the server's figure where it lies within the player's own bounds, else its own.
    const rights = [];
    for (const [id, { cands, matched, line }] of own) {
      if (!line) continue;
      this.linesChecked++;
      const x = matched ?? cands[0];
      const gained = matched ? line.gained : x.range[0];
      this.points.set(id, this.points.get(id) + gained);
      this.streak.set(id, x.outcome === 'right' ? this.streak.get(id) + 1 : 0);
      if (x.outcome === 'right') rights.push([id, x.e]);
    }
    const bestHi = Math.min(...rights.map(([, e]) => e[1]));
    const fastest = rights.filter(([, e]) => e[0] <= bestHi).map(([id]) => id);
    if (rights.length ? !fastest.includes(r.fastest) : r.fastest !== null) this.miss('fastest', `reveal ${n}: fastest ${r.fastest}, expected one of ${fastest}`);
    this.lastNone = [...own.entries()].filter(([, o]) => (o.matched ?? o.cands[0]).outcome === 'none').map(([id]) => id);
  }

  checkNet(n, q, r, spec, lines, members) {
    if (r.right !== spec.accepted[0]) this.miss('reveal', `reveal ${n}: right '${r.right}', expected '${spec.accepted[0]}'`);
    const keys = new Set(spec.accepted.map(matchText));
    for (const line of r.players) if (!('hook' in line) || line.hook !== null) this.miss('reveal', `reveal ${n}: ${line.id}'s hook ${line.hook} in a net round`);
    const expect = new Map();
    for (const s of this.students) {
      const a = s.answers[n];
      const taken = a && a.lockedAt !== undefined;
      if (taken && !s.member.has(n)) this.miss('net-member', `question ${n}: ${s.id} is not a member and was answered`);
      const outcome = !taken ? 'none' : keys.has(matchText(a.text)) ? 'right' : 'wrong';
      let range = [0, 0];
      if (outcome === 'right') {
        const [lo, , pLo] = offsetAt(a.sentAt);
        const [, hi, , pHi] = offsetAt(a.lockedAt);
        if (!Number.isFinite(lo) || !Number.isFinite(hi) || lo > hi) {
          this.miss('clock', `question ${n}: no usable clock offset [${lo}, ${hi}] from pongs ${JSON.stringify(pLo)} and ${JSON.stringify(pHi)}`);
        }
        // The server stamps a receive time in whole milliseconds, rounded down.
        range = [points(Math.floor(a.lockedAt + hi) - q.opensAt, q.clockMs), points(Math.floor(a.sentAt + lo) - q.opensAt, q.clockMs)];
      }
      expect.set(s.id, { outcome, range });
    }
    const right = [...expect.values()].filter((x) => x.outcome === 'right').length;
    this.checkNetEnd(n, q, r, keys, members);
    const net = 2 * right > members.length ? 'torn' : 'pulled';
    if (r.net !== net) this.miss('net', `reveal ${n}: net ${r.net}, expected ${net} (${right} right of ${members.length})`);
    const gains = [];
    for (const [id, x] of expect) {
      const line = lines.get(id);
      if (!line) continue;
      this.linesChecked++;
      if (line.outcome !== x.outcome || line.gained < x.range[0] || line.gained > x.range[1]) {
        this.miss('net-answer', `question ${n}: ${id} ${line.outcome} ${line.gained}, expected ${x.outcome} in [${x.range}]`);
      }
      if (x.outcome === 'right') {
        this.netWidths.push(x.range[1] - x.range[0]);
        gains.push([id, line.gained]);
      }
      this.points.set(id, this.points.get(id) + (x.outcome === 'right' ? line.gained : 0));
      this.streak.set(id, net === 'torn' && x.outcome === 'right' ? this.streak.get(id) + 1 : 0);
    }
    const top = Math.max(...gains.map(([, g]) => g));
    const fastest = gains.filter(([, g]) => g === top).map(([id]) => id);
    if (gains.length ? !fastest.includes(r.fastest) : r.fastest !== null) this.miss('fastest', `reveal ${n}: fastest ${r.fastest}, expected one of ${fastest}`);
    this.lastNone = [];
  }

  /**
   * A net question's end, from the answers taken (each with its `locked`). The deadline at the end follows from them
   * alone, in any order: the clock plus 1000 per right answer, less 500 per wrong one whose text an earlier wrong one
   * had (the wrong answers less their distinct texts), at most twice the clock; the teacher's last `clock` must say
   * the same. The end is that deadline; or, after it, the receipt of the answer that pulled it in; or, before it, the
   * receipt of the last answer once every member the script knows connected has answered. The last question has no
   * nextAt and so no end to check.
   */
  checkNetEnd(n, q, r, keys, members) {
    if (r.nextAt === null) return;
    const end = r.nextAt - REVEAL_MS;
    const opens = q.opensAt;
    const taken = this.students.filter((s) => s.answers[n]?.lockedAt !== undefined).map((s) => {
      const a = s.answers[n];
      return {
        s, text: matchText(a.text),
        lo: Math.floor(a.sentAt + offsetAt(a.sentAt)[0]), hi: Math.floor(a.lockedAt + offsetAt(a.lockedAt)[1]),
      };
    });
    const rights = taken.filter((x) => keys.has(x.text)).length;
    const wrong = taken.filter((x) => !keys.has(x.text));
    const repeated = wrong.length - new Set(wrong.map((x) => x.text)).size;
    const deadline = Math.min(opens + q.clockMs + 1000 * rights - 500 * repeated, opens + 2 * q.clockMs);
    const said = this.clocks[n] ?? opens + q.clockMs;
    if (said !== deadline) this.miss('net-end', `question ${n}: the last clock says ${said}, the answers taken give ${deadline}`);
    const at = `question ${n} ended at ${end}, its deadline ${deadline}`;
    if (end < opens) this.miss('net-end', `${at}, before its clock opened at ${opens}`);
    else if (end > deadline) {
      if (!taken.some((x) => x.lo <= end && end <= x.hi)) this.miss('net-end', `${at}, after it and at no answer's receipt`);
    } else if (end < deadline) {
      const sure = members.filter((s) => !this.awayAt(s, end));
      const silent = sure.filter((s) => s.answers[n]?.lockedAt === undefined);
      const mine = taken.filter((x) => sure.includes(x.s));
      const lo = Math.max(...mine.map((x) => x.lo));
      const hi = Math.max(...taken.map((x) => x.hi));
      if (!taken.length) this.miss('net-end', `${at}, with no answer taken`);
      else if (silent.length) this.miss('net-end', `${at}, with ${silent.length} connected members unanswered: ${silent.map((s) => s.id).slice(0, 3)}`);
      else if (end < lo || (sure.length === members.length && end > hi)) this.miss('net-end', `${at}, the last answer received in [${lo}, ${hi}]`);
    }
  }

  checkPlaces(what, rows) {
    const byPlace = [...rows].sort((a, b) => a.place - b.place);
    if (byPlace.some((row, i) => row.place !== i + 1)) this.miss('places', `${what}: places are not 1 to ${rows.length}`);
    for (let i = 1; i < byPlace.length; i++) {
      if (byPlace[i].points > byPlace[i - 1].points) this.miss('places', `${what}: place ${i + 1} has more points than place ${i}`);
    }
  }

  checkEnded(roomId) {
    const { m: e, text } = this.endedMsg;
    if (e.early) this.miss('ended', 'ended early');
    this.checkPlaces('ended', e.ranking);
    if (e.ranking.length !== this.students.length) this.miss('ended', `ended ranks ${e.ranking.length}`);
    for (const row of e.ranking) {
      const s = this.students.find((x) => x.id === row.id);
      if (!s) {
        this.miss('ended', `ended ranks ${row.id}, not a student`);
        continue;
      }
      if (row.points !== this.points.get(row.id)) this.miss('final-score', `ended: ${row.id} has ${row.points}, the script counts ${this.points.get(row.id)}`);
      else this.finalChecked++;
      if (row.name !== s.name) this.miss('ended', `ended: ${row.id} is named '${row.name}'`);
      if (s.look && row.look !== s.look) this.miss('ended', `ended: ${row.id} wears ${row.look}, picked ${s.look}`);
      if (s.ended !== null && s.ended !== text) this.miss('ended', `ended: ${s.id}'s copy differs`);
    }
    return rest(this.main, 'GET', `${fisher(this.spec.courseId)}/rooms/${roomId}/ranking`, this.teacher.token).then((rk) => {
      if (rk.endedEarly) this.miss('ended', 'REST ranking: ended early');
      const want = JSON.stringify(e.ranking.map(({ id, name, look, points: p, place }) => ({ id, name, look, points: p, place })));
      const got = JSON.stringify(rk.ranking.map(({ id, name, look, points: p, place }) => ({ id, name, look, points: p, place })));
      if (want !== got) this.miss('ended', 'REST ranking differs from ended');
    });
  }

  // ---- The room's life ----

  async run() {
    const C = fisher(this.spec.courseId);
    const room = await rest(this.main, 'POST', `${C}/rooms`, this.teacher.token, { quizId: this.spec.quizId });
    this.roomId = room.id;
    this.liveUrl = room.liveUrl;
    const [tconn, tjoined] = await this.connect(this.teacher);
    this.teacher.conn = tconn;
    if (tjoined.host !== this.teacher.id || tjoined.hostPlays !== false || tjoined.snapshot.phase !== 'lobby') this.miss('connection', 'the teacher\'s joined');

    // The class arrives, reads the open room and joins; each picks a fish.
    await Promise.all(this.students.map(async (s) => {
      await sleep(Math.floor(this.rand() * 8000));
      const open = await rest(this.main, 'GET', `${C}/rooms/open`, s.token);
      if (open.room?.id !== room.id || open.room.liveUrl !== this.liveUrl) this.miss('connection', `${s.id} read another room`);
      const [conn, joined] = await this.connect(s);
      s.conn = conn;
      s.look = joined.looks[Math.floor(s.rand() * joined.looks.length)];
      conn.send({ t: 'look', id: s.look });
    }));
    await this.until('every fish in the roster', 20000, () => this.roster?.length === this.students.length &&
      this.roster.every((p) => p.connected && p.look === this.students.find((s) => s.id === p.id)?.look));

    // The lobby: every student taps at the limit; two open a second connection meanwhile.
    parentPort.postMessage({ mark: 'lobbyStart', t: Date.now() });
    const tappers = this.students.map((s) => setInterval(() => {
      if (s.conn.send({ t: 'tap', x: 20 + s.rand() * 1560, y: 200 + s.rand() * 680 })) this.lobbyTaps++;
    }, TAP_MS));
    setTimeout(() => this.reconnect(this.students[2], this.students[2].conn).catch((e) => this.miss('connection', `second connection: ${e.message}`)), 3000);
    setTimeout(() => this.reconnect(this.students[3], this.students[3].conn).catch((e) => this.miss('connection', `second connection: ${e.message}`)), 6000);
    await sleep(this.lobbyMs);
    tappers.forEach(clearInterval);
    parentPort.postMessage({ mark: 'lobbyEnd', t: Date.now() });
    await sleep(1500);
    for (const s of this.students) s.phase = 'start';

    this.script();
    const done = new Promise((resolve) => { this.onEnded = resolve; });
    this.teacher.conn.send({ t: 'start' });
    const limit = this.spec.questions.reduce((t, q) => t + 5000 + q.clockMs + REVEAL_MS + BREAK_MS, START_MS) + 60000;
    await this.until('the game ends', limit, () => this.endedMsg && this.students.every((s) => s.ended !== null || !s.conn.open_));
    await sleep(500);   // the pongs of the last taps
    for (const n of Object.keys(this.reveals)) this.check(Number(n));
    if (this.endedMsg && Object.keys(this.breaks).length !== this.spec.questions.length) {
      this.miss('break', `${Object.keys(this.breaks).length} breaks, the start countdown included, in ${this.spec.questions.length} questions`);
    }
    await this.checkEnded(room.id);
    await this.until('every connection closed', 15000, () => [this.teacher, ...this.students].every((p) => p.conns.every((c) => c.closedWith !== null)));
    return done;
  }

  /** The drops, returns and second connections planned for the game, keyed to the questions as they come. */
  script() {
    const [s4, s5, s6, s7, s8, s9] = [4, 5, 6, 7, 8, 9].map((i) => this.students[i]);
    s5.force = { 3: 'right' };
    s5.forceAt = { 3: 4500 };
    s6.force = { 4: 'right' };
    s6.forceAt = { 4: 500 };
    s7.force = { 6: 'right' };
    s7.forceAt = { 6: 2500 };
    s8.force = { 5: 'right' };
    s8.forceAt = { 5: 2500 };
    const drop = (s) => {
      s.away.push({ from: now(), to: null });
      s.conn.close();
    };
    const back = (s) => this.reconnect(s, null).catch((e) => this.miss('connection', `${s.id} could not come back: ${e.message}`));
    this.teacherQuestion = (q) => {
      const at = (dt, fn) => setTimeout(fn, serverToLocal(q.opensAt + dt) - now());
      // A second connection in a lead-in.
      if (q.n === 2) setTimeout(() => this.reconnect(s4, s4.conn).catch((e) => this.miss('connection', `second connection: ${e.message}`)), 1000);
      // Members who drop mid-question and come back before it ends: they may still answer.
      if (q.n === 3) { at(1500, () => drop(s5)); at(3000, () => back(s5)); }
      if (q.n === 4) { at(1500, () => drop(s6)); at(3000, () => back(s6)); }
      // Away when the question opened: not members, so their answers do not count.
      if (q.n === 5) at(1000, () => back(s8));
      if (q.n === 6) at(1000, () => back(s7));
    };
    this.teacherReveal = (r) => {
      // A second connection in a break: its snapshot holds the break, and it taps on.
      if (r.n === 1) setTimeout(() => this.reconnect(s9, s9.conn).catch((e) => this.miss('connection', `second connection: ${e.message}`)), serverToLocal(r.nextAt + 1500) - now());
      if (r.n === 4) setTimeout(() => drop(s8), 500);
      if (r.n === 5) setTimeout(() => drop(s7), 500);
      if (r.nextAt === null) setTimeout(() => this.onEnded(), 0);
    };
  }

  async until(what, ms, ok) {
    const end = now() + ms;
    while (!ok()) {
      if (now() > end) throw new Error(`timed out waiting for ${what}`);
      await sleep(100);
    }
  }

  result(finished, error) {
    if (error) this.miss('room', `the room failed: ${error.message}`);
    return {
      courseId: this.spec.courseId, gameId: this.roomId, finished, mismatches: this.mismatches,
      mismatchCounts: this.mismatchCounts, students: this.students.length,
      unexpectedCloses: this.unexpectedCloses, closes: this.closes, refusals: this.refusals,
      linesChecked: this.linesChecked, finalChecked: this.finalChecked, netWidths: this.netWidths,
      hookWidths: this.hookWidths, hookAmbiguous: this.hookAmbiguous, taps: this.taps, tapBoundsMs: this.tapBoundsMs,
      lobbyTaps: this.lobbyTaps, lobbySwims: this.lobbySwims, breakTaps: this.breakTaps, breakSwims: this.breakSwims,
    };
  }
}

async function workerThread() {
  const { rooms, main, lobbyMs, seed } = workerData;
  const loop = monitorEventLoopDelay({ resolution: 10 });
  loop.enable();
  const progress = setInterval(() => parentPort.postMessage({ progress: stats.received }), 1000);
  await Promise.all(rooms.map(async (spec, i) => {
    const room = new Room(spec, main, lobbyMs, seed * 50 + i);
    let out;
    try {
      await sleep(i * 1500);   // the rooms of a worker open a little apart, as classes do
      await room.run();
      out = room.result(true);
    } catch (e) {
      out = room.result(false, e);
    }
    parentPort.postMessage({ room: out });
  }));
  loop.disable();
  clearInterval(progress);
  parentPort.postMessage({
    stats: { ...stats, loopMaxMs: Math.round(loop.max / 1e6), loopP99Ms: Math.round(loop.percentile(99) / 1e6) },
  });
  process.exit(0);
}

if (isMainThread) mainThread();
else workerThread();
