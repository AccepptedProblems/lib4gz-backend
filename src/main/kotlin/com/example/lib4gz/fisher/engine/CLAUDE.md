# fisher/engine

Owns: the rules of a Tangerine Fisher room as pure functions: the swim arithmetic, the hook
round and the net round (`Room`, `Round`), and the whole game around them (`Game`): lobby,
Start, the run of questions, waits, endings, saves to ask for, the snapshot, a rebuild from
saved rows and expiry.

## Rules

- No Spring, no JPA, no thread, no timer, no system clock, no global random. Every time is a
  server millisecond passed in with the event; the random source is a parameter.
- The engine holds no fixed number. `Rules` carries them, filled by the caller from
  `application.fisher` and, for the slots, the swim bounds and the places under a hook,
  `FisherProperties.rules`; tests build it with the same values.
- Event times must not go backwards: the caller stamps each event in the order it hands
  them over. An earlier time is read as the latest one seen (`Room.lastAt`), which every
  round and game event, a wake included, moves to its own time.
- After every event the caller wakes the engine at `Step.wakeAt` or later, with the time it
  really is. A bite happens at its arrival and a clock ends at its deadline, whatever the
  wake's time, so a late wake changes no result and an early one does nothing. Every event
  first settles what fell due before its own time.
- The swim formulas are shared with the browser and must stay identical there: duration
  `sqrt(dx * dx + dy * dy) * 1000 / speed` in IEEE doubles in that order (not `hypot`),
  arrival `at + ceil(duration)`, position by the fraction `(t - at) / duration`.
- Points are worked out in whole numbers, half up. A floating point `round(500 * (1 - e / c))`
  gives one point less at many halves; the shared file pins such cases.
- `src/test/resources/fisher/cases.json` is kept twice, the other copy in the web app at
  lib4gz-fe/src/app/games/tangerine-fisher/engine/cases.json. Change both in one task; the
  two must be byte-equal. Positions are compared within 1e-6 sea units, `arrivesMs` and
  points exactly.
- A hook question has two to four options. The four hook spots keep their indexes 0 to 3;
  `Rules.usedHooks` gives the spots a question uses: all four for four options, 0 to 2 for three,
  1 and 2 for two. Every hook index in and out of the engine is a spot index, and
  `Out.Opened.options` holds one place per spot, null at an unused one.
- `hookOrder` reads the random source exactly `options - 1` times, from `nextInt(options)` down
  to `nextInt(2)`, then deals the shuffled options over the used spots, lowest first. Tests feed
  it fixed rolls.
- The fastest right answer is the lowest `elapsedMs`, then the order the answers were taken
  in: `Swim.seq` in a hook round, `NetAnswer.seq` in a net round. It is the rainbow in both
  kinds, or nobody when no answer was right.
- The hook round's `tap` drops, with no output, a tap that comes in the lead-in, at or after
  the deadline, from a player who is not a member or not connected, or after the player's
  answer. Any tap is dropped when broken (a non-finite spot, a hook index out of range, a hook
  the question does not use) or over the limit: a tap at `t` is over it when `tapsPerSecond`
  taps were already taken in `(t - 1000, t]`. Dropped taps do not count.
- A swim case of the shared file starts at 0: `atMs` is the time asked about, `arrivesMs`
  the arrival, both counted from the tap.
- When a question ends, by the clock or because every connected member has answered, a
  member's fish still swimming to a hook bites it, connected or not.
- A question ends early only when every connected member has answered and at least one member
  is connected; it is checked again when a member drops and when one returns, so a returning
  member who had answered can end the question. With no member connected the clock
  runs to its end. "More than half" is strictly more than half of the members, not of the room.
- A host who watches never counts as a member or a player. Watch or Play is fixed at Start.
- Every player of the room gets a reveal line; a non-member counts as no answer. A hook
  reveal slimes every player with no answer and unslimes the rest; a net reveal unslimes
  everyone. Places follow points, then `Player.rightMs`, then slot.
- `NetRound.deadline` is worked out from the counts of answers every time it is read, never
  stored, and only then held to `clockStart + 2 * clockMs`. Right answers past the cap stay
  counted, so a repeated wrong answer then may leave the deadline at the cap.
- A net answer that brings the deadline to or before its own time ends the question at that
  time. An answer at or after the deadline is refused: the question has ended.
- A net answer is refused, in this order, when no net question is open, in the lead-in, from a
  player who is not a connected member, after that player's answer, blank after Matching, or
  longer than `Rules.maxAnswerLength` after Matching. A refused answer does not use up the
  player's answer. The reasons, worded for people, are constants in `NetRound.kt`.
- Matching's whitespace is Kotlin's `Char.isWhitespace`, which includes the no-break space;
  lower case is `Locale.ROOT`'s. Accepted answers are matched once, at `openNet`, into
  `NetRound.keys`. The blank check (`isBlankAnswer`) also ignores Unicode format characters
  (category Cf); Matching keeps them.
- In a net round `Out.Clock` goes out only when the deadline or `safe` changed, and
  `Out.Locked` carries no hook. No output carries an answer's text or says it was right; a
  clock change follows from it by `NetRound.deadline`.
- `Out.Swam`, `Out.Locked` and `Out.Refused` name their player; `Opened`, `Count`, `Clock`
  and `Revealed` are for everyone. Who may receive a swim (the hidden phase) is the
  caller's filter. `Out.Swam.toAll` is set only on a hook result's swims (`questionEnded`);
  `holdSwims` and `takeTap` never set it.
- `openHook` and `openNet` first settle what fell due, then throw while a question is still
  open or no player is connected. A `Game` waits before the lead-in instead.

## The whole game

- `Room.players` holds only the players who count. A host who watches keeps their row in
  `Game.benched`, out of the roster, the counts and the ranking. That row keeps its slot: the
  next slot is the number of rows held, benched included, and a join is turned away once the
  rows reach `maxPlayers`.
- The engine never saves. `Out.Save` carries the whole game row and every counting player
  row; the caller answers each with `saveDone`, in the order asked. A REFUSED answer to any
  save stops the game (`Out.Stop`), and every later event is ignored. FAILED matters only for
  the Start save; other saves are not retried by the engine. So a failed JOIN save leaves the
  player in memory with no row until the next save, which writes every player row.
- Start is two halves: `askStart` asks for the Start save, and the game starts at that
  save's OK with the start countdown: a break of `startMs` from the OK's time (the later of
  it and the latest time seen), sent as `Out.Break` with `first` true, no rainbow and nobody
  slimed. It is a break in every other respect, its end included. Until the answer the lobby
  takes no look, no mode and no second Start, and turns a new person away with `STARTING`.
  FAILED gives the lobby back and tells the host. An answer after the lobby closed changes nothing. A game rebuilt during
  its countdown is `RUNNING` with `done` 0 and plays no countdown and no break: it gets the
  restart wait, `restartWaitMs` from the first player's return (Resume lifts it sooner), then
  question 1 opens with its lead-in, or the game waits for a player if none is connected.
- Joining late: a new person in a `RUNNING` game gets a row with the next slot, connected, 0
  points and the look given, a JOIN save and a roster, then what a return does (`emptySince`
  cleared, the wait for a player lifted with `Resumed` and the next question, a restart wait
  given its `until`; a Pause's wait stays). The open question's members stay those connected
  at its open: a newcomer's tap or answer is dropped or refused (`NOT_MEMBER`), its count,
  deadline and net target do not change, and its reveal line is no answer, which in a hook
  question slimes the newcomer for the next one. A newcomer during a reveal has no line in
  it. `joinsLate` says whether an arriving person would be such a newcomer (running, no row,
  not the host, a free slot); `join` still decides.
- `lastActivity` moves at Start (the ask's time), at each question's end, when a pause takes
  effect, when a pause or the restart wait lifts (by itself or at Resume), and at the end.
  Join, look and mode saves keep it, and so does a return that ends the wait for a player.
- After every reveal but the last a break of `breakMs` runs (`Game.rest`, sent as
  `Out.Break`), then a Pause held takes effect, or the next question opens, or the game waits
  for a player. Its rainbow and slime are the next question's. `reveal.nextAt` is still the
  reveal's end, the break's start. A break, the countdown included, is never saved. End and
  the empty end end the game in one.
- No fish is ever put back on its slot. A break's start (after its `Out.Break`), a hook
  question's open and a hook question's result (right after its `Out.Revealed`) go through
  `holdSwims`: every swim is kept with its start, ends and time, so a fish still swimming swims
  on, and one `Out.Swam` per player carries it again. A kept swim no longer aims at a hook, so a
  fish that swims to a hook in one question never bites in the next unless its player taps
  there. A player with no swim yet gets a stand-still at their slot from that moment. Swims are
  not saved: after a rebuild every fish stands on its slot until it swims. A net question's open
  and its result send no swim. A tap outside the swim bounds is clamped to them.
- At a hook question's end (`endHook`) each fish that bit, a fish in flight that bites at the
  end included, gets a swim to its place from where it is at the question's end
  (`positionAt` of its swim; the hook's point once it had arrived), starting at that end
  (`Reveal.endedAt`, `revealMs` before the reveal's planned end: the break's start, or the end of the
  game after the last question), aimed
  at no hook, with the seq of the swim that bit (`tapSeq` does not move). A fish
  that did not bite keeps its swim. `placesUnder` gives the places: the fish of one hook ordered
  by streak before this result, longest first, then by id; rows of
  `max(Rules.places.perRow, ceil(n / maxRows))` (3, and at most 8 rows), `dx` 76 apart on a row
  centred on the hook's x (the last row too), the first row `below` 70 under the hook's y, rows
  `dy` 58 apart; each place clamped to the swim bounds. With the hooks of `application.yaml`
  no two places of one result share a point.
- `HookRound.held` is every player's swim as `holdSwims` produced it at the open, fixed then. No
  tap of the question reaches it: the lead-in's taps come after the open and a hook is taken
  only from the clock's start. A player who joined after the open has none.
- `gameTap` holds the rules of which taps are taken: a spot from a connected player in the
  lobby, a break (the countdown included), a lead-in of either kind or an open net question goes
  through `takeTap` alone (the clamp and the limit, no member or answer check); in an open hook
  question's clock, the round's `tap`, which alone takes a hook. Nothing in a reveal, a pause or
  a wait. The limit's second runs on across phases.
- A Pause during a question, a reveal, a break or the countdown takes effect when that break
  ends. A reveal sent while a Pause is held has `nextAt` null, as has the last question's; one
  sent before keeps it, but the snapshot's reveal drops it while a Pause is held. During the
  wait for a player it takes effect at once. Resume takes back a Pause not yet in effect.
- `Wait.until` is null while no time is known: the wait for a player, and the wait after a
  restart before the first player's return. A wait that lifts with no player connected
  becomes the wait for a player, with no `Resumed`.
- The asker of a hook question is the number of hook questions before it, mod 4, even when that
  angler's spot is unused; a net question's is 3.
- `emptySince` is set when the last player leaves a running game, at a rebuild, and at
  the Start save's OK with nobody connected. `emptyEndMs` after it the game ends early
  whatever its phase.
  An End or an empty end leaves the open question unscored.
- The hook orders are drawn at `askStart` and again at `rebuild`, never saved.
- A taken-over connection is a `join` of a person already connected, which changes nothing:
  the caller calls `leave` only for a person's current connection.
- A live lobby closes itself at `openedAt + lobbyExpiryMs`. A started game's expiry is
  decided only by `expiry`, from stored times, for the REST side.
- `snapshot` does not move time: call `wakeGame` first. It is unfiltered but for
  `Snapshot.member`, the reader's own: false only while the snapshot holds a question (its
  lead-in, clock or reveal) and the reader is a player not among its members. A break, a
  pause or a wait holds no question.
- `rebuild` takes `Saved.done` as the next question's index and every player disconnected.
  Only `LOBBY` and `RUNNING` games are rebuilt. One with no question left gets a restart wait
  that lifts at the first wake and ends the game. A game with no question left always ends
  as the questions ran out, never early, whatever ends it.
- Start is refused unless a counting player is connected, and for an empty question list.
  A `join` into a game that is over gets `Out.Turned`.

## Verify

`./gradlew test --tests "com.example.lib4gz.fisher.engine.*"`. `FisherHookRoundTest` also runs
every case of the shared file.
