# notification

Owns: telling people things. Two channels: `email/`, worded here, and `inbox/`, the lines of the
bell. The web app words every line except an announcement, which carries its own title and text.

## Rules

- Code outside this folder uses `NotifierService` only. A caller names the business event;
  the subject, body and channel are decided here. In main code nothing outside this folder imports
  from `inbox/`, and `inbox/` imports nothing from a feature module: callers hand over ids and titles.
- The `NotifierService` methods about the bell never throw: `inbox/InboxWriter.kt` logs a failure. Call
  them after the action has committed, never inside its transaction: they join an open one, and a
  statement that fails there undoes the action.
- `notifications`, `announcements` and `notification_cursors` have no JPA entity. Their SQL is native,
  so Hibernate's `validate` does not cover them and no freshness token moves. What proves the SQL is
  `InboxDatabaseTest`, in the migration check.
- Lines are hard-deleted, read or not: by `enrollmentEnded`, one person's lines about one course; and
  by `inbox/InboxCleanupJob.kt`, once a day on the main server, those whose `updated_at` is over 90 days old.
- `email/EmailSender.kt` is transport only: recipient, subject, body.
- One provider class per vendor under `email/<vendor>/`, each opted in by name through
  `application.mail.provider`. Exactly one `EmailSender` is in the context. Switching
  provider is an environment variable and a redeploy, never a code edit and never a
  `@Qualifier`.
- `LoggingEmailSender` is the fallback for a blank or missing `MAIL_PROVIDER`. It is the
  only provider not guarded by `@ConditionalOnProperty`; its class comment says why.
- A sending provider checks its settings in its constructor through
  `MailProperties.requireConfigured`, so a missing variable fails the boot with one line
  instead of a 503 on someone's first sign-up.
- A provider that cannot deliver throws `ResponseStatusException(503)`. Callers that send
  inside a transaction rely on that to roll back.
- Everything under `email/`, and `inbox/InboxWriter.kt`, blocks on purpose.
- Every statement of `inbox/InboxRepo.kt` on `notifications` or `notification_cursors` names the
  caller in its own SQL, as `recipient_id` or `user_id`. The caller comes from
  `PZRequestHeader.USER_ID`; no endpoint of the bell takes a person's id.
- An announcement has no read state of its own: the list shows it as read once the caller's seen
  time has reached it, and marking it read answers 404.

## Adding things

- A new message: a method on `NotifierService`.
- A new kind of line: a value in `inbox/NotificationType.kt` and, by a migration, in
  `notifications_type_check`; the web app words it.
- An announcement is inserted by hand. `audience` is `ALL` or `TEACHERS`; `link` and `expires_at` may be
  null; times are epoch milliseconds. It leaves the list at `expires_at`, or 90 days after `publish_at`:

  ```sql
  INSERT INTO announcements (id, audience, title, body, link, publish_at, expires_at)
  VALUES ('anc_' || replace(gen_random_uuid()::text, '-', ''), 'ALL', 'Title', 'Text', NULL,
          (extract(epoch FROM now()) * 1000)::bigint, NULL);
  ```
- A new vendor: a class in `email/<vendor>/` and its name in the `MailProvider` enum.
- A new channel: a sibling folder of `email/`.

## Verify

`./gradlew test --tests "com.example.lib4gz.common.notification.*"`. `common/notification/inbox/InboxDatabaseTest.kt` (the SQL
of the bell) and `common/notification/inbox/InboxEventsDatabaseTest.kt` (who is told, the titles, and what the end of an
enrollment deletes, through the real services) run only in the migration check of
`src/main/resources/db/migration/CLAUDE.md`.
