# fisher

Owns: Tangerine Fisher, the live quiz game. A course's quizzes and their questions
(`fisher_quizzes`, `fisher_questions`), every room opened (`fisher_games`) and one row per
player of a room (`fisher_game_players`). Quizzes and rooms are served over REST
(`FisherQuizService`, `FisherGameService`); `FisherGameStore` holds the saves a live server
makes, called by the rooms of `live/` through `LiveBackend`. `engine/` holds a room's rules as
pure functions; its own `CLAUDE.md` has its rules. `application.fisher` binds to `FisherProperties`, whose `rules` is
the one place the engine's numbers are made, the slot formula, the swim bounds and the
places under a hook included.

Kept in both repositories: `../contracts/tangerine-fisher.md`, a path from this repository's
root. Read it before changing a number, an id, a limit, a message or the slug here.

## Rules

- Every quiz call, reads included, is for a teacher of the course (`isTeacherInCourse`),
  checked first: every quiz and question shape carries the keys. Elsewhere a key leaves the
  server only in a live `reveal`, once its question has ended: the right hook's index, or the
  first accepted answer.
- A quiz is found by id and course together, a question by id and quiz. Missing, hidden or
  another course's is a 404.
- Every write to a quiz or to its questions, its delete included, starts in its
  transaction with `FisherQuizRepo.lockByIdAndCourseId`, which locks the quiz row, and
  reads the question count only after it. That lock alone keeps a quiz at 50 questions and
  its `order_index` free of duplicates. Anything later that writes questions, or acts on a
  quiz that must not be deleted under it, takes the same lock first.
- Lock order: the quiz row, then its question rows, then bank rows. A copy looks bank
  questions up in id order. The course delete hides quizzes, then their questions, then the
  bank, in that order.
- `order_index` is always 0 to n - 1 within a quiz: an add or a copy places last, a delete
  renumbers the rest, an order rewrites them all.
- A copy goes through the bank's `RaceQuestionRepo.findByIdAndCourseId` and runs every
  copied question through the same rules as a typed one, all before any write. The copy
  keeps no link to the bank row.
- Options count as the same after trimming, case kept, as the bank's do. Text, options and
  accepted answers are stored trimmed. A draft's fields of the other kind are stored empty.
- The quiz and question limits and counts sit as constants at the top of `service/FisherQuizService.kt`.
  The web app's quiz pages copy them. A choice question holds `MIN_CHOICE_OPTIONS` to
  `MAX_CHOICE_OPTIONS` options, typed or copied from the bank.
- `refuseWhileGameUnfinished` in that service is the one check that blocks a quiz delete.
- A write to a quiz's questions sets the quiz's `updatedAt`, which orders the quiz list.

- `fisher_questions.kind` is stored `CHOICE` or `FILL`. The REST and live shapes spell it
  `choice` and `fill`.
- Quizzes and questions are soft-deleted. Games and player rows are never deleted. A game
  keeps its `quiz_id` after its quiz is deleted and holds its own copy of the title and the
  questions: a ranking reads those, never the quiz.
- One unfinished game per course comes from the partial unique index
  `fisher_games_course_id_unfinished_key`, whose predicate lists the unfinished states,
  `LOBBY` and `RUNNING`. So does `fisher_games_quiz_id_unfinished_idx`. A state added to or
  taken from the unfinished ones changes, together: both predicates, in a migration; the
  `WHERE` of `SAVE_GAME` in `service/FisherGameStore.kt`; `UNFINISHED` in
  `service/FisherGameEnding.kt`, which every locking read of unfinished games takes; the
  engine's `expiry` and `rebuild` in `engine/Game.kt`; and the SQL of
  `FisherDatabaseTest.kt`, which counts and closes unfinished games by the pair.
- `fisher_game_players.look` holds a fish id with no check constraint. An id is never
  renamed: player rows store it, and a join copies the person's latest one in the course.
- A player row stores no name. A ranking reads it from `users`.
- Every table of this module has row level security on with no policy, as in `race/`.

## Games

- Room calls live in `FisherGameService`: an open is for a teacher of the course, a read of
  the open room for anyone enrolled, a close for the game's host alone, the finished list and
  a ranking for teachers. A blank `live.url` refuses an open with 503. A close checks the
  host on a row read with no lock, and only then locks it: nobody else takes the row lock a
  live save waits on.
- An open's transaction locks, in this order: the quiz row (`lockByIdAndCourseId`), the opens'
  advisory lock (`FisherGameRepo.lockOpens`), every unfinished game row (`lockByStateIn`).
  The advisory lock alone keeps the count of 30 true when two courses open at once; the
  partial unique index then still turns a second room in one course into a 409, never a 500.
  Every other transaction that touches games locks a game row before its player rows, and a
  quiz row before a game row. Keep both orders.
- Every end outside the live server goes through `FisherGameEnding`: the expiry rule, a close
  over REST, a quiz delete's check and a course delete. Each runs on a game row its
  transaction has locked, raises `server_counter`, and is flushed at once: Hibernate runs
  inserts before updates, so an unflushed end meets the unique index under a new room.
- Expiry is checked on every open, on every REST read and in `refuseWhileGameUnfinished`,
  never by a timer. A read checks a row read with no lock, then locks it and checks again in
  a transaction of its own, never on the row it read. An expired lobby ends at
  `openedAt + lobby-expiry-ms`, an expired started game at `lastActivityAt + game-expiry-ms`.
  A game whose END save never arrived stays `RUNNING` and is finished early this way.
- A course delete ends the course's unfinished game as its host's close would, after hiding
  its quizzes, but leaves `closed_by_host` false.
- `fisher_games.closed_by_host` is true only when the host's Close room over REST ended the
  game: `closeRoom` passes `byHost = true` to `FisherGameEnding.endNow`, which sets it in the
  same locked, flushed write as the end. Expiry and a course delete leave it false, and a game
  already over (expired, or closed before) keeps the mark it has. The live server reads it only
  for a refused save, to word the 4003.
- A game ended outside the live server is ranked from its saved points with the engine's
  `finalPlaces`. A ranking, the finished list's count and every place leave out the host's
  row while `host_plays` is false: no column marks it, so it is found as the host's own
  player row, on save, on load and on ranking alike. A ranked row is one with `place` set.
- `server_counter` is a plain column, not a JPA `@Version`. A save is
  `FisherGameStore.save`: one conditional update of the game row (same counter, and an
  unfinished state or the save's own state, so a retried END or CLOSE is OK), then an upsert
  of every player row it carries. No row updated is REFUSED and nothing else is written; the
  REFUSED answer (`SaveAnswer`) also carries the row's `closed_by_host`, read in the same
  transaction, and a save that writes reads nothing more. A database error is FAILED. Nothing keys on an engine save id: they restart at a rebuild.
- `FisherGameStore.check` is a live room's read of its row by key, no lock, no write: REFUSED (with the row's
  `closed_by_host`) exactly when the counter is no longer the room's, as that room's next save would be. A database
  error is thrown, not FAILED.
- `takeOver` runs the expiry rule before it takes a game, and refuses one that is over:
  `rebuild` checks no expiry.
- The START save writes `fisher_games.questions` from `questionsForStart`'s copy, which keeps
  the quiz question ids; the engine's questions carry none. The two must match.
- A game's state is `LOBBY`, `RUNNING`, `FINISHED` or `CLOSED`. `CLOSED` is a lobby that ended
  with no game. Paused is no saved state: a rebuilt game follows the engine's restart wait.
  Ended early is a flag on `FINISHED`.
- `last_activity_at` follows the engine's `lastActivity` (its rule is in `engine/CLAUDE.md`).
  Outside the engine it is written at open, by every `takeOver` (each time a room loads its
  game, the same server included) and by `FisherGameEnding.finishEarly`, not by a close.
- The numbers of `application.fisher` (sea, swim speed, hooks, tap limit, timings, caps) are
  held in `application.yaml`, and `FisherSettingsFileTest` pins them. The sea and the hooks
  reach the browser in `joined`. The swim bounds, the slots and the places under a hook are
  worked out in `FisherProperties.rules`, the bounds' maximum from the sea size; none is a
  setting.
- A live server's address is `<live.url>/api/v1/courses/{courseId}/games/tangerine-fisher/live`,
  one connection per person per course's room. A REST address sent to the live server is a 404.
- `FisherServerName` is a random id made at boot, never a setting.
- The services' and the store's `Clock` is a constructor parameter whose default is the
  system clock, as in `race/`: a `Clock` bean added anywhere would be injected silently.

## Paged lists

- `rooms/finished` and `quizzes` each have one handler and always answer a `CursorPage`: a
  missing, empty or non-numeric `limit` gives a page of 20.
- Finished games sort `(finished_at DESC, id DESC)` over state `FINISHED` only, the predicate of
  `fisher_games_course_id_finished_at_idx`. The page leaves out a finished game with no
  `finished_at`. Quizzes sort `(updated_at DESC, id DESC)`. Each
  cursor holds that pair of the last row of the page.
- A page's counts (ranked players, questions) are read for that page's rows only.

## Live

`live/` is the live connection, up to a signed-in, enrolled, alive person, and the rooms behind
the `FisherLiveRooms` seam.

- Everything in `live/` exists only with `application.fisher.live.enabled` true. That server
  answers 404 to every other address, the API document included, from a filter that runs
  before security, and runs no `@Scheduled` method (`SchedulingConfig` in
  `Lib4gzApplication.kt`). The main server has no live endpoint.
- The live path reaches the handshake without its `Sec-WebSocket-Extensions` header
  (`LiveOnlyFilter`), so no extension is agreed. Every browser offers permessage-deflate, which
  gives each connection about 300 KB of native zlib memory the JVM does not count and costs CPU on
  every frame; Tomcat has no switch for it and negotiates from that header itself.
- The live path is a permitted endpoint in `security.json`: the token travels in the first
  message, `auth`, never in a header, a cookie or the address. The origins allowed are
  `security.json`'s cors list, read there.
- `auth` may carry `choose`: anything but a boolean is 4008, checked before the token. True
  says the page can show the fish screen, and reaches the rooms as `LiveHandle.chooses`.
- `auth` may carry `check`, under the same rule: true (`LiveHandle.checks`) is the host's page after its Close
  room over REST, a check connection, not a person arriving.
- Message names, close codes and the one close reason the web app compares (`HOST_CLOSED`)
  live in `LiveProtocol` alone: 4001 to 4008, and
  1000 (a check connection's close, `CHECKED`), 1001 (silent or fallen behind), 1011 (a server error) and 1013
  (the cap on connections not signed in, found at open). A browser sees a refused handshake (503, or 403 for an origin off
  the list) as 1006.
- The token is checked once, at sign-in, by the two `JwtProvider` calls `JwtAuthFilter` makes,
  `validateToken` then `getUserIdFromToken`. It skips the filter's `loadUserByUsername`: no
  database read. A later expiry does not close the connection.
- `max-unsigned` is counted at open, not at the handshake, which only refuses early with 503.
  A place is given back once per connection, at admission or at the close, whichever comes
  first (`holdsPlace`). A connection is admitted only after the enrolment check passed.
- The enrolment check runs on Reactor's bounded elastic threads. Messages that arrive during
  it wait, 16 at most, and reach the rooms after `signedIn`.
- Every send and every close goes through the connection's `Outbox`, which a sender thread
  writes, so a room's thread never waits on a client. Never write to a `WebSocketSession`
  directly and never wrap one in `ConcurrentWebSocketSessionDecorator`: its caller writes
  when the queue is idle. A write is cut by Tomcat's blocking send timeout, set per session.
  The senders are a fixed pool of `FisherLiveHandler.SENDERS`: a client that takes nothing
  holds one for up to that timeout, so that many stalled clients at once delay every send.
- A sender's pass turns Tomcat's batching on, writes everything queued by then, and turns it off,
  which flushes: what queued during the last write leaves in one socket write, and nothing waits
  for more. Tomcat flushes a batch only when told to or at a close, so batching is never left on
  between passes.
- Tomcat's session close timeout is set per session to 1 s: a client that never answers the
  server's close frame would otherwise keep its socket 30 s after its place was given back.
- More than `LiveProtocol.MAX_FRAMES_PER_SECOND` frames from one connection in one second
  closes it with 4008. The browser must hold its taps to the engine's limit.
- The handler takes partial messages and the container's text buffer is `max-message-bytes`:
  the size check closes with 4008 before Tomcat's own limit could close with 1009, and no
  more than that is held. Size and shape are checked before sign-in too, so a garbage first
  message is 4008, not 4001.
- The rooms, not the connection layer, answer `ping`.
- The seam's calls run under the connection's lock on container, Reactor or sender threads.
  An implementation only enqueues in them: it never blocks, and never takes a lock that a
  thread holds while it waits for a connection's lock.
- One thread checks every connection every 250 ms: no `auth` within `sign-in-ms` is 4001,
  nothing heard for `silent-ms` after the token is 1001.

## Rooms

`LiveRooms` holds one `LiveRoom` per course that has a connection or a game in memory.

- The room's thread: every engine call of a room runs on its `SerialQueue`, one task at a time
  in the order posted, on `LiveRooms.ROOM_THREADS` threads shared by every room. Nothing on it
  blocks. Every `LiveBackend` call runs off it and comes back as a task: the reads (the
  course's unfinished game and `takeOver`, a person's name and start look,
  `questionsForStart`, `check`) on `BLOCKING_THREADS`, the saves on `SAVE_THREADS`. Both pools and the
  enrolment check share the server's one database pool. `LiveRoom`'s fields are touched on its
  thread alone, and a value a read off it needs (the quiz id at Start) is passed in; `connected`,
  `received` and `closed` only post.
- Times come from `LiveClock`, which reads the wall clock once at boot and counts on with
  `nanoTime`. Every time handed to the engine is read where its event happens, before its task
  is posted: a message at receipt, a sign-in and a close at the seam, a wake when the timer
  fires, a read's or a save's answer on its thread when the call returns. The room's thread
  never reads the clock for the engine: a task run late would carry its delay into every event
  queued behind it. It reads the clock only for the reveal log line's real end, to arm a wake,
  and for the `now` of `joined` and `pong`, which is for the browser's clock offset and never
  reaches the engine: a `joined`'s snapshot stays at the join's time. The room hands
  the engine the later of an event's time and the last time it handed over. One timer for the
  server arms each room's `wakeAt` and posts the wake to the room.
- A person's `look` and `mode` messages are taken at most `LiveProtocol.LOOKS_PER_SECOND` in
  any second; the others are dropped with no answer and the connection stays. The engine does
  not limit them.
- A Start the engine would refuse with no questions (not the host, not a lobby, a Start in
  flight, no player connected) is refused before `questionsForStart`, which takes the quiz's
  row lock.
- At each reveal the room logs `Tangerine Fisher game <id> question <n>: planned end <ms>, real
  end <ms>, late <ms> ms`. The load test reads this line.
- A room takes its game over and `rebuild`s it once, when its first person arrives, a fresh
  lobby included. One room holds one game for its whole life, so every save answer belongs
  to the game that asked.
- The check rule: nobody joins on a row the room has not read since they came. Every arrival (a
  connection, an `enter`, a check connection) takes the next number of the room's count and joins
  only once a read of the row begun after it has answered OK: the load's `takeOver` for those
  counted when it began, else `LiveBackend.check`. One check at a time per room; those who come
  during it share the next. A REFUSED check stops the room as a refused save does (4003, its reason by
  the same mark). A check that fails lets those it covered join unread, with one warning, and the next arrival
  reads again. A check still out after `LiveRooms.CHECK_WAIT_MS` lets everyone waiting, and everyone who comes
  before it answers, join unread, with one warning; its answer, when it comes, still stops the room if REFUSED.
  Nothing else bounds the read: the database pool has no query timeout.
- The host's check after a close stops a running room at once only when it reaches the live process that holds the
  room, which the live service's one-instance cap gives today; during a rollout, or with more instances, that room
  stops at its next save or its next arrival instead.
- A check connection makes no room and joins nothing: with no room of its course in memory it is closed
  at once with 1000, else the room counts it, checks, and closes it with 1000 once answered (or at the
  room's stop or retire). The registry keeps it out of `assigned`, so its messages and its close reach no
  room.
- Saves run one at a time per room, in the engine's order, with `takeOver`'s counter. Saves
  waiting together are written once, as the last of them, and each is answered with that
  result. A START save is never folded with another and carries the copy from the same
  `questionsForStart` whose questions went to `askStart`. A save that throws is FAILED. A
  FAILED END or CLOSE is tried again after each pause of `LiveRooms.SAVE_RETRY_MS`, then
  given up with an error: the game is left to the expiry rule.
- A REFUSED save makes the engine say Stop: every connection of the room closes with 4003 and
  the room leaves memory. The reason is `LiveProtocol.HOST_CLOSED` when that refused answer
  carried the host's mark, else "The room closed.", to players, choosing people and the host
  alike; the engine knows nothing of it. A reconnect to a room that has left and the grace close
  always say "The room closed.". After the END save every connection closes with 4004 "This game has
  ended.", after a lobby's CLOSE save with 4003. Until the room leaves, a player or the host
  who comes back gets `joined` and `ended` before that 4004.
- A room leaves memory at once after Stop, when its course has no unfinished game, and when its
  load failed (its connections close with 1011; the next arrival makes a new room, which loads
  again); when its game is over and its saves are answered, once its last connection has closed
  or after `LiveRooms.GRACE_MS`. A room is added and handed a connection inside
  `ConcurrentHashMap.compute`, and removes itself with `remove(courseId, room)`, never a newer
  room of its course; a connection that reaches a room that has left closes with 4003.
- One person, two connections: the room keeps each person's newest connection and closes the
  older with 4002. Only the newest gets messages, and only its close calls the engine's
  `leave`.
- A connection is JOINING (waiting for the game, its check, the name and the start look), CHOOSING, IN or
  OUT. A newcomer the engine's `joinsLate` admits, whose `auth` carried `choose: true`, is sent
  `choose` with their start look in place of `joined` and is CHOOSING: no player, sent nothing
  but `pong`, every message but `enter` dropped, its close no `leave`. `enter` is taken only
  while CHOOSING and dropped in every other state, never kept for later; its look, or the
  start look for an id that is no fish, then joins through the engine's `join` like anyone,
  so a full room, a Start in flight or a game over is found at `enter`. Without `choose: true`
  a newcomer of a running game joins at once with the start look; a returning player and the
  host always do. A room with no free slot turns a newcomer away at once, `choose` or not.
- A CHOOSING connection gets no `ended`: it closes with the room's closes (4004 after the END
  save, 4003 at Stop), and an `enter` once the game is over closes it with 4004 "This game has
  ended.". While a Start save is in flight a newcomer is closed with 4004 "The game is
  starting.".
- A reveal line's `hook` comes from the room's `bitten`, filled from each `Out.Locked` of the
  question and emptied at the next `Out.Opened`, never from the engine's state after the step,
  which may already hold the next question.
- `HiddenPhase` is the one home of the hidden-phase rule: every live `swim` goes through
  `HiddenPhase.receives` and the snapshot of `joined` through `maySee`, judged against the game
  after the step. A swim marked `Out.Swam.toAll` (a hook result's, set only by the engine's
  `questionEnded`) goes to everyone IN, also when its step runs on into the next hook question's
  open; any other swim by `maySee`. Where a swim sits in a step's output decides nothing. So the
  swims sent again at a hook question's open reach their own player and a watching host only, and
  those after a break's `break` reach everyone, unless the same step already opened a hook
  question. The mark is not on the wire.
- While a hook question is open, `HiddenPhase.filter` gives a snapshot's reader who may not see
  another fish that fish's swim from `HookRound.held` (as held at the open), and leaves out a fish
  with none held (joined after the open). The reader's own fish, and every fish for a watching host,
  as it stands. No other player's live `swim` goes out while the question is open.
- A choice's `options`, in `question` and in the snapshot of `joined`, keep four places in hook
  order, JSON `null` at a hook spot the question does not use: the web app reads an option by its
  spot's index.
- Every server message's fields are built in `LiveMessages` alone. The shapes the engine does
  not check are checked in `LiveRooms.command`: a wrong one closes with 4008.
- The `question` in the snapshot of `joined` carries `member: false` when its reader is a player
  who is not a member of that question (a newcomer, or a player not connected when it opened),
  and no `member` field otherwise, a watching host included. The live `question` never has one.
- `break` carries `first: true` for the start countdown only, in the message and in the
  snapshot, and no `first` otherwise, never `false`: a page that knows no such field reads an
  ordinary break.
- `ping` goes through the room's queue, so its `pong` comes after every message the room sent
  that connection before it.
- A person's shown name and start look are read once per room, at their first join; the
  names of every saved player when the game loads, for a ranking after a restart.

## Verify

`./gradlew test --tests "com.example.lib4gz.fisher.*"`. `fisher/service/FisherDatabaseTest.kt`
runs the quiz and game SQL, the locks, the saves and a whole game against Postgres, and only
inside the migration check of `src/main/resources/db/migration/CLAUDE.md`; otherwise it is
skipped. It closes every unfinished game of the database before each test, since the room cap
counts over all courses. `FisherSettingsFileTest` pins `application.fisher`.
`fisher/live/FisherLiveSignInTest.kt` boots a real server with live switched on, `silent-ms` at
2 s, a fixed token key, one allowed origin and rooms that only answer `ping`; its nested class
boots the main server. `FisherLiveRoomTest` boots one with the rooms on `FakeBackend`, in
memory, and drives `LiveRoom`s directly on in-memory handles. `FisherLiveWiringTest` boots the
live server with nothing replaced and checks its handler holds the real rooms.
`FisherLiveDatabaseTest` plays over real sockets against Postgres and runs only in the
migration check, like `FisherDatabaseTest`.

The load test runs the built jar as two processes through
`scripts/fisher-local.sh`, never `bootRun`. The launcher starts nothing unless its datasource is
`jdbc:postgresql://localhost:55432/<db>` on the `fisher-pg` container (from inside a container,
`host.docker.internal:55432` or `fisher-pg:5432` only); it passes every setting in a cleared
environment with a token key made for the run, from an empty working directory, so no `.env` and no
real secret is read. Both listen on 127.0.0.1, and ports 8080 and 8081 are refused unless
`--allow-8080` is given, for the browser play only. The live process gets the live service's JVM
flags as `JAVA_TOOL_OPTIONS` from the launcher's `LIVE_JAVA_TOOL_OPTIONS`. The live service has the
same variable, set by `deploy/deploy-live.sh`, whose `LIVE_JAVA_TOOL_OPTIONS` must equal the launcher's.
They are never part of the image, which the main service runs on the JVM's defaults. About five minutes:

```sh
docker exec fisher-pg psql -U postgres -c 'CREATE DATABASE fisher_load'   # then ./gradlew bootJar; npm install in scripts/fisher
scripts/fisher-local.sh --db fisher_load --logs <dir> -- bash -c 'node scripts/fisher/seed.mjs --out "$FISHER_LOCAL_LOGS/manifest.json" && node scripts/fisher/play.mjs --manifest "$FISHER_LOCAL_LOGS/manifest.json"'
docker exec fisher-pg psql -U postgres -c 'DROP DATABASE fisher_load'
```

Exit 0 is a pass; `<dir>/play-result.json` holds the numbers. The manifest in `<dir>` holds access
tokens signed with the run's key. The save timings need
`--live-env LOGGING_LEVEL_COM_EXAMPLE_LIB4GZ_FISHER_LIVE=DEBUG`. As two processes the CPU is not
capped: `-XX:ActiveProcessorCount=1` only sizes the JVM's pools. `--container <image> --cpus 1
--memory 1g` runs the live process as a container of an image built from the `Dockerfile`, held
to the limits chosen for the live service, and `play.mjs` then reports the cgroup's memory, CPU and throttling.
