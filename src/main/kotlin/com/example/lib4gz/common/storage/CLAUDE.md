# storage

Owns: where uploaded files live. Cloudflare R2 is the only provider today.

## Rules

- Code outside this folder uses `ObjectStorage` only. Exactly one implementation is in the
  context, chosen by `application.storage.provider` (`STORAGE_PROVIDER`): blank or `none`
  gives `DisabledObjectStorage`, `r2` gives `r2/R2ObjectStorage.kt`. Never a `@Qualifier`.
- Off is the default, so the app and every test boot with no storage variable set. Off,
  `enabled` is false and every call, `presignView` included, throws the 503 "Photo uploads
  are not available right now." Check `enabled` before calling.
- Nothing here signs an upload, and nothing may: only the server writes to the bucket.
  `presignView` signs a plain GET with no response overrides; the object keeps the content
  type `put` gave it.
- A view link works for anyone who holds it until it runs out. The bucket stays private.
- `r2` checks its four settings in its constructor through `R2Properties.requireConfigured`,
  so a missing one fails the boot naming it: the variable, or for the account id and the bucket (plain
  values in `application.yaml`) the property.
- R2 refuses some of what recent SDK versions send by default. The client keeps
  `requestChecksumCalculation` and `responseChecksumValidation` at `WHEN_REQUIRED`, chunked
  encoding off and path-style addressing on. Keep them when upgrading the SDK.
- The one HTTP client is `UrlConnectionHttpClient`, named on the builder. `build.gradle.kts`
  excludes the SDK's other clients from `s3`; the SDK refuses to start when it finds several
  and none is named.
- A failure of the SDK in `put` or `delete` throws the same 503 after logging. Any other
  exception passes through as it is, so callers catch `Exception`. `delete` treats a key that is
  already gone as deleted and throws if any key in the list failed.
- Building the client and signing a link make no network call. No test may reach the real
  bucket: tests build `R2ObjectStorage` with dummy values and only sign.
- Everything here is blocking.

## Verify

`./gradlew test --tests "com.example.lib4gz.common.storage.*"`
