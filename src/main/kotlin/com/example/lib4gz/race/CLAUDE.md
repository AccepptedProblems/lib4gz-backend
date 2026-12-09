# race

Owns: the course's game questions (one bank per course for every game, each question in a module), the
races the server deals and checks, finished-race results, the leaderboard per course or per
module, the gold a race pays into `game_wallets`, the racer's look, one per course, in
`race_garages`, and Lucky Draw: the items a person has drawn, in `race_items`, and one row
per draw in `race_draws`.

Entry points: `service/RaceService.kt`, `repo/RaceRepo.kt` (the answer statement),
`repo/RaceResultRepo.kt` (the leaderboard queries), `repo/RaceWalletRepo.kt` (the gold),
`repo/RaceGarageRepo.kt` (the look and the draw counters), `repo/RaceDrawRepo.kt` (the drawn
items and the draw log), `service/LuckyDraw.kt` (the decision of a draw).

## Rules

- The game's own calls live under `/v1/courses/{courseId}/games/lightning-kart/`: `races`,
  `races/{raceId}/answers`, `races/{raceId}/finish`, `leaderboard`, `wallet`, `look` and `draws`.
  A new call of the game goes under that prefix. The bank stays at `/v1/courses/{courseId}/game-questions`:
  it belongs to the course and serves every game.
- Access uses the same two helpers as `courses/`: `isEnrolledInCourse` reads the bank, starts a
  race, reads the leaderboard and the wallet, saves a look and draws; `isTeacherInCourse` also reads it
  (with the keys) and is checked first by every bank write (add, change, delete).
- A key leaves the server in three places only: the bank's `GET` to a teacher of the course, the
  replies to the `POST` and to the `PUT /{questionId}` (a teacher's), and the reply to a successful
  finish of the caller's own race.
  That reply's `answerKey` holds the key of the first `MAX_SHOWN_KEYS` questions judged wrong
  only, null at every other question number. Anyone else's question list has no options and no
  `correctIndex`, since the options in typed order show the key. Start and answer replies carry
  none.
- `MAX_SHOWN_KEYS` copies the game's `missedShown`. Change both together, or the result screen
  lists missed questions without their right answer.
- `MAX_SHOWN_OPTIONS` copies the length of the game's `C.ui.cards.fill`: a deal shows at most
  that many options of a question, and an answer's choice outside it is refused. Change both
  together.
- Answer and finish check no enrolment: the race row names its user, and start checked once.
  Another user's race, or one under another course, is a 404.
- An answer is one SQL statement, `RaceRepo.answer`, run in autocommit. Keep it one statement:
  no read before it, no enrolment check, no second write. A second query runs only when it
  refuses, to tell a resend from a refusal. This is statements of this module only: the token
  filter makes reads of its own on every request.
- That statement also adds a right answer's gold to `races.gold`. The service works the gold
  out before it, with no read, from the request's optional `elapsedMs` and
  `RaceProperties.Gold.forAnswer`: a missing, negative or past-the-countdown time pays the
  least. A wrong answer, a timeout and a refused resend add nothing.
- In that statement: a number below `next_seq` is refused; a number at or above it is taken and
  the numbers skipped count neither way (the browser voided them); a finished race takes no
  answer. A wrong number, a timeout included, is appended to `wrong_seqs`, so that column stays
  in race order. In the service: a refused `next_seq - 1` is a resend and gets the stored verdict, and
  a null choice becomes -1, which counts as wrong.
- A finish refuses a time over the wall time since start or under `RaceProperties.floorMs`,
  then saves the counts its own finishing update returns, never the browser's. It builds the
  reply's key from the wrong numbers that same update returns, never from the read before it.
- A finish pays in its one transaction, in this order: lock the person's wallet row
  (`RaceWalletRepo.lock`, which creates it when missing), read the clock a second time,
  finish the race, count the person's results in that course since midnight in
  `application.race.gold.zone`, save the result, add to the wallet. The second reading
  dates `races.finished_at`, the midnight the count starts from, the result's `created_at`
  and the `updated_at` the wallet add writes. The first reading, taken before the
  transaction, serves the wall-time check and the `updated_at` of a wallet row the lock
  creates; a finish that pays nothing leaves that row with it. Both come from the
  service's `Clock`. The wallet row is always locked before the race row; a later
  transaction that touches both keeps that order. Two finishes of one person in one course
  wait on that lock, so the count of one sees the other's result.
- A finish pays the gold its finishing update returns, never the read before it, and at
  most `max-per-race`. It pays 0 once the person has `paid-races-per-day` results in that
  course that day, every scope counted together. `race_results.gold` holds the amount paid;
  `goldLimitReached` in the reply is worked out and not stored.
- `game_wallets` holds gold only, one row per person, course and game, and is shared with
  later games. It has no entity: this module reaches its `lightning-kart` rows through
  `RaceWalletRepo`'s native SQL alone. The wallet read takes no lock and creates no row: a
  person with no row has 0. Anything else the game keeps goes in a table of its own.
- `race_garages` is one row per person and course, with no entity, reached through
  `RaceGarageRepo`'s native SQL alone. A null `look`, or no row, is the game's default look.
  A look save is one statement that sets `look` and `updated_at` and nothing else, never a
  whole-row save: the row also holds the draw's four counters. A look names a driver and a
  kart: each must be an item of its kind that `application.race.items` lists, and the person
  must own it in that course. A starter always passes. Any other passes only with a row in
  `race_items`. An unknown id is refused whatever its shape.
- Every table of this module has row level security on with no policy: the Data API's `anon`
  and `authenticated` roles see no row and write none. The tables' owner (the server's role,
  which runs the migrations) and any role that bypasses row level security, such as
  Supabase's `service_role`, still reach them.
- `application.race.items` lists every driver and kart by id, kind and tier (`starter`,
  `common`, `rare`, `legendary`). It copies the ids and tiers of the game's look catalogue
  in the frontend: a new item needs both, and an id is never renamed. A starter is owned by
  everyone in every course and is never stored or drawn. The settings' order is the order
  of the wallet's `owned`.
- A draw is one transaction, in this order: lock the person's wallet row
  (`RaceWalletRepo.lock`, as the finish does), refuse a balance under the price, make sure
  the `race_garages` row exists, read the tab's two counters and the drawn ids, decide every
  draw, insert the new items and one `race_draws` row per draw, add refunds less the price
  to the wallet, write the counters. In a draw, the balance, the counters and the owned ids are read
  only under that lock, and the counters are written only under it. A draw and a finish of
  one person in one course run one after the other.
- The decision is a pure function in `service/LuckyDraw.kt`: counters, owned ids and a random
  source in, outcomes out, no database. A ten-draw decides its draws one after another, each
  seeing the one before, so an item drawn twice is new once and gold after.
- `race_items` holds drawn items only, never a starter, and gets a plain insert. `race_draws`
  gets one row per draw, a ten-draw writes ten, and is never updated or deleted. A counter
  write touches its two columns alone, and a look save touches `look` and `updated_at`
  alone, so one never overwrites the other.
- The two counters of a tab count draws since the last Rare or better and since the last
  Legendary. A reply's `untilRare` and `untilLegendary` say that the draw that many from now
  is Rare or better, or Legendary, at the latest: 10 and 90 on a fresh tab, 1 when the next
  draw is the certain one, never below 1, and `untilRare` never above `untilLegendary`.
- The wallet's `owned` is the starters plus the drawn ids, in the settings' order, and drops
  an id the settings no longer list. Its `draws` holds `untilRare` and `untilLegendary` for
  each tab. The wallet read takes no lock, so a draw landing during it can show one part
  before the draw and another after.
- In `application.race.draw` a chance is out of 10,000, so 0.6% is 60. `RaceProperties`
  refuses to bind, so the server does not start, when a kind lacks an item of a drawn tier.
  `RaceProperties.Draw` refuses impossible values and three unsafe ones: the ten-draw costs
  at most ten single draws, refunds rise from Common to Legendary, and ten Common refunds
  stay under the ten-draw's price. They are a partial net: `RaceSettingsFileTest` is what pins
  `application.race.items` and the nine draw numbers to the plan. The game's `C.draw` copies
  these numbers for display and for its own not-enough-gold check before a draw is sent;
  the server alone decides.
- A draw is not safe to send twice: each send draws and charges again. A balance under the
  price is a 400 that changes nothing.
- `application.race.gold` copies the game too: `countdown-ms` is its question countdown and
  `max-per-race` is `max` times its questions per race (laps times box rows per lap).
- The floor's numbers in `application.race` copy the game's constants in the frontend. When
  the game's laps, top speed, boost length, Double Boost multiplier or lap length change,
  change them here too, or real finishes get refused.
- The bank's writes: `POST .../game-questions` adds 1 to `MAX_ADDED` questions to one module
  and replies 201; `PUT .../game-questions/{questionId}` changes one question, keeping its id and
  `orderIndex`; `DELETE` hides one and replies 204. A write finds its question with
  `findByIdAndCourseId`, never by id alone. That lookup takes a row lock and skips hidden rows, so a
  hidden question or another course's is a 404, and a change waiting on a delete is a 404 and
  never brings the question back. Keep that lookup in every bank write.
- The option rule of those three calls: 2 to `NEW_OPTIONS` non-blank options, none twice
  (compared trimmed, case kept), text at most `MAX_TEXT_LENGTH` characters, an option at most
  `MAX_OPTION_LENGTH`, and a `correctIndex` inside the options (missing or null is a 400). Text and
  options are stored trimmed. An Add checks every question before it writes any. The frontend's
  Game Questions page copies these numbers.
- A change keeps the question's id and a delete only hides the row, because a live game will
  name questions by id. Never recreate a question to change it.
- An Add places its questions after the highest shown `orderIndex`, read with no lock: two Adds
  at once can share places, and the list then orders them by `createdAt`. The module of an Add or
  a change is checked outside the transaction.
- `RaceQuestion`, `Race` and `RaceResult` hold `courseId`, `moduleId` and `userId` as plain
  ids, not relations. A course or module delete in `courses/` hides the game questions under it
  with `hideByCourseId` or `hideByModuleId`, in the parent's own transaction.
- Races and results have no `deleted_at` and are never deleted by the code. A result is never
  updated. A person's best time is computed from every result they saved.
- The leaderboard scope is `(courseId, moduleId)` with `moduleId` null for the whole course.
  A course-wide result and a module result are different scopes and never mix.
- The bank bumps no freshness token; `common/freshness/` does not know these entities. Do not
  add them.
- The bank's `GET .../game-questions` has two handlers on one path: a request naming `limit`
  (even empty) gets a `CursorPage` from `pageQuestions`, any other the bare array of every
  question. Both stay until the last release of the cursor-pagination plan. The page's order is
  `(orderIndex, createdAt, id)` ascending, the cursor carries those three values, and an optional
  `moduleId` narrows it inside the course; a module the course does not hold gives an empty page.
- The page maps each row with the same `RaceMapper.toResponse(question, teacher)` call as the
  whole list, so a key reaches a teacher of the course through the page too and no one else.
- `GET .../game-questions/counts` answers the course's shown questions in all and per module
  (absent at zero), with no text, options or key. It reads `RaceQuestionRepo.countByModule`, one
  grouped query under the entity's `@Where`, so its numbers match the list and the page.
- The list, the page and the counts share one read check, `requireBankReader`: the course exists
  (404), then a teacher or an enrolled person (403), before any input is parsed or row read.
- The leaderboard reads each racer's look from `race_garages` for that course, in one query
  per page. Nothing in the application reads or writes `users.race_appearance`.

## Gotchas

- A browser that skips its own debuff can still claim the fastest time its right answers allow.
- `elapsedMs` is the browser's word. A tampered one can claim a quick answer every time; only
  `max-per-race` and `paid-races-per-day` bound what that earns.
- `V9__race_gold.sql` paid every result saved before it 5 gold per right answer, once, into
  the wallet alone: those results keep 0 in `gold`, so a balance is not the sum of its
  results' gold. A result saved by code older than this module's gold, after that migration
  ran, was paid nothing.
- Once gold can be spent, the arithmetic of the pending catch-up of results no longer holds:
  it would pay spent gold back. That migration runs once, in the release, and never after.
- The draw reads the clock twice, like the finish: once before the transaction, which
  reaches only a wallet row the lock creates, and that row is always rolled back with the
  refusal; once holding the lock, which dates every row the draw keeps.
- The service's `Clock` is a constructor parameter whose default is the system clock, and
  the application defines no `Clock` bean. A `Clock` bean added anywhere would be injected
  into it silently; one whose time differs from the system's would date every finish wrong,
  move the day boundary and stamp every saved look wrong. `drawRandom` is a constructor
  parameter with a secure source as its default, with the same silent-bean risk: a `Random`
  bean added anywhere would be injected into it, and a predictable one would make draws
  predictable.
- The first answer on a pooled connection is followed by one driver query for column details;
  the driver caches it for that connection.

## Verify

`./gradlew test --tests "com.example.lib4gz.race.*"`. `race/service/RaceDatabaseTest.kt` runs the
answer and finish SQL against Postgres, and only inside the migration check of
`src/main/resources/db/migration/CLAUDE.md`; otherwise it is skipped.
