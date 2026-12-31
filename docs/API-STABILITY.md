# Admin API stability commitment

This document states what Runway's admin API guarantees to the programs that call it, and the rules by which it may
change. It is the promise a client relies on when it is written against one Runway release and expected to keep
working on a later one.

> **Status: in force from Runway `1.4.0`**, the first release with the admin API. The API's version is the `v1` in
> its paths, not Runway's version: `/__api/v1/` changes only additively for as long as it exists.

## What the API is

The admin API lets a program do what a person does in the console, under a token a person issued for it in the
console (Settings → API tokens on the platform console, and on each site's console). It answers on its own listener,
the loopback address by default (`runway.api.listen`, `127.0.0.1:8091`), under two prefixes:

- `/__api/v1/app/…` for the platform realm, called with a platform token;
- `/__api/v1/sites/{siteId}/…` for one site, called with a token of that site.

It is described by an OpenAPI 3.1 document, served on the API listener to platform tokens at
`GET /__api/v1/app/openapi.json` (and `…/openapi.yaml`) and shipped with each release as `docs/api/openapi.json`. Every operation, parameter and field there
carries a description; the document is the reference, and this file states the rules around it.

## The compatibility rules for `v1`

**Additive changes only.** Within `v1` a release may:

1. add an operation (a new path or a new method on a path);
2. add an optional request field, query parameter or header; an absent one keeps today's behaviour;
3. add a field to a response or to a job's report;
4. add a problem `code`, or a new value of an open enumeration in a response (a job `state` is closed; see below);
5. relax a limit (a larger page size, a larger upload cap), or accept input it used to refuse;
6. add a permission a token may hold, or a new capability for a new operation.

**Never within `v1`:** removing or renaming an operation, a field or a parameter; making an optional input
required; changing what a field or a code means; changing a success status code; narrowing what an existing
permission allows. A change of that kind is made in `/__api/v2/`, which then runs beside `v1` for at least one
minor release, with the change described in the CHANGELOG.

**One exception: security.** If keeping a behaviour would leave a hole (a token reaching more than it should, a
secret coming back, a call that acts where the client asked it not to), the behaviour is fixed in `v1` and the
CHANGELOG says so under "Admin API" in that release.

**Every release says what changed.** Each release's CHANGELOG carries an "Admin API" line: the operations added, the
fields added, anything fixed under the security exception, or "unchanged".

## What each release added

The API grows by whole groups. Each one is listed under its tag in `docs/api/openapi.json`.

| Release | Added |
|---|---|
| `1.4.0` | `v1` itself: System (about, health, dashboard, template cache), Jobs, Uploads, Token, Sites, Site superadmins, Site templates, Backups (and restore), Site users, Site roles and permissions. |
| `1.5.0` | Restart (in System); Platform settings; Kernel settings; Embed hosts; Log levels; Platform activity (with bandwidth); Platform users; Platform roles and permissions; Plugins (with their platform settings); Site plugins and widgets; Site search engines; Protection (served by the protection module, so present only while it runs). New fields: `searchEngines` on sites, a site's dashboard, restores and creates from a backup; `applied` on a widget settings change; `hiddenFromSearchEngines` on the platform dashboard. |
| `1.5.1` | New fields: `mailChangedBy` on the platform settings, `hiddenFromSearchEnginesCount` on the platform dashboard, `siteCount` on embed hosts, `quarantinedSiteCount`, `unreadableSites` and `unreadableSiteCount` on the health report (which is `DEGRADED` while a site's record cannot be read), `raisedTo` on log levels, `before` in a restore's `searchEngines`, `present` and `applied` on a plugin, `source` and `overridden` on a plugin setting, `enabled` in an install's report, `dropped` on a widget, `next`, `manualTotal`, `automaticTotal` and `unsaved` on the blocks (which take `limit`, `cursor` and `manual`). Security fixes that narrow what some tokens may do: changing where platform mail goes also needs `SET_CREDENTIALS`; changing where a site's links point (its base URL or, without one, its first host) also needs `MANAGE_TENANCIES`, whether the hosts are edited or a restore takes them from the archive, and so does choosing the default site; a site created from a backup takes the archive's base URL only with it; a token changes a role only while every holder is within its reach; `hiddenFromSearchEngines`, an embed host's `sites` and `quarantinedSites` are empty for a caller without `VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`; an IPv6 range wider than a `/32`, or IPv6 ranges together above a `/24`, need `MANAGE_PROTECTION`; lockout values have a range. The activity log's cursor is now an opaque text: one taken from an earlier release answers `400`. |
| `1.6.0` | Script hosts (the list, and their assignment to sites); Site pages; Site review; Site fragments; Site messages; Site files; Site documents; Site icons (with the web app manifest); Site settings; Site logs (with bandwidth and insights). New fields: `consoleUrl` on a site, on a hosts change (absent keeps it) and in a restore's `routing`. |
| `1.7.0` | New field: `fromSite` in the body of the platform restore and of its dry run. |
| `1.8.0` | Sign-in (what the platform's and each site's sign-in asks); removing the two-factor sign-in of a platform user, a site user or a site superadmin. Single sign-on: the providers and what each console does with them; removing the provider links of the same three. New fields: `twoFactor` and `providerLinked` on those three. A value of the wrong type inside a nested object is now refused with the whole path in `field`, in the settings calls of earlier releases too: `smtp.port`, where it was `port`. A security fix that narrows an input: no new account may be called `system` or `cli`, as none may start with `api:`, because the audit log writes the server itself that way (`400 user.invalid-username`); accounts that have such a name keep working. |

## What a client should do to stay compatible

- **Ignore response fields you do not know.** New ones appear within `v1` (rule 3).
- **Branch on `status` first, then on `code`.** A problem document (`application/problem+json`) always has a
  `status` and a stable `code`; a code you do not know is handled by its status class. The `detail` sentence is for a
  reader and may be reworded in any release; never parse it.
- **Treat a job's `state` as closed:** `queued`, `running`, `succeeded`, `failed`. A job's report is open (rule 3).
- **Send an `Idempotency-Key` on every `POST` you might retry**, and retry with the same key. The upload-session calls
  ignore it (an upload resumes by its own id), and so do three that change nothing stored (a page's preview,
  reading a site's templates from disk again, and checking a sign-in provider) and the ones that set a state (a plugin's
  enable, disable and retry; a user's or a site superadmin's suspend, resume, enable and disable; a site template's reset; a
  kernel setting's adopt; blocking an address): sent again, they set the same state again, and a repeated block starts its
  period again. A site's suspend, resume and CAPTCHA switch-off do take the key, and so do publishing, unpublishing and
  every review step of a page: withdrawing a change twice would discard one made in between. A retry of a call that started a job
  answers with the same job; one that was refused answers with the same refusal, except two kinds that are not kept
  under the key, so that the retry is checked again: a refusal about the upload itself (not found, not complete, or of
  the wrong kind), and a missing permission (`auth.*`). A password is not part of what makes two requests the
  same (the server keeps no digest of it), so a retry that changes only a password is answered with the first answer:
  send a new key to set a different one. The server keeps up to 50,000 keys per token, each for 7 days; past that a
  new key is refused with `429 idempotency.too-many-keys` and `Retry-After`. Use a key per operation, not per attempt.
- **Honour `Retry-After`.** API calls pass the same rate limiter as every other request; a throttled call gets `429`
  with `Retry-After`, and the retry should keep its `Idempotency-Key`. A program with many calls to make also paces
  itself: as shipped an address gets 120 calls at once and then 2 a second, and one outside the server that keeps
  collecting `429`s is blocked for a while. Send one call at a time and at most 2 a second
  ([Administration](ADMINISTRATION.md) §17, *Rate limits*).
- **Expect `503 job.shutting-down` around a restart.** Once a restart is accepted the node takes no new jobs, and jobs
  still queued end `failed` with `job.interrupted` after it: they did not start, so send them again.
- **Treat a list's `next` as opaque** and stop when it is `null`. Start again without a cursor when one is refused.
- **Use `?dryRun=true` where it is offered** before an irreversible call: it runs every check that can be made without
  acting, and changes nothing. A call that does not list the parameter refuses it with `400 operation.no-dry-run`, and
  nothing is done. (Before `1.6.0` such a call ignored the parameter and acted, and `?dryRun` without a value was read
  as absent; it is now `400 request.invalid-parameter`.) `dryRun=false` is accepted by every call.
- **Send only fields the call takes.** A `PATCH`, and every call added since `1.6.0`, refuses any other with
  `400 request.unknown-field`. Most `POST` and `PUT` calls of `1.4.0` and `1.5.0` ignore it, a few refuse it, and each
  stays that way in `v1`.
  Leave out a field you do not want to change rather than sending `null`, which clears it or is refused. The two calls
  that set what a console does with a sign-in provider (`PUT …/app/sso/{id}/platform` and `…/sites/{siteId}`) replace
  what was set: send every field there, since one left out is `false`.
- **A refusal names a field of a nested object with its path**, such as `smtp.port` or `create.role`.
- **Read what waits for a restart.** A kernel-settings save and a plugin's platform settings save answer
  `pendingRestart`: the keys saved since the node started, which apply after the next restart. The plugin list
  answers `restartRequired`, and `GET /__api/v1/app/about` reports plugin changes and pending kernel settings under
  `restart`. `POST /__api/v1/app/restart` applies them.

## What the API never does

- It never returns a secret: no password, password hash, token or SMTP password. A read says whether one is set.
  The one exception is a **full backup archive** (a stored backup's download, or a live archive with
  `purpose=full`): it is the site as it is, password hashes and encrypted secrets included, and needs its own
  capability (`DOWNLOAD_FULL_BACKUPS`, or `DOWNLOAD_FULL_BACKUP` for a site token).
- It never lets a token manage tokens. Issuing, reactivating, rotating and revoking a token stay in the console.
- It never crosses realms: a platform token cannot act through a site path, nor a site token on another site.
- It never grants a token more than its issuer holds at the moment of the call. A token stops working when its
  issuer is disabled or deleted, loses any permission the token holds, or changes their password (until
  reactivated). A job queued by a token checks this again when it starts.

## What is not part of this contract

- **The `detail` text** of a problem document, log and audit line formats, and the text of job log lines.
- **The console** (`/__app/…`, `/__admin/…`): screens, forms and their routes may change in any release.
- **Operations not yet in the API.** The API grows by whole groups per release; a console action that has no API
  operation yet is not a promise of its eventual shape. `docs/api/console-coverage.yml` lists every route of
  the kernel's console with its API operation, the release it is planned for, or the reason it stays with people. (The
  protection module's screens are not in it; that module describes its own operations while it runs.)
- **The OpenAPI document's layout** (ordering, formatting, schema names chosen by the generator). Its meaning is
  covered; its bytes are not.
- **Performance and limits** beyond the documented defaults, which are configuration (`runway.api.*`).

## The human-only list

Some console actions stay with people on purpose: the first-run wizard, issuing and managing API tokens, signing in
and out, password recovery and a person's own account screen, linking one's own account to a sign-in provider, the console
language switch, answering the browser defences on sign-in (CAPTCHA, "remember this device"), and the application
superadmin's confirmation of a mail account someone else changed. Form and chrome pages that hold no data of their own (a
new-item form, the preview window, the console home pages) are not mirrored either: their data is served by the API's reads.
The full list, with the reason for each route, is `docs/api/console-coverage.yml`; a test keeps it in step with the
console.
