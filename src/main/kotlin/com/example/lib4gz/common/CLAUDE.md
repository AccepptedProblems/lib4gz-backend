# common

Owns: what every feature module uses. `notification/`, `freshness/`, `storage/`, `media/` and
`config/security/` have their own `CLAUDE.md`.

## Rules

- Services throw the exceptions in `exception/`; they never build an error response.
  `config/error/GlobalExceptionHandler.kt` maps them:

  | Exception | Status |
  | --- | --- |
  | `ResourceNotFoundException` | 404 |
  | `UnauthorizedException` | 403, not 401 |
  | `ValidationException`, `BusinessException`, `BadRequestException` | 400 |
  | `ResponseStatusException` | its own (used for 409 conflicts, 401 bad credentials, 503 mail down) |
  | `DataIntegrityViolationException` from a duplicate key, a missing parent or an exclusion | 409 with one fixed sentence |
  | A request body that cannot be read (empty, missing a required field, wrong type, out of range) | 400 with one fixed sentence |
  | No route at the path | 404 with one fixed sentence |
  | A method the path does not take | 405 with one fixed sentence |
  | An upload over the multipart size limit | 400 with the `TOO_LARGE` sentence of `RefusedUpload` |
  | An upload with no `file` part, or a request that is not a form | 400 with the `NAME` sentence of `RefusedUpload` |
  | anything else | 500 with one fixed sentence |

- The message of those exceptions is sent to the browser and shown to the person. Word it
  for them.
- An unhandled exception never reaches the wire. It is logged under the request id.
- The frontend reads the text from `errors[0].reason`, or `errors[0].message` for an
  input-format error. Keep that shape.
- A context test (`@SpringBootTest`) must mock `RegistrationCleanupJob`,
  `RefreshTokenCleanupJob`, `AttachmentSweepJob` and `InboxCleanupJob` with `@MockitoBean`. The real
  jobs sweep at startup and would delete rows in whatever database `.env` names. A context with
  `application.fisher.live.enabled` true runs no scheduled job and needs no such mock.
- A routing test that sends a real token and runs in plain `./gradlew test` also mocks
  `CustomUserDetailService`: the token filter otherwise reads the account from the database `.env` names.
- A new entity id is `IdGenerator.generate("<prefix>")` as the default of the `id` field,
  with one prefix per entity. Freshness resolution relies on ids being unique across
  entity types.
- A list endpoint that pages answers `CursorPage` (`paging/`), reads its size with
  `PageLimit.of` on the raw query text, reads one row more than the limit to know whether a
  next page exists, and builds its cursor with `Cursor` from the sort values of the last row.
  No sentinel value stands for the first page: a null cursor does. A call without `limit` gets a
  page of 20.
- `ExpandTokens` ignores unknown tokens and case. Add a token rather than an endpoint.
- Controllers return `Mono` or `Flux` on a servlet stack. Blocking JPA work goes in
  `Mono.fromCallable { }.subscribeOn(Schedulers.boundedElastic())`.
- `@Transactional` on a method that returns that `Mono` does not cover the work inside it.
  When several writes must commit together, wrap them in `transactionTemplate.execute`
  inside the callable, as `auth/service/RegistrationService.kt` does.

## Verify

`./gradlew test --tests "com.example.lib4gz.common.*"`. `config/OpenApiDocumentTest` fails
when a controller endpoint is missing from the generated API document.
