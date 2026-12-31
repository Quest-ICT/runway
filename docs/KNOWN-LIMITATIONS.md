# Known limitations — the state of the code now

> **What this is:** an honest, current list of what Runway does **not** do, or does only partially, in the
> code as it stands (release `1.0.0`; the exact version is in the [CHANGELOG](../CHANGELOG.md)). The plugin
> contract was frozen at SPI `1.0.0`, changes only additively within `1.x`, and is enforced at load time ([SPI-STABILITY.md](SPI-STABILITY.md));
> configuration, the data folder and backups are governed by
> [CONFIGURATION-AND-DATA-STABILITY.md](CONFIGURATION-AND-DATA-STABILITY.md), which binds from `1.0.0`. The data
> folder and backup archives carry the version markers that promise is built on (`external/layout.yml`, a
> backup's `formatVersion`). Read the CHANGELOG's upgrade notes and take a backup before upgrading.

This file is part of the release and is kept truthful: an item leaves the list in the same change that
closes it. Items marked **after 1.0** are decided: they are not part of the `1.0.0` scope.

## Platform

- **The admin API does not reach plugins' own actions.** Since `1.6.0` it covers every action of the kernel's console,
  the platform's and each site's, except those kept for people on purpose (marked `human` in
  `docs/api/console-coverage.yml`: issuing API tokens, a person's own account, and the like); the protection module
  brings its own calls. What the other plugins do on their own screens (blog, database, search, contact) needs a person
  in the console until a later release with a new plugin interface; their settings are covered.
- **The admin API stores binary files one at a time.** An image or a document takes four calls (open an upload, send it,
  complete it, store it) and there is no call for several files, so with the shipped rate limit the first sync of a
  large site takes hours. Administration §17, *Rate limits*, has the figures and what to do.
- **Admin API housekeeping is per call, not per token.** Upload sessions are capped in size per kind, and a session
  opens only when the disk has room for it, but there is no total quota per token: several large uploads opened at
  once can each pass that check. Unused uploads are removed after 24 hours (at the next upload, or at start-up).
  Give programs only the upload capabilities they need, and keep disk headroom for the largest upload you allow.
- **Admin API jobs on a cluster.** A job runs on the node that accepted it, and a node marks its own unfinished jobs
  *interrupted* when it starts again, recognising them by host name. Two nodes on one host sharing a data folder
  therefore mark each other's running jobs on a restart, and a job on a node that never comes back stays *running*
  in its record. Run one node per host when programs use jobs.
- **An interrupted call keeps its `Idempotency-Key`.** If the server stops while a call with a key is running, a
  retry with the same key answers `409 idempotency.in-flight` until the record is pruned (7 days): retry with a new
  key after a restart.
- **The limit of `Idempotency-Key`s per token counts whole days.** A token may hold 50,000 of them. Each is kept for 7
  days, but the count goes down at midnight UTC, when a whole day of them has expired, so a token at its limit can wait
  up to a day longer than its oldest key lives.
- **An edit saved in the same instant a restore replaces the site.** What a restore keeps of the site's record (hosts,
  suspension, search engines) is safe from this. Another file of the site (its users, a page, a setting) that someone
  saves at the very moment the restored files are put in place can land in the restored site as it was before. The moment
  is the swap at the end, not the time the backup takes to unpack. Restore when nobody is editing the site, and check
  **Users** after a restore meant to change who can sign in.
- **Clustering is single-writer.** Multi-node works and is opt-in (`runway.cluster.enabled=true`), on one data folder
  that every node mounts (Administration §2): HTTP sessions live in a Hazelcast `IMap` and cache-invalidation events
  are relayed over a Hazelcast topic, so
  instances behind a load balancer share sessions and evict in step. The default is **off** (no Hazelcast
  member, the container's own `HttpSession`). Not built (**after 1.0**): **read-only edge/replica nodes**
  and a **distributed write lock**. The filesystem/YAML stores serialize writes per site within one JVM only,
  so two nodes writing the same site are last-writer-wins at file granularity: keep authoring on one node.
- **Protection changes reach the other nodes after a few seconds, and some state is per node.** The operator
  sign-in's protection settings and manual blocks are taken over from the stored file, which each node looks at every
  5 seconds; until then a blocked address can still reach the other nodes. Automatic blocks, rate-limit counts and
  login-lockout counts are each node's own, so behind a load balancer a client gets a limit per node. Two changes
  saved on two nodes in the same instant are last-writer-wins, like any other file.
- **Clearing the template cache acts on one node.** *Platform settings → Clear template cache* empties the
  cache of the node that answered the request. On a cluster, a site **reload** evicts that site's templates
  on every node (its change event is relayed); a cluster-wide clear-all needs a relay message type that does
  not exist yet (**after 1.0**).
- **Linux-only installer.** The self-extracting `.bin` targets Linux with systemd. A Windows installer is
  **after 1.0**.
- **Backups go to folders, not to object storage.** Per-site backups, retention, the opt-in schedule and the
  best-effort **off-host mirror folder** (`runway.backups.offsite-dir`) ship. Pushing backups to S3/GCS
  directly is **after 1.0**, as a plugin; until then point the mirror at a mounted share or sync it with a
  sidecar.

## Security

- **Two-factor sign-in uses codes, not passkeys.** An authenticator app's code stops someone who has only the password. It
  does not stop a false sign-in page that asks for both and passes them on at once; only a passkey would, and Runway has
  none yet. It is optional until the operator requires it, and an API token never needs a code (Administration §9.2).
- **Single sign-on is OpenID Connect only**, and only for signing in. No SAML; signing out of Runway does not sign out at the
  provider; Runway is not told when somebody is removed there. They cannot sign in again where passwords are refused, but an
  open session lasts up to 12 hours and **their API tokens go on working**: suspend the account (Administration §9.3).
- **Suspending an account that is not linked does not keep its person out where a provider's rule makes accounts.** Runway
  does not match people by name or address, so they get a new account while they are in the group. Take them out of the group
  at the provider (Administration §9.3).
- **An account without a password is not asked anything again before it sets two-factor sign-in up or links a provider**: having
  signed in through the provider in the last 15 minutes is enough. That stops somebody who finds an open session later, not
  somebody at the person's own browser in those minutes.
- **A plugin that signs its own members in through a provider must keep the sign-in under way in a cookie named `__Host-…`.**
  With another name, and with sites you do not trust under the same domain, such a site can set the cookie and have a visitor
  signed in as somebody else. Ask the plugin's author (Plugin development, *Signing members in through a provider*).
- **Somebody determined can keep a sign-in provider busy.** At most four calls at a time go to one provider for the consoles, and
  visitors can cause them with made-up answers. An address that sends ten of those is no longer passed on for ten minutes, so it
  takes many addresses. The pinned superadmin's password works meanwhile.
- **The public-page CSP is no stronger than the host allowlist against injected markup — and no weaker.**
  Public pages carry a nonce derived from the page version plus `'strict-dynamic'`, and the response edge
  stamps that nonce only on the scripts the `'self'` + host-allowlist policy would have run (same-origin or
  allowlisted `src`; never an inline script). An injected inline script or foreign-host script therefore stays
  blocked in `enforce` mode, but an injected `<script src>` pointing at the site itself or at an allowlisted
  host runs — as it did under the allowlist policy — and, through `'strict-dynamic'`, may load further scripts
  from any host. Template escaping is the defence against injection itself. What the nonce closes is the
  host-allowlist bypass for parser-inserted scripts, and it blocks scripts written at runtime
  (`document.write`).
- **Some responses keep the host-allowlist policy.** The pages of a site with the strict policy always do, with that
  site's own list. Responses without a page version (error pages, plugin
  endpoints, the maintenance page), a page larger than the 8 MiB rewrite buffer, and a page whose markup
  already contains its own nonce (copied in through an input the page version does not fold — e.g. into an
  `<iframe srcdoc>`) or a foreign preload hint the edge cannot remove (below) carry `'self'` plus the host
  allowlist, without a nonce.
- **Inline-SVG scripts do not run under `enforce`.** The stamp needs a `src` attribute and an empty element:
  an SVG `<script href>` names its file in `href` (which an HTML `<script>` ignores, running its text), and an
  SVG `<script src>` runs its text, so neither can be stamped safely without building the document tree. Load
  the code with a normal `<script src>` in the page. For the same reason a `<script src>` placed inside an SVG
  `<title>` or `<style>` is left unstamped: the edge reads those as text (as HTML does), while inside `<svg>` the
  browser does not — under `enforce` such a script is blocked rather than guessed at.
- **Preload hints to a host outside the policy are removed from public pages.** Under `'strict-dynamic'` a browser
  fetches a `<link rel="modulepreload">` or `<link rel="prefetch">` from any host (measured in Chrome 155), so the
  edge removes such a link — and a `preload` with a script-class `as` — unless its URL is on the site's origin or a
  host the policy names. A hint written inside an SVG `<title>`/`<style>` (or another element the edge reads as
  text), or inside an `<iframe srcdoc>`, cannot be removed safely; that response then falls back to the
  host-allowlist policy without a nonce and with `no-store` (the fetch is blocked; the page loses shared caching
  until the hint is gone). A page that merely *shows* such a tag written literally — unescaped inside a
  `<textarea>`, or in an inline script's string — falls back the same way, because the edge builds no document
  tree and cannot tell which element the browser will make of it; a sample escaped as text (`&lt;link …&gt;`, what
  a code block normally holds) is not affected. The same fallback covers markup the edge cannot read with certainty
  the way the browser will: after an inline `<svg>`, `<math>`, `<select>` or `<template>`, a
  raw-text element (`<style>`, `<title>`, `<script>` …) or `<![CDATA[` whose two possible readings disagree, a
  `<noscript>` that reads differently with scripting on and off, or a `<base>` there. Well-formed pages never reach
  it; the edge follows every tokenizer state that does not depend on the document tree (bogus comments, DOCTYPE,
  end-tag attributes, the script escape states), checked against Chrome 155 on a corpus of crafted pages.
- **`preconnect`, `dns-prefetch` and `prerender` hints reach any host, under any policy.** CSP has no directive for
  the first two, and Chrome's prerender (NoState prefetch) contacted a foreign host under the host-allowlist policy
  too (measured in Chrome 155). Injected markup can therefore make a visitor's browser open a connection to (never
  run code from) a host of its choosing; this is unchanged by the public nonce, and template escaping is the
  defence.
- **A site's own scripts can act as that site's signed-in console users, unless its console has an address of its
  own.** By default a site's public pages and its console (`/__admin`) share one origin, and CSP cannot separate two
  documents on one origin: a script on a public page can call the console with the session of a site user signed in in
  the same browser. Since `1.6.0` the operator can give the site's console a host name of its own, which separates them
  (Administration §10, *A separate address for the site's console*); it is off until set, because the name needs DNS and
  a certificate. And whoever can put a `.js` file
  on a site (*Configure site*, or template editing) can run any script on its public pages, because under
  `'strict-dynamic'` a same-origin script may load others from any host. The operator console is kept off site host
  names for this reason (Administration §8.6). Since 1.6.0 the operator can give a site's console a host name of its own,
  which separates the two (Administration §10).
- **A script on a public page can keep a manager out of a console under the same domain.** With the site on
  `www.example.com` and its console on `admin.example.com`, the script can set cookies for `example.com`, and the browser
  sends them to the console: a second session cookie, or too many of them, and the console answers with an error or forgets
  the sign-in. It gains no access. A console name under another registered domain is out of its reach (Administration
  §10).
- **A site's strict security policy and a captcha on a public form exclude each other.** The strict policy allows no
  third-party script except from the script hosts the operator assigned to the site, and it does not include the
  captcha's hosts (Administration §8.4). The sign-in page is not affected.
- **CSP is report-only out of the box.** `runway.csp.mode: enforce` is the operator's switch after reviewing
  the violation log (Administration §8.4).

## Console and content

- **Accessibility: structural baseline only.** Every console screen has accessible names, `lang`,
  landmarks, a skip link, `aria-current` on the active kernel menu entry and table header scopes, and a test
  keeps them there. Not done yet: a **colour-contrast audit**, **live regions** for status messages that
  appear without a page load, and `aria-current` on **plugin-contributed menu entries** (the kernel's own
  entries carry it; a plugin's entry is marked active by nothing). The password show/hide toggle stays out
  of the tab order on purpose (its name and state are exposed).
- **The page editor's live preview follows the code, not the metadata.** Unsaved edits in *Page HTML* and
  *Decoupled logic* render as you type; unsaved title, path or master changes show only after **Save**, and
  the popped-out preview window always shows the saved page. If a live render fails (no answer within 15
  seconds), the panel returns to the saved page and stops following edits until the editor is reloaded.
- **A site's storage limit covers its uploads, not every file it has.** The limit on Sites (off by default)
  counts and gates what is under the site's `static/` folder: the Static files and Documents uploads. Pages,
  fragments, pending revisions and messages (each save bounded by the 16 MiB form limit, not in number), plugin
  files (`sites/<id>/plugins/`, 16 MiB per write) and the site's own logs and statistics are neither counted nor
  refused, and nothing bounds the **number** of files, so many tiny files can exhaust a filesystem's inodes before
  its bytes. On a server whose sites are not all yours, also put the data folder on its own filesystem or mount.
  The check holds a lock on one node only: on a cluster, two nodes uploading to one site at the same moment can
  both pass it (authoring belongs on one node anyway, see *Clustering*).
- **No per-site bandwidth chart for the operator.** `/__app/bandwidth` lists every site's totals; the
  per-site chart is on the site's own console only.
- **Site insights count crawlers.** The tenant **Insights** screen (top 404s, most-visited pages) reads the
  per-site access log, which records no user agent, so a crawler's requests count like a visitor's (the
  screen says so). A busy site's tallies can be approximate: each keeps at most 5,000 distinct paths and a
  scan stops after two million lines, and the screen flags both.
- **Audit export is capped.** The journal viewers' CSV download carries at most 10,000 rows per request
  (a capped download carries `X-Runway-Audit-Incomplete: true`); narrow the date range for more.
- **Six path advisories are not quality checks.** The page editor's checks on page paths stay in the editor
  rather than in the `PageQualityCheck` set, because the checks' view of a page does not carry the raw
  per-language paths; they are advisory and never block publishing on an *Enforced* or *Reviewed* site.

## Plugins

- **Only the essential protection plugin ships in the installer.** It is seeded into
  `external/plugins/protection/` on a fresh install and refreshed on every upgrade (it is lockstep with the
  kernel; the previous jar and descriptor are kept as `*.bak`, edited templates/i18n are backed up). Every
  other plugin (such as search and search-lucene) is a deliberate operator install; there is no plugin
  marketplace or auto-update path.
- **Plugins built for the pre-1.0 plugin contract do not load.** The plugin contract is frozen at SPI `1.0.0`
  ([SPI-STABILITY.md](SPI-STABILITY.md)). A plugin with a `mainClass` that declares no `requiresSpi` floor of at
  least `0.4.0` — or any plugin that links Runway's internal classes — shows **Blocked** on **Plugins** with the
  reason; the platform runs without it until you install the plugin's release made for Runway 1.0
  (Administration §11).
- **A plugin cannot add servlet filters, security chains or CSP hosts.** These are outside the 1.0 contract (they
  reach every request); only the essential protection plugin uses them. A plugin whose script loads from or frames
  a third-party host needs the operator to add it to `runway.csp.extra-hosts`.
- **A multipart body reaches a plugin route raw.** A plugin route receives a `multipart/form-data` body as bytes
  and parses it itself, and takes its CSRF token in the `X-CSRF-TOKEN` header (no first-party plugin accepts
  uploads).
- **Billboard and News plugins are not built** (**after 1.0**, as plugin releases).
- **The search plugin's rate limit is a courtesy limiter, not a defence.** It keys on the client address after
  the kernel's trusted-proxy gate; the kernel's own edge guard is the abuse floor.
- **A search index rebuilds by rendering every page once per language.** A page is indexed as rendered in
  each language it exists in (bundle strings included), so the first query after a change renders the site's
  pages to rebuild the index — slower than later queries on a
  large multilingual site. A change no event announces (a template edited on disk) reaches the index after the
  search plugin's freshness window or the search settings' **Rebuild index** button.

## By design — not limitations

- **"Hidden from search engines" asks; it does not lock.** A hidden site's pages stay reachable to anyone who has
  the address, and a crawler that ignores `robots.txt` and `X-Robots-Tag` can still read them; keep people out with
  maintenance mode or suspension. A crawler that obeys the `Disallow` never refetches a page, so a page indexed
  before the site was hidden can stay listed as a bare address for a while (ADMINISTRATION §10). The kernel withholds
  the IndexNow key file, so engines refuse any IndexNow submission for a hidden site, but the discoverability
  plugin does not yet know the setting and still queues and sends them: the requests go out and are rejected.

- **Runway's own data is on files.** The kernel is filesystem/YAML-backed on purpose; there is no SQL
  layer to configure, and the first-run wizard provisions the app superadmin and first site, never a
  database. Plugins that need one use PostgreSQL or MariaDB through the **database plugins**
  (ADMINISTRATION §11.1), with these limits:
  - a site's **transfer copy** carries no database data (the copy starts with an empty schema), so
    plugins keep there only data a transfer may leave behind;
  - the Runway-wide schema (`<ns>_app`) is in no site backup; back it up with the database's own tools;
  - a site's database data in one backup is capped by `backupBudgetMiB` (default 128 MiB compressed);
  - isolation between sites inside the database is enforced by the plugins' code (one account reaches
    every schema), as everywhere else in Runway where plugins are trusted code.
- **Central seed changes do not back-propagate to existing tenants.** Each tenant owns its copy of the
  seeded master/templates after creation (the self-containment law); improving the seed affects only
  *new* tenants. This is the deliberate price of complete tenant isolation and portable backups.
- **No public draft-preview link.** A draft is previewed inside the console only; there is
  no shareable URL that shows unpublished content to someone without a console account.
