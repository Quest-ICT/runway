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
secret coming back), the behaviour is fixed in `v1` and the CHANGELOG says so under "Admin API" in that release.

**Every release says what changed.** Each release's CHANGELOG carries an "Admin API" line: the operations added, the
fields added, anything fixed under the security exception, or "unchanged".

## What each release added

The API grows by whole groups. Each one is listed under its tag in `docs/api/openapi.json`.

| Release | Added |
|---|---|
| `1.4.0` | `v1` itself: System (about, health, dashboard, template cache), Jobs, Uploads, Token, Sites, Site superadmins, Site templates, Backups (and restore), Site users, Site roles and permissions. |
| `1.5.0` | Restart (in System); Platform settings; Kernel settings; Embed hosts; Log levels; Platform activity (with bandwidth); Platform users; Platform roles and permissions; Plugins (with their platform settings); Site plugins and widgets; Site search engines; Protection (served by the protection module, so present only while it runs). New fields: `searchEngines` on sites, a site's dashboard, restores and creates from a backup; `applied` on a widget settings change; `hiddenFromSearchEngines` on the platform dashboard. |

## What a client should do to stay compatible

- **Ignore response fields you do not know.** New ones appear within `v1` (rule 3).
- **Branch on `status` first, then on `code`.** A problem document (`application/problem+json`) always has a
  `status` and a stable `code`; a code you do not know is handled by its status class. The `detail` sentence is for a
  reader and may be reworded in any release; never parse it.
- **Treat a job's `state` as closed:** `queued`, `running`, `succeeded`, `failed`. A job's report is open (rule 3).
- **Send an `Idempotency-Key` on every `POST` you might retry**, and retry with the same key. The upload-session calls
  ignore it (an upload resumes by its own id), and so do the ones that set a state (a plugin's enable, disable and
  retry; a user's or a site superadmin's suspend, resume, enable and disable; a site template's reset; a kernel
  setting's adopt; blocking an address): sent again, they set the same state again, and a repeated block starts its
  period again. A site's suspend, resume and CAPTCHA switch-off do take the key. A refusal about an upload that is
  not complete yet is not kept under the key, so the retry works once the upload is complete. A retry of a call that started a job answers with the
  same job; one that was refused answers with the same refusal. A password is not part of what makes two requests the
  same (the server keeps no digest of it), so a retry that changes only a password is answered with the first answer:
  send a new key to set a different one.
- **Honour `Retry-After`.** API calls pass the same rate limiter as every other request; a throttled call gets `429`
  with `Retry-After`, and the retry should keep its `Idempotency-Key`.
- **Use `?dryRun=true` where it is offered** before an irreversible call: it runs every check and changes nothing.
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
  operation yet is not a promise of its eventual shape. `docs/api/console-coverage.yml` lists every console route
  with its API operation, the release it is planned for, or the reason it stays with people.
- **The OpenAPI document's layout** (ordering, formatting, schema names chosen by the generator). Its meaning is
  covered; its bytes are not.
- **Performance and limits** beyond the documented defaults, which are configuration (`runway.api.*`).

## The human-only list

Some console actions stay with people on purpose: the first-run wizard, issuing and managing API tokens, signing in
and out, password recovery and a person's own account screen, the console language switch, and the browser defences
on sign-in (CAPTCHA, "remember this device"). Form and chrome pages that hold no data of their own (a new-item form,
the preview window, the console home pages) are not mirrored either: their data is served by the API's reads. The
full list, with the reason for each route, is `docs/api/console-coverage.yml`; a test keeps it in step with the
console.
