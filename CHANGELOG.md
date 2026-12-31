# Changelog

All notable changes are recorded here. Versions follow [Semantic Versioning](https://semver.org/).

## [1.8.0] — 2026-12-31

_Two-factor sign-in with codes from an authenticator app, and single sign-on through Microsoft Entra ID, Google Workspace,
Keycloak and other OpenID Connect providers, on both consoles and both optional. The plugin contract is SPI `1.3.0`: three
services added, nothing changed for existing plugins. The demo plugin `2.2.0` uses them; the other published plugins are
unchanged._

### Upgrading — read this first

**From `1.7.0`: a kernel upgrade, no flag, nothing to change by hand.** Coming from an older release, read the *Upgrading*
part of each release in between first, then install this one directly. Nobody's sign-in changes until somebody turns two-factor
sign-in on, or you set a sign-in provider up. Paths are the installer defaults (`/opt/runway`, `/opt/runway-data`).

**1. Back up.** Take each site's backup (**Backups**) and copy `/opt/runway-data/external/` somewhere **outside**
`external/plugins/`.

**2. Upgrade the kernel.** On a cluster, stop every node first, upgrade them all, then start them. A node still on 1.7.0 answers
with errors a browser that is signing in, or setting two-factor sign-in up, on a 1.8.0 node, and asks nobody for a code.

```bash
chmod +x runway-1.8.0.bin
sudo ./runway-1.8.0.bin -y
```

The essential plugin moves with the kernel to `1.8.0`, so the installer refreshes it; expect these lines, once:

```
refreshing bundled plugin 'protection' from this release (it moves with the kernel; files you edited are backed up)
plugin 'protection': plugin.yml replaced (the previous one kept as plugin.yml.bak, for a rollback)
plugin 'protection': runway-plugin-protection.jar replaced (the previous one kept as runway-plugin-protection.jar.bak, for a rollback)
keeping the bundled plugins in the release: /opt/runway-1.8.0/seed/ (the repair copy — Administration §12)
```

**3. Check.**
- **About Runway** shows `1.8.0`, and on **Plugins** every row is *Loaded* and none *Blocked*; protection shows `1.8.0`.
- Each site answers and its console signs in as before. People signed in during the upgrade sign in once more.

What people may notice:
- Password-reset links mailed to **site superadmins** before the upgrade no longer work: they ask for a new one. The first item
  under *Security* says why, and how to find out whether that hole was used on your server.
- Where the sign-in has a CAPTCHA, it is asked once more on browsers that had *Remember this device*.
- Monitoring that watches for new or missing series sees two new families:
  `spring_security_filterchains_SsoFilter_*` and `spring_security_filterchains_SecondFactorFilter_*`.

**4. Before you use two-factor sign-in or single sign-on**, read Administration §9.2 or §9.3. For both,
`runway.security.secret-key` must be set (the installer sets it) and the server's clock must be synchronized (`timedatectl`).
- *Two-factor sign-in:* turn it on for your own account first, and keep the recovery codes. From then on the console asks you
  for a code before changes that affect who has access.
- *Single sign-on:* link your own account and sign in with it before you refuse passwords anywhere, and make sure that the
  pinned superadmin's password works. `server.servlet.session.cookie.same-site`, if you set it, must not be `strict`.

**5. Rollback**, if needed: `sudo bash runway-1.7.0.bin -y` puts 1.7.0 back, its protection files included (on a cluster, stop
every node first). **1.7.0 knows neither: the password alone opens every account again**, also where you required a code or
refused passwords, until you roll forward. People whose account was made by a sign-in provider's rule have no password, so they
cannot sign in until an administrator gives them one. Read *Rolling back from 1.8.0* in Administration §15 first, also about
restoring a site meanwhile.

### Security

- **A reset link could change a superadmin's password.** An administrator of one site who knew the internal id of a
  superadmin managing other sites too could restore a backup holding a user with that id, and have a *Forgot your password?*
  link for that user set the superadmin's password. It needed platform mail to be configured. Every release up to `1.7.0` has
  it. A link now changes only the kind of account it was made for, and a user in a site's file who has a superadmin's id is
  ignored, named in the server's log and removed at the next change of that site's users, and a restore leaves such a user out;
  one that calls itself a superadmin is an ordinary user of the site. **Links mailed to site superadmins before the upgrade no
  longer work: ask for a new one.**
  **To find out whether it was used on your server**, if platform mail is configured: search the server's log for
  `password reset via recovery for tenant-superadmin` and ask each superadmin named there whether they made that reset. A
  name that is not a superadmin's is a sure sign of misuse; the right name proves nothing, because whoever did it chose the name. The same
  reset is in that site's audit log as `recovery.completed`. A superadmin whose password stopped working is another sign. A
  clean `users.yml` proves nothing either: the planted user has to be gone before the link works. The logs only reach as far
  back as you keep them, so if in doubt set new passwords for the site superadmins; the upgrade does not change a password that
  was set this way.
- **A site's page could be shown on its console's own address.** A site can have a console address of its own (since `1.6.0`) so
  that scripts on its public pages cannot act as the managers signed in to the console. A page with the address `/logout`, and
  the site's own error page for an unknown address beginning with `/__`, were shown on the console's address all the same, with
  their scripts. It takes somebody who may edit the site's pages, or a third party's script on them. `1.6.0` and `1.7.0` have
  it, on sites with a console address of their own. Now nothing of a site is shown where only the consoles answer.
- **The session cookie is `HttpOnly`.** A script on a page at the same address as a console, a third party's included, could
  read the cookie of someone signed in there and send it elsewhere. With clustering on it was so already.

### Added

- **Two-factor sign-in.** On **Account** each person can turn it on: from then on the sign-in asks for a six-digit code from
  their phone after the password. Ten recovery codes cover a lost phone. Off until someone turns it on (Administration §9.2).
- **Requiring it**, for the platform's accounts, for every site's console, or by one site for its own. Whoever does not have it
  sets it up at the next sign-in.
- **Not asking again on the same browser** for a number of days, 30 as shipped, set for the platform console and for each
  site; 0 asks at every sign-in.
- **Another phone**: moving it to a new phone, also where it is required.
- **Removing it for someone** who lost their phone, by whoever may reset their password; for the pinned superadmin,
  `--reset-superadmin-two-factor` on the server.
- **Single sign-on** through OpenID Connect providers, such as Microsoft Entra ID, Google Workspace and Keycloak, on
  **Settings → Single sign-on**. Only the platform sets providers up and says which consoles use them; nothing is offered until
  then (Administration §9.3). A person links their own account with their password, or a rule makes an account for whoever
  is in a group you name at the provider. The sign-in page asks before it makes one.
- **Refusing passwords** where single sign-on is used, for the platform console and for each site. Sessions opened with a
  password end too. The pinned superadmin's password always works on the platform console.
- **For plugins (SPI `1.3.0`)**: `SecondFactor` asks the signed-in person for a code before something serious;
  `OneTimeCodes` offers authenticator-app codes, and `ExternalSignIn` sign-in through a provider, to accounts a plugin keeps
  itself. The testkit's `FakeCodes` and `FakeSignIn` stand in for them and refuse what the host refuses.

### Changed

- From someone who has two-factor sign-in, the console asks for a code before a change that gives somebody a way in: accounts
  and permissions, API tokens, restores, platform and server settings, a new site or its hosts, plugins and their settings. One code counts for 15 minutes.
- A restore that takes the backup's accounts says when an account loses its second factor or goes back to an earlier one, when
  the backup's codes cannot be checked on this server, and when the site's requirement ends with it. It also says when links
  to sign-in providers were lost, left out, brought back or cannot be read, when an account has no way in, and when a user with
  a superadmin's id was left out. A restore made by a site brings back only the links the site still has.
- The CAPTCHA is asked once more on every browser that had *Remember this device*: cookies given before the upgrade no longer
  count.
- No new account can be named `system` or `cli`, which the logs use for the server itself. Existing ones keep working.
- A change to the files of accounts, made by hand or by another node of a cluster, counts from the next request, without a
  restart. While `external/site-users.yml` cannot be read, nobody can use a site's console, the site's own users included.
- A settings or accounts file may have up to 32 Mi characters (about 3 million before), and one that would be longer is not
  written.
- Monitoring: two new metric families, `spring_security_filterchains_SsoFilter_*` and
  `spring_security_filterchains_SecondFactorFilter_*`. They only count the requests that pass each filter.

### Admin API

- Added: `GET` and `PATCH` `/app/sign-in` and `/sites/{siteId}/sign-in`; `DELETE …/two-factor` for a platform user, a site user
  and a site superadmin; the field `twoFactor` on those three.
- Added: `/app/sso` (the sign-in providers: read, save, remove, check, and what the platform console or a site does with each);
  `DELETE …/provider-links` for the same three kinds of account, and their field `providerLinked`.
- Changed: a refusal about the type of a field inside a nested object names its full path, in the settings calls too:
  `smtp.port`, `contact.email`, `compression.gzip`. Before, it named only `port`.

## [1.7.0] — 2026-12-30

_A site can take the content of another site on purpose, for a development site and a production site with different ids.
The plugin contract (SPI `1.2.0`) is unchanged, and so are the published plugins._

### Upgrading — read this first

**From `1.6.0`: a kernel upgrade, no flag, nothing to change by hand.** Coming from an older release, read the *Upgrading*
part of each release in between first, then install this one directly. Nothing changes until you use the new option. Paths
are the installer defaults (`/opt/runway`, `/opt/runway-data`).

**1. Back up.** Take each site's backup (**Backups**) and copy `/opt/runway-data/external/` somewhere **outside**
`external/plugins/`.

**2. Upgrade the kernel:**

```bash
chmod +x runway-1.7.0.bin
sudo ./runway-1.7.0.bin -y
```

The essential plugin moves with the kernel to `1.7.0`, so the installer refreshes it; expect these lines, once:

```
refreshing bundled plugin 'protection' from this release (it moves with the kernel; files you edited are backed up)
plugin 'protection': plugin.yml replaced (the previous one kept as plugin.yml.bak, for a rollback)
plugin 'protection': runway-plugin-protection.jar replaced (the previous one kept as runway-plugin-protection.jar.bak, for a rollback)
keeping the bundled plugins in the release: /opt/runway-1.7.0/seed/ (the repair copy — Administration §12)
```

**3. Check.**
- **About Runway** shows `1.7.0`, and on **Plugins** every row is *Loaded* and none *Blocked*; protection shows `1.7.0`.
- Each site answers and its console signs in as before.

**4. Rollback**, if needed: `sudo bash runway-1.6.0.bin -y` puts 1.6.0 back, its protection files included. 1.6.0 reads
everything this release saves.

### Added
- **A site can take another site's content on purpose**, for a development site and a production site with different ids.
  On **Backups** in the platform console, type the other site's id beside the file; in the API, send `fromSite` with the
  platform restore. The site keeps its id, name, hosts, base URL, console address, suspension, maintenance and
  search-engines setting; everything else comes from the backup, and the accounts are your choice as always. Without the
  id nothing changes: another site's backup is refused, and so is one of any site but the one named. Administration §13
  lists what to check afterwards.

### Changed
- **A restore says two more things that are easy to miss**, on the screen and in the `warnings` of the API's report and dry
  run: that the site has no accounts left, because the backup carries none (a transfer copy never does), and that its
  strict policy went on or off with the backup. What a restore does is the same as before.

**Admin API:** additive: `fromSite` in the body of the platform restore and of its dry run.

## [1.6.0] — 2026-12-28

_A site's console can have an address of its own, one site can be given a third party's scripts without opening the others
to them, and every action of the site console has its API call. The plugin contract (SPI `1.2.0`) is unchanged, and so
are the published plugins._

### Upgrading — read this first

**From `1.5.x`: a kernel upgrade, no flag, nothing to change by hand.** Coming from `1.5.0`, read `1.5.1`'s *Upgrading*
first (some API tokens need one more permission), then install this release directly. Nothing about a site changes until you
use the new settings. Paths are the installer defaults (`/opt/runway`, `/opt/runway-data`).

**Before you upgrade, look at three things:**
- **Programs that call the admin API.** A call that has no dry run now refuses `dryRun=true`; until now it ignored the
  parameter and acted.
- **API tokens that hold `VIEW_SITE_LOGS`.** The permission had no call until now. With this release such a token reads the
  site's access log, visitors' addresses included where the site does not shorten them.
- **`embedHosts` written by hand in `platform.yml`.** `*`, a keyword or a scheme such as `data:` no longer counts, and the
  log says so at the start. Hosts added on the screen or through the API are not affected.

**1. Back up.** Take each site's backup (**Backups**) and copy `/opt/runway-data/external/` somewhere **outside**
`external/plugins/`.

**2. Upgrade the kernel:**

```bash
chmod +x runway-1.6.0.bin
sudo ./runway-1.6.0.bin -y
```

The essential plugin moves with the kernel to `1.6.0`, so the installer refreshes it; expect these lines, once:

```
refreshing bundled plugin 'protection' from this release (it moves with the kernel; files you edited are backed up)
plugin 'protection': plugin.yml replaced (the previous one kept as plugin.yml.bak, for a rollback)
plugin 'protection': runway-plugin-protection.jar replaced (the previous one kept as runway-plugin-protection.jar.bak, for a rollback)
keeping the bundled plugins in the release: /opt/runway-1.6.0/seed/ (the repair copy — Administration §12)
```

On a cluster, upgrade every node before you change settings: the nodes tell each other about more changes than before, and an
older node does not listen for all of them.

**3. Check.**
- **About Runway** shows `1.6.0`, and on **Plugins** every row is *Loaded* and none *Blocked*; protection shows `1.6.0`.
- Each site answers and its console signs in as before.

**4. If you use script hosts on the default site**, a load balancer that checks `/` by IP address gets `404` from then on:
let it check `/actuator/health` or `/__health`, which always answer.

**5. Rollback**, if needed: `sudo bash runway-1.5.2.bin -y` puts 1.5.2 back, its protection files included. 1.5.2 reads
everything this release saves. **If a site has a console address or script hosts, read Administration §15, *Rolling back
from 1.6.0*, first**: 1.5.2 does not know them, so the site's console answers on its public hosts again, any change of the site
made there drops the address, and a vendor's script tag left in the pages keeps running where the policy only reports. Take
the tags and the script hosts away before you go back.

### Security

- **A sign-in counts only where its console answers.** On a site with its own console address, a session opened on a
  public host is no longer honoured there, plugin pages included; the same holds for an operator's session, and
  `/actuator/**`, on a host where the operator console does not answer.
- **The strict security policy sends no nonce**, so a script on the list cannot load another from a host that is not, by
  `import()` or through a redirect either.
- **A new username cannot start with `api:`**, which names an API token in the audit log. Existing ones keep working, and
  the server log names them.

### Added

- **A separate address for a site's console.** **Sites → Edit hosts** has a **Console address** field, such as
  `https://admin.example.com`. The site's console and sign-in then answer only there, no page of the site does, and
  password-reset links lead there, so a script on the public pages can no longer act as a site manager who is signed in
  in the same browser. Someone who opens a public address on it is sent to the site's public host. Off by default; nothing
  changes for a site without one. Administration §10.
- **Script hosts: a third party's scripts on one site.** The operator lists a host, such as Google Analytics, under
  **Settings → Embed hosts** and assigns it to a site under **Sites → Scripts**. That site's public pages may then load its
  scripts, under the strict security policy too; every other site keeps its policy, byte for byte. The site needs a console
  address and a public host first, and the operator console stops answering on that site's public hosts. While the default
  site has script hosts, names that no site lists show only the consoles: list every name the site uses. An assignment
  decides only where the policy is **enforced**: where it only reports, as shipped, a script in a page runs with or
  without one. Administration §8.4.
- **The manual** says how to create a site by hand in the data folder (Administration §10.3), how to pace a program that
  sends many files or pages, with figures (§17), and that the nodes of a cluster share one data folder (§2).

### Changed

- **On a cluster, a change reaches every node at once** for the platform settings (the default site, embed hosts, script
  hosts, storage ceilings; a bandwidth cap at the next count of that node) and for a site's contact, parameters, SEO
  settings, manifest, icons, withheld documents and log settings. Before, the other nodes kept the old values until a
  restart, so a document withheld on one stayed public on the others. Settings that are applied at start-up, and log
  levels, are not affected.
- **A site's audit log records more**: changes of fragments, error pages, messages, documents, icons, the web app
  manifest, the SEO settings and maintenance mode (`fragment.…`, `messages.changed`, `document.…`, `icon.…`,
  `manifest.changed`, `seo.changed`, `site.maintenance-changed`), from the console as well as the API. Before, they left
  no line. Page and review changes are written before the console or the call answers.
- **The page and fragment editors refuse to save over a change somebody else made** after they were opened, and keep what
  was typed. Saving again replaces the other version.
- **A restore keeps the site's own log settings**, and says so when the backup's differ. It leaves out, with a warning, a
  host or base URL of the backup that is not valid.
- **A backup gets its `.zip` name only once it is complete**, and a file deleted meanwhile no longer ends it.
- **Uploaded files are checked by their size and streamed into place** instead of being read into memory, and two uploads
  of one name at once no longer overwrite each other unless replacing was asked for.
- **A wrong entry of `embedHosts`, `scriptHosts` or `siteScriptHosts` in `platform.yml`** is ignored with a warning, and
  no longer stops the start or fails pages. An embed host written by hand as `*`, a keyword or a scheme such as `data:` no
  longer counts.
- **New pages, fragments, files and documents** have names of at most 220 characters.
- **Site insights** no longer count sign-in and password-recovery addresses.

### Fixed

- **Two people or programs working on pages at the same moment could block each other for good**, and with them the page
  editor of every site, until a restart.
- **Two pages published on one address at the same moment** were both accepted, and the address then answered with an error.
- **An edit made while a page was being renamed** could be lost. A rename that cannot be done is refused before anything is
  touched.
- **Changes of different settings of one site made at the same moment** all hold, withheld documents included.
- **A site's settings file that cannot be read** no longer resets the site and is never written over without a copy: the last
  values read stay in force. If none are known, the site's documents are withheld and its logs are kept. A cluster node that
  cannot read `platform.yml` goes on with the settings it has.
- **Old logs are deleted by the retention stored now**, on every node.
- **On a site with a regional language** (`es-MX`), a page offered in that language is served; before, choosing its languages
  in the editor could make it unreachable.
- **A full or read-only disk** is no longer reported as an error in the page, and a page preview's error names the line and
  column, not the server's folder.
- **Documents** in a sub-folder, or with two dots in the name, can be withheld and deleted. Deleting one that is already gone
  says so. When an icon drawn from an SVG would be over the size limit, no icon is replaced.
- **Search finds a changed fragment's text at once**; it could take ten minutes.
- **A range outside a file** gets `416` without a body. Before, the whole file was sent under that status.
- **`HEAD` of a file of 64 KB or more** carries the same security headers as its `GET`.
- **`GET /logout`** shows the site's error page under the site's own security policy; the console's policy blocked its
  scripts.
- **The web server's own error page**, for an address it refuses such as `/a%2Fb`, has a security policy, and no longer
  names the server or repeats the address.
- **A host name with a final dot** (`example.com.`) reaches the same site as without it.
- **The log line for an operator console that answers `404`** names a site's script hosts when they are the reason, and says
  where to sign in instead.

### Admin API

- **A call that has no dry run refuses `dryRun=true`** (`400 operation.no-dry-run`) and does nothing. Until now it ignored
  the parameter and acted; this holds for the calls of `1.4.0` and `1.5.0` too. `dryRun` without a value is refused
  everywhere; `dryRun=false` is accepted everywhere.
- **A site's pages and their review**: `/sites/{siteId}/pages` (list, create, read, edit, delete, rename, publish,
  unpublish, submit, withdraw, refresh from the master template, preview) and `/sites/{siteId}/review` (list, read,
  approve, send back), with the console's permissions and the site's editorial level. An edit and an approval name the
  content they act on by its `fingerprint`, and are refused when it has changed since.
  Publishing, unpublishing and the review steps take an `Idempotency-Key`.
- **A site's fragments, error pages and messages**: `/sites/{siteId}/fragments` (list, create, read, edit, delete,
  reload, and `error-pages` to create one) and `GET` and `PATCH /sites/{siteId}/messages`. They need `CONFIGURE_SITE`.
- **A site's files, documents, icons and manifest**: `/sites/{siteId}/files`, `/storage`, `/documents`, `/icons` and
  `/manifest`. The site uploads of kind `static-file`, `document` and `icon-svg` now have calls that use them.
- **A site's settings**: `GET` and `PATCH` on `/sites/{siteId}/config`, `/seo`, `/security-policy` (the strict policy and
  the embed hosts) and `/maintenance`. `READ_SITE_SETTINGS` is enough to read them.
- **A site's logs**: `/sites/{siteId}/logs/access`, `/logs/audit`, `/logs/audit.csv`, `/logs/settings`, `/bandwidth` and
  `/insights`. The logs need `VIEW_SITE_LOGS`, which had no call until now. A token can lengthen how long the logs are
  kept, never shorten it.
- With these, every action of the site console has its API call, except the few that stay with people
  (`docs/api/console-coverage.yml` says which and why).
- **Script hosts**: `GET /app/script-hosts`, `PUT` and `DELETE /app/script-hosts/{id}`, `GET` and
  `PUT /app/sites/{siteId}/script-hosts`. Changes need `CONFIGURE_PLATFORM` and `MANAGE_TENANCIES`.
- `consoleUrl` on a site, on `PUT /app/sites/{siteId}/hosts` (absent keeps it; changing it needs `MANAGE_TENANCIES`)
  and in a restore's `routing`. With `consoleUrl`, that call needs `hosts` too.
- The calls new in this release refuse a field they do not take (`400 request.unknown-field`) and a `null` where it means
  nothing. The description says which values can be `null`. A call that the web server itself refuses gets a problem
  document.

## [1.5.2] — 2026-12-28

_A patch release. Large files under a site's `/static/` are streamed instead of being held in memory while a visitor
downloads them, and keep their own name and length; and a site can put its public pages on a strict security policy. The
plugin contract (SPI `1.2.0`) and the admin API are unchanged._

### Upgrading — read this first

**From `1.5.1` or `1.5.0`: a kernel upgrade, no flag, nothing to change by hand.** Coming from `1.5.0`, read `1.5.1`'s
*Upgrading* first (some API tokens need one more permission), then install this release directly. Paths are the
installer defaults (`/opt/runway`, `/opt/runway-data`).

**Upgrade soon if a site has public files over about 1 MB** (videos, installers, long PDFs): see *Security*.

**1. Back up.** Take each site's backup (**Backups**) and copy `/opt/runway-data/external/` somewhere **outside**
`external/plugins/`.

**2. Upgrade the kernel:**

```bash
chmod +x runway-1.5.2.bin
sudo ./runway-1.5.2.bin -y
```

The essential plugin moves with the kernel to `1.5.2`, so the installer refreshes it; expect these lines, once:

```
refreshing bundled plugin 'protection' from this release (it moves with the kernel; files you edited are backed up)
plugin 'protection': plugin.yml replaced (the previous one kept as plugin.yml.bak, for a rollback)
plugin 'protection': runway-plugin-protection.jar replaced (the previous one kept as runway-plugin-protection.jar.bak, for a rollback)
keeping the bundled plugins in the release: /opt/runway-1.5.2/seed/ (the repair copy — Administration §12)
```

**3. Check.**
- **About Runway** shows `1.5.2`, and on **Plugins** every row is *Loaded* and none *Blocked*; protection shows `1.5.2`.
- A large file answers with its length and no `f.txt`:
  `curl -s -o /dev/null -D- https://<site>/static/<file>` shows `Content-Length` and `Content-Disposition: inline`.
- If the server log of the old release holds an `OutOfMemoryError`, the restart of this upgrade also brings back any
  background work that error had stopped.

**4. Rollback**, if needed: `sudo bash runway-1.5.1.bin -y` puts 1.5.1 back, its protection files included. 1.5.1 reads
everything this release saves; it ignores a site's strict security policy, and drops the setting if the site's
embedded content is saved there.

### Security

- **A few dozen slow downloads of a large file can no longer exhaust the server's memory.** Each response, static files
  included, was copied in memory before it was sent, in case it was a page to complete or text to compress, and the copies
  were kept until the visitor had read the whole file: 24 MB or more for each download of a file over 8 MiB, less for
  a smaller one, whoever asked for it. Now only pages, and text that is going to be compressed, are held whole (up to the same limits: 8 MiB for
  a page, `runway.compression.max-buffer-bytes` to compress). Any other file streams from disk to the visitor.

### Added

- **A strict security policy for one site.** Under **Site config → Strict security policy**, a site's public pages load
  only what the site itself serves, plus the approved embed hosts it switched on: no inline styles, no captcha or other
  platform-wide hosts, no script loading another from elsewhere, and no page may show them in a frame. It is enforced even where the platform's policy only
  reports, and off by default. The pages must keep their styles and scripts in files; a captcha on a public form does not
  work under it (Site manager guide; Administration §8.4). On disk: `strict: true` in `sites/<id>/csp.yml`.

### Fixed

- **A downloaded file keeps its own name.** Static files with an extension the web framework does not know (`.exe`,
  `.bin`, `.pdf`, `.css`, `.woff2`) were sent with `Content-Disposition: inline;filename=f.txt`, and a browser could save
  an installer as `f.txt`. Static files now say `inline` with no name, so the browser uses the one in the address. Files
  under `/static/doc/` are sent as attachments with their name, as before.
- **A large download shows its progress.** A file over the limits above was sent without `Content-Length`; every static
  file now carries it, and so does a requested range.
- **A range of a text file is no longer compressed.** A client that asked for part of a style sheet or another text file,
  and offered compression, got an encoded part whose `Content-Range` did not describe it.
- **An unexpected error on a site answers `500`.** It could reach the visitor as an empty page with status `200`, and the
  access log and the per-site request metrics counted it as a success. If an alert watches server errors, it can now
  fire on errors it did not see before.
- **Deleting a site no longer leaves a folder behind.** Its bandwidth statistics, or a last log line, were written after
  the deletion and brought `sites/<id>/` back. A new site with the same id starts from zero, and is not held by the traffic
  cap the earlier one had reached. A folder left by an earlier release holds only `stats/` or `logs/` and can be deleted.
- **Error pages carry the security policy too.** A page answered after an error, or for most addresses the server refuses,
  had no `Content-Security-Policy`; now the site's error pages have the one of its other pages, and the console's its own.
- **Reloading a site re-reads its `csp.yml`.** `POST /__reload/site/<id>` kept the embed hosts it had read before, and on
  a cluster the other nodes kept them after a change on the console.

## [1.5.1] — 2026-12-25

_A patch release. It closes several ways a limited administrator or API token could reach more
than it was given, makes blocks of IPv6 addresses work, stops one unreadable site file from taking every site down,
and corrects how the admin API, restores, plugin changes and login protection behave at their edges. The plugin
contract is unchanged (SPI `1.2.0`): every plugin that runs on 1.5.0 loads unchanged._

**Admin API:** additive, with security fixes that narrow what some tokens may do (see *Security*): moving the platform
mail account also needs `SET_CREDENTIALS`; moving where a site's links point, or choosing the default site, also needs `MANAGE_TENANCIES`; a token
changes a role only while everyone who holds it is within its reach; site ids are named only to a token that may list
sites; and an IPv6 range wider than a `/32`, or IPv6 ranges that together exceed a `/24`, need `MANAGE_PROTECTION`. New
fields: `mailChangedBy` on the platform settings; `hiddenFromSearchEnginesCount` on the platform dashboard; `siteCount`
on embed hosts; `quarantinedSiteCount`, `unreadableSites` and `unreadableSiteCount` on the health report; `raisedTo` on log levels; `before` in a restore's
`searchEngines`; `present` and `applied` on a plugin; `source` and `overridden` on a plugin setting; `enabled` in an install's report; `dropped` on a widget; `next`,
`manualTotal`, `automaticTotal` and `unsaved` on the blocks, which take `limit`, `cursor` and `manual` and answer at most 500 a
page. New codes: `site.link-origin`, `site.unreadable`, `user.write-failed`, `plugin.install-pending`, `plugin.write-failed`, `settings.secret-on-server`,
`idempotency.too-many-keys`, `protection.invalid-lockout`. The Protection group is now in the description the server
serves, as 1.5.0's notes said it was.

### Upgrading — read this first

**From `1.5.0`: a kernel upgrade, no flag.** From `1.4.1` or earlier, read `1.5.0`'s *Upgrading* first, then install
this release directly. Paths are the installer defaults (`/opt/runway`, `/opt/runway-data`).

**Nothing to change by hand**, unless a program or a delegated operator does one of these:
- **An API token that changes the platform mail account** with `CONFIGURE_PLATFORM` alone gets `403`: issue one that
  also holds `SET_CREDENTIALS`. After anyone but the application superadmin moves the account, the superadmin confirms
  it on **Settings → Platform settings**; until then their own *Forgot your password?* sends nothing (everyone else's
  works). An account set up before this release needs no confirmation.
- **A token or operator holding only `MANAGE_SITE_HOSTS`** can no longer set a site's base URL, or change its first host
  when it has no base URL: that needs `MANAGE_TENANCIES` (a platform administrator in the console). A program that sets
  up new sites with only `MANAGE_SITE_HOSTS` needs the second permission.
- **A token that chooses the default site** (`PATCH /app/settings`, `PUT /app/default-site`, a demo installed as the
  default) needs `MANAGE_TENANCIES` too.
- **A token that restores with `routing: "archive"`** needs `MANAGE_TENANCIES` too when the backup's base URL or, without
  one, first host differs from the site's (for the default site, when any host differs). A restore of a site whose
  address has not changed needs nothing new, nor does `routing: "keep"`. A site created from a backup takes the
  backup's base URL only with `MANAGE_TENANCIES`.
- **A token that manages roles** gets `403 role.beyond-authority` when a holder of the role holds more than the token.
- **A token that reads the dashboard, embed hosts or health for site ids** needs `VIEW_TENANCIES` or
  `MANAGE_SITE_HOSTS`; without them it gets the counts.
- **A cursor of `GET /app/activity` kept from 1.5.0** answers `400`: start from the first page.

**1. Back up.** Take each site's backup (**Backups**) and copy `/opt/runway-data/external/` somewhere **outside**
`external/plugins/`.

**2. Upgrade the kernel:**

```bash
chmod +x runway-1.5.1.bin
sudo ./runway-1.5.1.bin -y
```

The essential plugin moves with the kernel to `1.5.1`, so the installer refreshes it; expect these lines, once:

```
refreshing bundled plugin 'protection' from this release (it moves with the kernel; files you edited are backed up)
plugin 'protection': plugin.yml replaced (the previous one kept as plugin.yml.bak, for a rollback)
plugin 'protection': runway-plugin-protection.jar replaced (the previous one kept as runway-plugin-protection.jar.bak, for a rollback)
plugin 'protection': templates/admin-app.html updated (unchanged since it was installed — no backup needed)
plugin 'protection': templates/app-dos.html updated (unchanged since it was installed — no backup needed)
plugin 'protection': templates/app-dos.th.xml updated (unchanged since it was installed — no backup needed)
plugin 'protection': i18n/messages_es.properties updated (unchanged since it was installed — no backup needed)
plugin 'protection': i18n/messages.properties updated (unchanged since it was installed — no backup needed)
keeping the bundled plugins in the release: /opt/runway-1.5.1/seed/ (the repair copy — Administration §12)
```

A file you edited is backed up and named instead of *updated*.

**3. Check.**
- **About Runway** shows `1.5.1`.
- On **Plugins**, every row is *Loaded* and none *Blocked*; protection shows `1.5.1`.
- The console home shows a **Hidden from search engines** card: with `0` and *Search engines may index every site.* when
  no site is hidden. (1.5.0's notes said the card would not show; it always does.)
- With an API token: `GET /__api/v1/app/about` answers `1.5.1`, and `GET /__api/v1/app/openapi.json` lists the
  **Protection** group.
- The server log at start names any stored log level this release raises, and any lockout value above the new range.

**4. Rollback**, if needed: `sudo bash runway-1.5.0.bin -y` puts 1.5.0 back, its protection files included. 1.5.0 reads
everything this release saves, with two differences. A single **IPv6 address** blocked by hand does not block under
1.5.0, which knows it only in its own long form: block its `/64` there instead. And 1.5.0 does not hold the superadmin's reset links back while a moved mail account waits for their
confirmation, and drops that mark when it next saves the platform settings: after rolling forward, check the account on
**Settings → Platform settings**.

### Security

- **Whoever may change platform settings can no longer take over an account through the mail server.** Password-reset
  links travel through the platform mail account, and `CONFIGURE_PLATFORM` alone could point it at any server, the
  application superadmin's links included. A change of the account (anything but its stored password or client secret)
  now needs `SET_CREDENTIALS` too when a token makes it, cancels the reset links already sent, and, unless the
  application superadmin makes it in person, holds back links for their own account until they confirm the new one on
  **Settings → Platform settings**. `--reset-superadmin-password` on the server stays the way back (Administration §8.3).
- **A site's password-reset links can no longer be moved with `MANAGE_SITE_HOSTS` alone.** Changing the site's base URL
  or, without one, its first host now needs `MANAGE_TENANCIES` as well; the other hosts stay delegable. The same goes for
  a restore that would take them from the backup, whose contents are its uploader's to write, and for choosing which site
  is the default: unless `runway.console.hosts` is set, the console's own reset links go there. The activity line now
  records the hosts and the base URL.
- **A suspended or deleted user stays so.** A change of a user made at the same moment (a password reset, a profile
  edit, a person's own Account page) saved the whole record as it had read it, and could undo the suspension or bring
  the deleted user back. Every change now applies to the record as it is stored at that moment.
- **A token changes a role only while everyone who holds it is within its reach.** It could take a permission from users
  it may not change directly, by taking it from their role. This covers adding and taking permissions, inheritance and
  deleting a role, on the platform and on a site.
- **A role name that does not exist takes no permission** (`422 permissions.invalid`), and a new role starts with none,
  whatever the grants file holds under its name.
- **Site ids go only to who may list sites.** The platform dashboard, the console's home, the embed hosts and the health
  report named sites to callers without `VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`; they now get the number.
- **Blocks of IPv6 addresses work.** A single IPv6 address blocked in its usual short form (`2001:db8::7`) never matched
  a request. Every address is now compared in one form: in blocks, the allowlist, the rate limiter and the login
  lockout, and in `blocklist.yml` as it is read.
- **Without `MANAGE_PROTECTION`, IPv6 ranges are bounded by the space in use:** at most a `/32` each and a `/24`
  together. Before, about 120 ranges could shut out every IPv6 visitor. And ranges added while a wider temporary one is in
  force count towards the limit. Wider ranges already set stay in force.
- **A content widget's stored secret is removed when a setting it is bound to changes** (`secretBoundTo`, such as the
  server it is sent to) and no new value is entered, as for a plugin's own settings. Before, who could change the widget
  without knowing the secret could have it sent elsewhere. The console and the API's `dropped` name it.
- **A secret the server itself sets keeps its destination.** A plugin setting that a secret is bound to (`secretBoundTo`,
  such as the server a password is sent to) can no longer be changed on the console or through the API while the secret
  comes from `application.yml`, an environment variable or the command line (`409 settings.secret-on-server`), unless a
  new value for a secret in `application.yml` comes with it. Before, who could edit the settings without knowing the
  secret could have it sent elsewhere.
- **Secrets in admin API bodies never reach the log.** With `org.springframework.web` at `DEBUG` or `TRACE`, a settings
  change was logged with its passwords and keys.
- **The log no longer quotes lines of a malformed settings file**, which could hold a password. It names the file, the
  problem and the line number.
- **A transfer copy of a site leaves out a plugin settings file it cannot read**, and lists it among what it omitted. It
  was copied as it was, secrets included.
- **An uploaded backup cannot write into the server log.** Its search-engines value was logged as it came, line breaks
  and length included.

### Changed

- **An IPv6 client counts as its `/64`** for the rate limit, automatic blocks and the login lockout: one customer has at
  least that many addresses. Unblocking an IPv6 address that has no block of its own lifts its `/64`'s automatic block.
- **Lockout values have a range:** 3 to 100 attempts, a window of 10 to 86,400 seconds, a lockout of 1 to 86,400 seconds.
  A higher value stored before works as the maximum; a lower one keeps working until it is changed.
- **Platform protection settings and manual blocks reach every node of a cluster** within seconds, and a hand edit of
  `protection-app.yml` or `blocklist.yml` applies without a restart. A change starts from what is stored, so one node no
  longer writes its old copy over another's change.
- **Restart.** Once a restart is accepted, new jobs get `503 job.shutting-down` and queued site jobs no longer start:
  they end as `job.interrupted`. A stop no longer runs the whole queue first.
- **`Idempotency-Key`:** a token holds at most 50,000 of them (`429 idempotency.too-many-keys`), a call refused for lack
  of permission does not use one up, and a refusal about the upload itself (not found, not complete, wrong kind) is
  never kept, for a site template import as well.
- **Disabling a plugin asks first**, naming the plugins it would block, as uninstalling does. The API's descriptions
  say to read `requiredBy` before either.
- **Restore forms preselect *Keep this site's setting*** for search engines when the site is hidden, and a restore that
  makes a hidden site visible again says so.
- **List settings refuse control characters** in their items, as one-line settings do, and
  `GET /app/kernel-settings?screen=` refuses a screen that does not exist.

### Fixed

Sites, restores and users:
- **One unreadable `site.yml` no longer takes every site down.** A record that is YAML but not a site (a misspelt
  status, no name) made every site and both consoles answer `500`, and the server refuse to start. Now only that site is
  out: the Sites screen, the health report (`DEGRADED`) and the log name it, the API answers `503 site.unreadable` for
  it, and it comes back by itself once the file is repaired or the site restored. It can also be deleted.
- **A restore refuses a backup whose `site.yml` is not a site record**, in the dry run too, and changes nothing. It used
  to put it in place and report success.
- **What a restore keeps is the site's state when the files are swapped**, not when the restore began: a site hidden,
  suspended, given other hosts or deleted while a large backup was unpacked keeps that. The kept values are part of the
  swap, so the site is never served with the backup's in between.
- **A change of one field of a site through the API** no longer writes back the name and languages it had read before.
- **The console says so when a file cannot be written** (users, plugins) instead of showing an error page.
- App users no longer offers what is always refused: the superadmin's password and recovery email, and deleting
  yourself.
- `--reset-superadmin-password` says that what is typed shows when it reads the password without a terminal.

Plugins and settings:
- **A stored value that a newer check refuses no longer blocks other changes on its screen**, in the console or through
  the API: it stays in force until it is changed. (1.5.0's notes said its screen refuses to save.)
- **A settings change through the API touches only the keys it names.** `null` returns a switch that is on by default to
  on; a widget's list setting is no longer damaged by a change of another key; and an app-level plugin change no longer
  stores the defaults of the other keys over `application.yml`.
- **Dry runs refuse what the call itself refuses** for plugin, site plugin and widget settings, adopting a kernel setting
  and the mail test; `dropped` lists the secrets a change would remove.
- **An upgrade keeps a plugin enabled or disabled as it was**, whatever its package says.
- **A plugin's platform settings that the server sets itself** (`application.yml`, an environment variable) are shown with
  the value in force and where it comes from, on the console and in the API (`source`, `overridden`). They no longer stay
  in `pendingRestart` after a restart, and saving the form does not write over them.
- **Plugin changes run one at a time and put folders in place whole**, from the console and the API alike; a change
  that fails or is cut short by a stop leaves a whole version of the plugin, and an `<id>.installing` folder an earlier
  release left behind is cleaned up. While an install through the API is queued or running, other changes of
  that plugin, an upload on the console included, are refused (`409 plugin.install-pending`).
- **An uninstalled plugin that still runs** reads `present: false, enabled: false`, and uninstalling it again answers
  `200` and changes nothing.
- **Retry clears the quarantine of a disabled plugin too**, and installing the same build again no longer clears it.

Admin API:
- **A bad or unfinished upload answers `404`, `409` or `400` without an `Idempotency-Key` too**; plugin install, restore
  and create-from-backup answered `500`.
- **Pages of the activity log and of bandwidth no longer skip or repeat entries** while either changes. Bandwidth is
  listed by site id.
- **The description says more of what a call can answer:** `401`, `403` and `429` on every operation, `503` on the ones
  that start a job, and the codes of the users, permissions, plugins, restores and protection operations. Two codes that
  never occur are gone.

Protection and logs:
- **A change of login protection no longer erases a CAPTCHA secret the server cannot decrypt** (its key missing or
  changed). Such a CAPTCHA counts as not configured, so it locks nobody out, and it can be switched off.
- **Saving login protection repairs a malformed file**, and keeps what it held beside it as `….malformed-<time>`. A file
  the server cannot read is never written over, and is read again within seconds once it can be. A setting left out of a
  hand-written file has its documented default; before, the honeypot was off and the reCAPTCHA v3 threshold `0`.
- **A manual block that cannot be stored says so** (`unsaved` in the API, a message on the DoS screen): it applies on
  that server and is stored as soon as that works.
- **A trusted proxy or a token's address range on link-local IPv6** (`fe80::/10`) now matches.
- **At most 10,000 automatic blocks are in force**, the DoS screen shows them by page and says when an address was not
  blocked, and a timed range ends when its time is up.
- **A stored log level that would silence the access or protection log** is raised at start, with a warning, and shown.
- **Every action in the activity and audit logs has a label** in English and Spanish.
- **The installer leaves a file system mounted below the data folder as it is** when it closes the folder to other
  accounts.

## [1.5.0] — 2026-12-23

_A minor release that completes the admin API's coverage of the platform console: platform settings, kernel
settings, embed hosts, log levels, the activity log and bandwidth, platform users, roles and permissions, plugins and
their settings, each site's plugin and widget settings, and (while the protection module runs) login protection and
the blocklist, all through `/__api/v1`. A site can be hidden from search engines, and restores and new sites from a
backup choose what becomes of that setting. A lost superadmin password can be reset on the server. The plugin
contract is unchanged (SPI `1.2.0`): every plugin that runs on 1.4.1 loads unchanged._

**Admin API:** additive. New groups: Platform settings, Kernel settings, Embed hosts, Log levels, Platform activity,
Platform users, Platform roles and permissions, Plugins, Site plugins and widgets, Site search engines, and (served by
the protection module) Protection; `POST /__api/v1/app/restart` joins System. New fields: `searchEngines` on a site,
on a site's dashboard and on `PATCH /__api/v1/app/sites/{siteId}`; `hiddenFromSearchEngines` on the platform
dashboard; `searchEngines` in the body and report of a restore and of a create from a backup. The description's
corrections are under Fixed; the wire format of `1.4.0`'s operations is unchanged.

### Upgrading — read this first

**From `1.4.1`: a kernel upgrade, no flag.** From `1.4.0` or earlier, read `1.4.1`'s *Upgrading* first, then install
this release directly. Paths are the installer defaults (`/opt/runway`, `/opt/runway-data`).

**Nothing to change by hand.** Every addition is off or empty until used: no site is hidden from search engines, and
no setting moves. Three things behave differently from the first start:
- **The pinned superadmin's password and recovery email** change only on its own **Account** page (or through a
  recovery link); *Reset password* for it on **Platform users** is refused, whoever asks. If you relied on another
  administrator resetting it, give it a recovery email now; a lost one is reset on the server with
  `--reset-superadmin-password` (**Administration §9**).
- **A value saved before that the new checks refuse** (a `;` in a CSP source list, a line break in a one-line
  setting) stays in force, but its screen refuses to save until it is corrected.
- **Programs restoring a production backup onto a hidden copy** must send `"searchEngines": "keep"`: the default,
  `from-backup`, takes the archive's setting, so a staging copy restored from production becomes visible.

**1. Back up.** Take each site's backup (**Backups**) and copy `/opt/runway-data/external/` somewhere **outside**
`external/plugins/`.

**2. Upgrade the kernel:**

```bash
chmod +x runway-1.5.0.bin
sudo ./runway-1.5.0.bin -y
```

The essential plugin moves with the kernel to `1.5.0` (new rules for its console screens and its admin API, and two
changed message files), so the installer refreshes it; expect these lines, once:

```
refreshing bundled plugin 'protection' from this release (it moves with the kernel; files you edited are backed up)
plugin 'protection': plugin.yml replaced (the previous one kept as plugin.yml.bak, for a rollback)
plugin 'protection': runway-plugin-protection.jar replaced (the previous one kept as runway-plugin-protection.jar.bak, for a rollback)
plugin 'protection': i18n/messages.properties updated (unchanged since it was installed — no backup needed)
plugin 'protection': i18n/messages_es.properties updated (unchanged since it was installed — no backup needed)
keeping the bundled plugins in the release: /opt/runway-1.5.0/seed/ (the repair copy — Administration §12)
```

A message file you edited is backed up and named instead of *updated*.

**3. Check.**
- **About Runway** shows `1.5.0`.
- On **Plugins**, every row is *Loaded* and none *Blocked*; protection shows `1.5.0`.
- The console home shows no **Hidden from search engines** card (no site is hidden yet).
- With an API token: `GET /__api/v1/app/about` answers `1.5.0`, and `GET /__api/v1/app/openapi.json` lists the new
  groups (Platform settings, Plugins, Protection, …).

**4. Rollback**, if needed: `sudo bash runway-1.4.1.bin -y` puts 1.4.1 back, its protection files included. 1.4.1
reads everything this release saves, ignoring what it does not know: **a site hidden from search engines is served
as visible again** under 1.4.1, and the new log-level and block limits no longer apply.

### Added

- **Admin API: restart.** `POST /__api/v1/app/restart` restarts the node that serves the call, to apply plugin
  changes and pending kernel settings, as the console's restart button does. It is a job on the platform lane, so
  running site jobs finish first; the job ends as soon as the restart is asked for, and a client polls
  `GET /__api/v1/app/about` until `startedAt` changes. It needs the `RESTART` capability, is written to the platform
  activity log as `platform.restart` like the console's, and takes `dryRun=true` and an `Idempotency-Key`.
- **Admin API: platform settings.** Everything on the console's Platform settings, Server settings and their policy
  cards, Embed hosts, Log levels and Activity → Logs, and the platform Bandwidth screen:
  - `GET`/`PATCH /__api/v1/app/settings` (default site, password strength, node name, compression, platform mail) and
    `POST …/settings/test-email`. Secrets are never returned, only whether one is set; a stored mail secret follows
    its server, as on the console, and a dropped one is listed in `cleared`. A compression switch the server itself
    sets is refused (`settings.locked-by-host`).
  - `GET`/`PATCH /__api/v1/app/kernel-settings` by full property name, one atomic change checked in full first, and
    `POST …/kernel-settings/{key}/adopt`. Every key comes with its type, default, range, English label and help,
    current value, where the server sets it, and whether it waits for a restart.
  - `GET /__api/v1/app/embed-hosts`, `PUT`/`DELETE …/embed-hosts/{id}`; `GET /__api/v1/app/log-levels`,
    `PUT …/log-levels/{logger}`.
  - `GET /__api/v1/app/activity` (filters and pages) and `…/activity.csv`; `GET /__api/v1/app/bandwidth`.

  Reads need `READ_SETTINGS` or `CONFIGURE_PLATFORM` (the activity log `VIEW_AUDIT`, bandwidth `VIEW_BANDWIDTH`);
  changes need `CONFIGURE_PLATFORM`. Every change takes `dryRun=true` and writes the same activity line as the
  console.
- **Admin API: platform users, roles and permissions.** `GET`/`POST /__api/v1/app/users`, `GET`/`PATCH`/`DELETE
  …/users/{id}`, `POST …/users/{id}/suspend|resume|reset-password`; `GET /__api/v1/app/permissions`, `PUT`/`DELETE
  …/users/{userId}/roles/{role}` and `…/users/{userId}/permissions/{key}`, `POST /__api/v1/app/roles`, `DELETE
  …/roles/{role}`, `PUT`/`DELETE …/roles/{role}/permissions/{key}` and `…/roles/{role}/inherits/{parent}`. Everything
  needs the `MANAGE_APP_USERS` capability; creating a user, setting a password and changing a recovery address also
  need `SET_CREDENTIALS`. A token reaches only users who hold nothing it does not hold, never the pinned superadmin,
  and hands out a tier, role or permission only when it holds every key involved. The pinned superadmin is never
  deleted, suspended or re-tiered, and the tiers are `SYSTEMADMIN` and `SYSTEMOPERATOR` only. The console's App users
  screen now goes through the same operations, so its activity lines and refusals are the API's.
- **Admin API: plugins, plugin settings and widgets.** `GET /__api/v1/app/plugins` (any platform token) and
  `…/plugins/{id}`; `POST /__api/v1/app/plugins` installs or upgrades from a `plugin` upload as a platform-lane job,
  with a dry run that checks the archive as an install does; `POST …/plugins/{id}/enable|disable|retry` and `DELETE
  …/plugins/{id}`, all needing `MANAGE_PLUGINS` and applying after the next restart. `GET`/`PATCH
  …/plugins/{id}/settings` for app-level settings (the plugin's `<id>|settings` permission, else
  `CONFIGURE_PLATFORM`; reading also `READ_SETTINGS`). For a site: `GET`/`PATCH
  /__api/v1/sites/{siteId}/plugins/{pluginId}/settings` (the plugin's `<id>|settings`, else the site's administrator
  power, which a token carries as `MANAGE_ROLES`; reading also `READ_SITE_SETTINGS`), `GET …/widgets` and
  `GET`/`PATCH …/widgets/{type}/{instance}` (`CONFIGURE_SITE`; reading also `READ_SITE_SETTINGS`). Settings changes
  name only the keys they set; a secret is never returned and a dropped bound secret is listed.
- **Admin API: protection.** Served by the protection module: `GET`/`PATCH /__api/v1/app/protection` (the operator
  sign-in's honeypot, per-IP lockout and CAPTCHA), `GET /__api/v1/app/protection/blocks` (offenders, blocks in force,
  recently ended), `POST …/protection/blocks` and `DELETE …/protection/blocks?ip=…`, needing `protection|settings` or
  `MANAGE_PROTECTION` (reading also `READ_SETTINGS`); `GET`/`PATCH /__api/v1/sites/{siteId}/protection` (honeypot
  and CAPTCHA; `CONFIGURE_SITE`, reading also `READ_SITE_SETTINGS`). The CAPTCHA secret is never returned. Changes
  are written as `protection.settings-changed`, `protection.ip-blocked` and `protection.ip-unblocked`, from the API
  and from the console alike (see Changed). This group is served by the protection module, so it is in the
  description the API serves while the module runs, not in the shipped `docs/api/openapi.json`.
- **Hide a site from search engines.** A new per-site setting, `searchEngines: hidden` in `site.yml` (absent is
  `visible`, so every existing site keeps being indexed). A hidden site sends its responses with
  `X-Robots-Tag: noindex, nofollow` (set over any value a page, a file or a plugin route sets, error and maintenance
  pages included; the administration manual lists the few answers without it), answers `/robots.txt` with
  `User-agent: *` / `Disallow: /` ahead of the discoverability plugin, and answers `404` for `/sitemap*.xml`,
  `/llms.txt` and `/indexnow-key.txt`. It is meant for staging and development copies of a public site. It asks search
  engines not to index the site and does not restrict access; a page already indexed can stay listed for a while (see
  the administration manual). It is set on the site console's Site config (`Configure site`), on the platform's Sites
  → Edit, and through the API (`searchEngines` on `PATCH /__api/v1/app/sites/{siteId}`;
  `GET /__api/v1/sites/{siteId}/search-engines` for any token of the site, `PUT` with `CONFIGURE_SITE`). A hidden site
  shows a badge in its console's top bar and in the platform's Sites list, and a card on both consoles' home pages;
  the API's dashboards carry it too (`hiddenFromSearchEngines` on the platform's, `searchEngines` on a site's).
  Changes are written as `site.search-engines-changed`.
- **Restores choose what happens to the search-engines setting.** Every restore (both consoles and the API) takes
  `searchEngines`: `from-backup` (the default: as the archive records it, `visible` for an archive taken before 1.5.0)
  or `keep` (the site's setting stays, whatever the archive says). Use `keep` when copying a site between servers,
  such as a production backup restored onto a hidden staging copy. The restore report, dry run included, has a
  `searchEngines` part with the archive's value and the outcome. A site created from a backup starts as the archive
  records it, unless the create asks for `hidden` (`searchEngines: "from-backup" | "hidden"` in the API body, a
  *Search engines* choice on the console's form): then it starts hidden whatever the archive says, so a staging copy
  of a public site is never indexable, not even for a moment.

- **Reset a lost superadmin password on the server.** `java -jar bin/runway-app-<version>-exec.jar
  --reset-superadmin-password`, run from the installation folder as the service's user with Runway stopped, sets the
  application superadmin's password (asked twice, without echo, and hashed with the server's strength) and writes
  `appuser.password-reset` with actor `cli` to the activity log. It starts no server and deletes no log history, and
  it refuses while Runway answers on its port or its admin API listener, or when run as a user who does not own
  `app-users.yml`.

### Changed

- **Only the application superadmin changes its own password and recovery address.** A wildcard administrator could
  set them from Platform users (an API token never could). Now they change only on that account's Account screen,
  which asks for the current password, or through a recovery link; a lost password is reset on the server with
  `--reset-superadmin-password` (see Added).
- **Tighter limits on a few settings.** Log levels: `runway.access` can no longer be set quieter than `INFO` and
  `runway.protect` quieter than `WARN` (the levels they write at), directly or through a parent; the root logger can
  no longer be turned `OFF`; and at most 50 loggers keep a level of their own. A Content-Security-Policy
  source list may not contain `;`, and a one-line setting may not contain a line break. Platform mail goes to one
  recipient: a list or a group of addresses is refused. Turning TLS off on the mail account drops its stored password, as a
  change of server does. An uploaded plugin archive may unpack to at most eight times the per-entry cap and hold at
  most 10,000 entries.
- **Protection: the console and the API apply the same rules.** The console's protection screens now go through the
  same checks as the API, so a CAPTCHA score outside 0.0 to 1.0 or an unknown CAPTCHA mode is refused there too, and
  a save that changes nothing writes no activity line. A block is refused when, with the blocks in force, it would
  cover every address; a range wider than /8 (IPv4) or /16 (IPv6), or ranges that together would cover more than a
  sixteenth of an address family (sixteen /8s of IPv4), need `MANAGE_PROTECTION`; at most 10,000 manual blocks
  (1,000 of them ranges) can be in force (the rate limiter's automatic blocks do not count), and a reason is at most
  500 characters. The Spanish protection screens
  address the reader formally.
- **A platform settings change that changes nothing writes no activity line**, and `"compression": null` returns all
  three compression switches to the server's default.

- **Restore lines record the search-engines choice.** `site.restored` now reads `users=… routing=…
  searchEngines=from-backup|keep`, and `site.created-from-backup` ends with `searchEngines=visible|hidden`, from both
  consoles and the API alike. The restore's log line also gives the outcome.

- **The protection screens write to the activity logs.** Saving the platform's login protection, blocking and
  unblocking an address on the DoS screen, and saving a site's protection wrote nothing before. They now write
  `protection.settings-changed` (naming the fields that changed, never their values), `protection.ip-blocked`
  (the address and how long) and `protection.ip-unblocked` to the platform's activity log, or to the site's audit
  log for a site, as the admin API does. Unblocking an address that was not blocked writes nothing.
- **Saving a widget instance's settings is now written to the site's audit log** as `widget.settings-changed`, from
  the console as from the API; it wrote nothing before.
- **Kernel settings changes name their keys in the activity log.** `platform.kernel-settings-changed` now reads
  `server: runway.csp.mode, …` (the screen, then the keys that changed) instead of the screen alone, for console saves
  as well. A save that changed nothing still writes the screen alone.
- **The installer says when it closes the data folder.** The permission step added in `1.4.1` ran silently; it now
  prints `closing the data dir to other accounts: /opt/runway-data (0750, nothing for others below it)`.

### Fixed

- **A cluster node sees another node's change to a site at once.** A node kept its own copy of each site's record and
  never dropped it on a change made on another node, so suspending a site, hiding it from search engines or changing
  its hosts took effect on the other nodes only after they restarted. Each node now drops it on every site event,
  the ones relayed from other nodes included.
- **Two edits of one site at the same moment no longer undo each other.** A rename and a suspension (or a change of
  hosts, maintenance, or the editorial level) made together each wrote the other's field back as it was before; now
  they apply one after the other.
- **Admin API: a retried restore or create from a backup repeats its first answer.** Retried with the same
  `Idempotency-Key` once its job had ended, it answered `404 upload.not-found`, because the job deletes the upload.
- **Admin API: a dry run of a permissions change refuses what the change would refuse** (an unknown role, a taken or
  malformed role name, an inheritance cycle) instead of answering success, on a site as on the platform.
- **Nobody deletes their own platform account.** Suspending it was already refused; deleting it is now refused too,
  so an administrator cannot lock the platform out of their own account by mistake.

- **The API description shows the right shape everywhere.** In `docs/api/openapi.json` (and the copy the API serves),
  every paged list said its items were site users, five different create calls (sites, a site from a backup, site
  templates, site superadmins, site users) shared the site user's request body, and the two profile changes (a site
  superadmin's and a site user's) shared one schema. Twenty-two answers declared no type at all. The calls themselves
  always behaved as documented elsewhere; only the description was wrong, so a client generated from it got the wrong
  types. Each type now has its own schema (paged lists are `ApiPageSiteView`, `ApiPageAppUserView` and so on; the
  create bodies are `SiteCreateBody`, `AppUserCreateBody` and so on), every success answer that is not a file names
  its type, and a build test refuses both mistakes from now on. Schema names are not
  part of the API's contract (`docs/API-STABILITY.md`), but a generated client's type names change.
- **The DoS screen refuses a block that would hurt.** Block an address accepted any text and any range, so a typo such
  as `0.0.0.0/0` blocked every visitor not on the allowlist. It now refuses a malformed address and a range covering
  every address, as the admin API does.
- **Let's Encrypt issuance through the built-in HTTP listener works as documented.** The administration manual says
  to point the ACME client's webroot mode (`certbot --webroot -w <dir>`, `acme.sh --webroot <dir>`) at
  `runway.tls.redirect-http.acme-challenges-dir`. Those clients write the token to
  `<dir>/.well-known/acme-challenge/<token>`, but Runway looked only for `<dir>/<token>`, so the challenge answered
  `404` and no certificate was issued. Runway now looks in both places, the flat one first, so a set-up that writes
  tokens straight into the folder keeps working. The same checks apply to both: token shape, no symbolic links
  (neither the file nor the two folders), regular files only, 64 KiB at most. This only concerns a server that
  terminates TLS itself with `runway.tls.redirect-http.enabled: true`; behind a reverse proxy nothing changes.

## [1.4.1] — 2026-12-18

_A patch release: Runway's data folder is closed to other local accounts. Until now the service ran with the system's
default file mode, so every account on the server could copy the site backups, which carry each site's users file
(password hashes, recovery emails), and read the logs. The plugin contract is unchanged (SPI `1.2.0`)._

**Admin API:** unchanged.

### Upgrading — read this first

**From `1.4.0`: a kernel upgrade, no flag.** From `1.3.0` or earlier, read `1.4.0`'s *Upgrading* first, then install
this release directly. Paths are the installer defaults (`/opt/runway`, `/opt/runway-data`).

**Other accounts lose read access to `/opt/runway-data`.** The installer makes the folder `0750` and removes every
permission for others below it; from now on Runway creates files `0640` and folders `0750`, the off-host backup
mirror (`runway.backups.offsite-dir`) included. The service account, its group (`runway`) and root are unaffected,
and so is everything served over HTTP. Commands you run on these files now need `sudo`. If something on the server
reads them **as another user** (a log shipper, a monitoring agent, a job syncing the off-host mirror elsewhere), give
that user read access before upgrading, or it starts getting "Permission denied": for logs,
`sudo setfacl -m u:<user>:x /opt/runway-data` and `sudo setfacl -R -m u:<user>:rX -m d:u:<user>:rX /opt/runway-data/logs`;
for the mirror, the same `setfacl -R` on that folder. Adding the user to the `runway` group also works, but it then
reads every backup too. If `lsof` is installed, `sudo lsof +D /opt/runway-data 2>/dev/null | awk 'NR>1{print $3}' | sort -u`
lists the users holding files there open now (expect only `runway`).

**1. Back up.** Take each site's backup (**Backups**) and copy `/opt/runway-data/external/` somewhere **outside**
`external/plugins/`.

**2. Upgrade the kernel:**

```bash
chmod +x runway-1.4.1.bin
sudo ./runway-1.4.1.bin -y
```

The essential plugin moves with the kernel to `1.4.1` (its descriptor changes in version only, and its jar is
rebuilt), so the installer refreshes it; expect these lines, once:

```
refreshing bundled plugin 'protection' from this release (it moves with the kernel; files you edited are backed up)
plugin 'protection': plugin.yml replaced (the previous one kept as plugin.yml.bak, for a rollback)
plugin 'protection': runway-plugin-protection.jar replaced (the previous one kept as runway-plugin-protection.jar.bak, for a rollback)
keeping the bundled plugins in the release: /opt/runway-1.4.1/seed/ (the repair copy — Administration §12)
```

**3. Check.**
- **About Runway** shows `1.4.1`.
- On **Plugins**, every row is *Loaded* and none *Blocked*; protection shows `1.4.1`.
- `stat -c '%a %U:%G' /opt/runway-data` prints `750 runway:runway`, and
  `sudo find /opt/runway-data -perm -o=r -not -type l | head` prints nothing.
- `systemctl show runway -p UMask` prints `UMask=0027`.
- The start-up log no longer carries springdoc's `... endpoint is enabled by default` WARN.

**4. Rollback**, if needed: `sudo bash runway-1.4.0.bin -y` puts 1.4.0 back, its protection files included. Nothing
this release saves is read differently by 1.4.0. The folder stays `0750` (1.4.0's installer does not open it again),
but 1.4.0 creates new files readable by others below it again.

### Security

- **The data folder is no longer readable by other local accounts.** The service ran with the system's default file
  mode creation mask and the installer created `/opt/runway-data` `0755`. The stores (users files, settings, pages)
  were already written owner-only, but backups, their off-host copies, logs and the files a restore lays down were
  `0644`: any account on the server could copy every backup, with each site's users file inside it (password hashes,
  recovery email addresses) and its plugin settings, and read the logs. The unit now sets `UMask=0027` and the launcher
  `umask 027`, so new files are `0640` and new folders `0750`; the installer makes the data folder `0750` and removes
  every permission for others below it, on a first install and on every upgrade.

### Fixed

- **No springdoc WARN at start.** springdoc logged `SpringDoc /__api/v1/app/openapi.json endpoint is enabled by
  default. To disable it in production, …` on every start since `1.4.0`. The description is meant to be served (to
  platform tokens only), so `springdoc.api-docs.enabled` is now set explicitly and the line is gone. Do not set it to
  `false`: that removes the API's description.

## [1.4.0] — 2026-12-17

_A minor release that adds the admin API: programs can manage the server's state, sites, site superadmins, site
templates, backups, and each site's users, roles and permissions through `/__api/v1`, under tokens people issue in
the console. Restore gains explicit choices for accounts and hosts, a dry run, and refuses another site's backup. The
plugin contract is unchanged (SPI `1.2.0`): every plugin that runs on 1.3.0 loads unchanged._

**Admin API:** `v1` is new in this release: the System, Sites, Site superadmins, Site templates, Backups, Site users,
and Site roles and permissions groups. Its compatibility rules are in `docs/API-STABILITY.md`; its description is
`docs/api/openapi.json`.

### Upgrading — read this first

**From `1.3.0`: a kernel upgrade, no flag.** From `1.2.0` or earlier, read the *Upgrading* sections of the releases
in between first, then install this release directly. Paths are the installer defaults (`/opt/runway`,
`/opt/runway-data`).

**A second port opens: `127.0.0.1:8091`.** The admin API listens on its own loopback port. Nothing outside the server
can reach it and no firewall change is needed. If that port is already taken on the server (another service, or a
second Runway on the same machine), Runway does not start: before upgrading, give each instance its own port with
`runway.api.listen: "127.0.0.1:<port>"` in `/opt/runway-data/external/application.yml`, or turn the API off with
`runway.api.listen: "off"`. Check with `ss -ltn 'sport = :8091'`, which must print nothing but its header.

**Restore asks two questions now.** The restore forms ask what becomes of the site's accounts and, on the platform
console, whose hosts the site keeps. Each is preselected to what restore did before: replace the accounts and, on
the platform console, use the backup's hosts. Choose *Keep this site's hosts* for a backup taken on another server. A
restore of another site's backup, a transfer copy included, is refused; use *Create a site from a backup* for that.

**Programs share the server's rate-limit bucket.** API calls come from `127.0.0.1`, like a reverse proxy on the same
server that sends no `X-Forwarded-For`. Before giving a program a token, exempt the proxy's health check as
Administration §12 shows, so a program's burst cannot make the health check fail.

**1. Back up.** Take each site's backup (**Backups**) and copy `/opt/runway-data/external/` somewhere **outside**
`external/plugins/`.

**2. Upgrade the kernel:**

```bash
chmod +x runway-1.4.0.bin
sudo ./runway-1.4.0.bin -y
```

The essential plugin moves with the kernel to `1.4.0` (its descriptor changes in version only, and its jar is
rebuilt), so the installer refreshes it; expect these lines, once:

```
refreshing bundled plugin 'protection' from this release (it moves with the kernel; files you edited are backed up)
plugin 'protection': plugin.yml replaced (the previous one kept as plugin.yml.bak, for a rollback)
plugin 'protection': runway-plugin-protection.jar replaced (the previous one kept as runway-plugin-protection.jar.bak, for a rollback)
keeping the bundled plugins in the release: /opt/runway-1.4.0/seed/ (the repair copy — Administration §12)
```

**3. Check.**
- **About Runway** shows `1.4.0`.
- On **Plugins**, every row is *Loaded* and none *Blocked*; protection shows `1.4.0`.
- **Settings → API tokens** opens, on the platform console and on a site's console.
- On the server, `curl -s http://127.0.0.1:8091/__api/v1/app/about` answers `401` with a JSON problem document
  (`"code":"auth.required"`): the listener is up and wants a token.

**4. Rollback**, if needed: `sudo bash runway-1.3.0.bin -y` puts 1.3.0 back, its protection files included. 1.3.0
does not open the API port and ignores the API's files (`external/api-tokens.yml`, `external/api-jobs/`,
`external/api-uploads/`, `external/api-idempotency/`, `external/api-token-usage/`, `external/site-incarnations.yml`);
it logs `ignoring settings key '…'` for each `runway.api.*` key set in the console and starts normally. Tokens issued
under 1.4.0 work again after upgrading later, so revoke the ones you no longer need before rolling back.

### Added

- **Admin API transport.** A second listener, bound to a loopback address only (`runway.api.listen`, default
  `127.0.0.1:8091`, or `off`), serves the admin API and nothing else; any other path on it answers `404`. A request
  counts as local only when it arrived on this listener, never because its client address looks local. A
  non-loopback or malformed value refuses to start.
- **The `/__api` prefix** is reserved for the kernel, like `/__app` and `/__admin`: no page or plugin route can use
  it. Its security chain is stateless and accepts only `Authorization: Bearer` tokens; cookies and sessions are
  ignored.
- **Problem documents.** Every admin API error is `application/problem+json` (RFC 9457) with a stable `code`, also
  before setup (`503 setup.incomplete`), at the edge (`429 rate-limited` with `Retry-After`, `403 blocked`), for
  unknown paths and for bodies over `runway.api.max-json-bytes` (`413 request.too-large`, a new setting under
  Settings → Server settings → Admin API).
- **API tokens.** Settings → API tokens, on the application console (platform tokens; the master and wildcard
  administrators) and on each site's console (that site's tokens; its superadmin and ADMIN-tier users). A token is
  `rwt_<id>_<secret>`, shown once; only the SHA-256 of its secret is stored, in `external/api-tokens.yml`, outside
  every site folder. A token holds only the permissions ticked at issue, never more than its issuer holds, and is
  re-checked against its issuer on every call: it is suspended when the issuer is suspended or deleted, changes
  password, or loses a permission on it, until someone reactivates it. Tokens expire (1 to 366 days), can be
  rotated and revoked, show their last use, and are revoked when their site is deleted; a site re-created under the
  same id never honours an older site's tokens. Without source ranges a token works only on the loopback listener;
  with them, also from those addresses over HTTPS. Issuing, rotating, reactivating and revoking are for people only.
  Only the person who issued a token can rotate it; anyone who manages tokens there can revoke it. A job a token
  queued checks the token and its issuer again when it starts. Every change is in the realm's audit log.
- **Capabilities.** The powers that were the master's or a wildcard administrator's alone are now named keys that a
  token can hold one by one: `RESTORE_SITES`, `CREATE_SITES`, `DOWNLOAD_FULL_BACKUPS`, `RESTART`, `SET_CREDENTIALS`
  beside the existing `MANAGE_*` platform keys, and `RESTORE_SITE`, `DOWNLOAD_FULL_BACKUP`, `MANAGE_ROLES`,
  `VIEW_SITE_LOGS`, `SET_SITE_CREDENTIALS` for a site. They cannot be granted to a role or a person. New grantable
  keys `READ_SETTINGS` and `READ_SITE_SETTINGS` are declared now (and in the *Read only* preset) for the redacted
  settings reads planned for `1.5.0`; no call in this release uses them.
- **`GET /__api/v1/app/token` and `GET /__api/v1/sites/{siteId}/token`** return the calling token's identity,
  permissions and expiry.
- **Jobs.** Long API operations answer `202` with a job (`GET …/jobs`, `GET …/jobs/{id}`) that reports its outcome
  as data. Jobs on one site run in order; jobs on different sites run side by side; whole-server work waits for
  running site jobs and holds new ones back. At shutdown running jobs finish; jobs cut by a crash are marked
  `job.interrupted` at the next start. Records are kept for 7 days.
- **`Idempotency-Key`** on the API's `POST`s (not the upload-session calls, which resume by their own id): the same
  key and request run once and replay the answer; the same key with another request is `409 idempotency.mismatch`.
  A password is not part of the comparison, so no digest of it is kept on disk.
- **Upload sessions** (`…/uploads`): files sent in chunks of up to 64 MiB, resumable, checked by size and SHA-256,
  owned by the token that opened them, kept apart from stored backups, and deleted after 24 hours unused. Each kind
  has its own cap under Settings → Server settings → Admin API (`runway.api.max-upload-bytes.*`), separate from the
  console's upload limits.
- **OpenAPI description**, generated by springdoc 3.0.3 from the annotated API controllers and served to platform
  tokens at `/__api/v1/app/openapi.json` and `/__api/v1/app/openapi.yaml` (a site token's client uses the shipped
  `docs/api/openapi.json`). No Swagger UI is shipped.
- **System calls.** `GET /__api/v1/app/about` (version, build, node, uptime, Java, each plugin's state, what a
  restart would apply), `GET /__api/v1/app/health` (storage, essential plugins, quarantined role stores and, with
  `VIEW_TENANCIES`, each site's health), `GET /__api/v1/app/dashboard` (the dashboard's counts and cards,
  `VIEW_APP_DASHBOARD`) and `POST /__api/v1/app/template-cache/clear` (`CONFIGURE_PLATFORM`, with `?dryRun=true`).
  The console's dashboard and its *Clear template cache* action now run through the same operations, which check
  the caller themselves. An action taken with a token is logged with the actor `api:<token-id>` and the token's
  name, issuer and client address.
- **Sites calls.** `GET/POST /__api/v1/app/sites`, `GET/PATCH/DELETE …/sites/{id}`, `PUT …/sites/{id}/hosts`,
  `POST …/sites/{id}/suspend|resume|disable-captcha`, `GET/PUT …/default-site`, `GET …/demos` and
  `POST …/sites/install-demo`, each with `?dryRun=true`. Creating a site or installing a demo needs `CREATE_SITES`
  and `SET_CREDENTIALS`; the lifecycle `MANAGE_TENANCIES`; hosts `MANAGE_SITE_HOSTS` (the default site's also
  `MANAGE_TENANCIES`); the default site `CONFIGURE_PLATFORM`. A `PATCH` changes only the fields it names, and refuses a
  field it does not take. The console's Sites screen runs through the same operations.
- **Site superadmin calls.** `GET/POST /__api/v1/app/site-superadmins`, `GET/PATCH/DELETE …/{id}` and
  `POST …/{id}/assign|unassign|enable|disable|reset-password`. Every change needs `MANAGE_TENANT_MASTERS`; creating
  one, assigning a site and setting a password also need `SET_CREDENTIALS`. A site never loses its last superadmin.
  An assignment or a password reset is now also written to the affected site's audit log, from the console as well.
- **Site template calls.** `GET/POST /__api/v1/app/site-templates`, `GET/PATCH/DELETE …/{id}`, `GET …/{id}/files`,
  `GET/PUT/DELETE …/{id}/files/{name}` (delete resets the file to the platform default), `POST …/{id}/reset`,
  `GET …/{id}/export` and `POST …/site-templates/import` (from an upload of kind `site-template`), all with
  `MANAGE_STYLES`. Saving or resetting a template file is now written to the activity log, from the console as well.
- **Backup calls.** For a platform token on any site (`/__api/v1/app/sites/{id}/…`) and a site token on its own
  (`/__api/v1/sites/{id}/…`): `GET/POST …/backups` (storing one is a job), `GET/DELETE …/backups/{name}` (the download
  takes `Range` and carries `ETag` and `Repr-Digest: sha-256`), `GET …/archive?purpose=full|transfer`, and
  `POST …/restore` (a job; `users` required, and `routing` on the platform; a stored backup's name or an upload's id),
  plus `POST /__api/v1/app/sites/from-backup` (a job; `users` replace, disable or none; any but `none` also needs
  `SET_CREDENTIALS`, since the archive's accounts arrive with its password hashes). Restores and creates take
  `?dryRun=true`, which reads the archive and answers with the report at once. A job's report lists the accounts
  (never hashes), the routing outcome and each plugin's data. Full archives need `DOWNLOAD_FULL_BACKUPS` or
  `DOWNLOAD_FULL_BACKUP`.
- **Site user calls.** For a site token on its own site: `GET/POST /__api/v1/sites/{id}/users`,
  `GET/PATCH/DELETE …/users/{userId}`, `POST …/users/{userId}/suspend|resume|reset-password`, and
  `GET /__api/v1/sites/{id}/dashboard`. Roles and permissions, all with `MANAGE_ROLES`: `GET …/permissions`,
  `PUT/DELETE …/users/{userId}/roles/{role}` and `…/users/{userId}/permissions/{key}`, `POST …/roles`,
  `DELETE …/roles/{role}`, `PUT/DELETE …/roles/{role}/permissions/{key}` and `…/roles/{role}/inherits/{parent}`.
  Creating a user, setting a password or changing a recovery address also needs `SET_SITE_CREDENTIALS`. A token
  acts only on users who hold nothing it does not hold (an administrator holds every key of the site, capabilities
  included), never on its issuer's password or recovery address, and hands out or takes away a tier, role or
  permission only when it holds every key involved. Every change is written to the site's audit log with the token's name.
- **The API describes itself.** Every operation, parameter and field carries a description in the OpenAPI 3.1
  document served at `GET /__api/v1/app/openapi.json` (and `…/openapi.yaml`); a copy ships as
  `docs/api/openapi.json`. `docs/api/console-coverage.yml` lists every console route with its API call, the release
  planned for it, or the reason it stays with people, and a test keeps both in step with the code.
  `docs/API-STABILITY.md` states what `/__api/v1/` promises its clients, and the Administration manual has a new
  chapter (§17) on the API and its tokens.

### Changed

- **Restore choices.** The application console's restore asks whether the site keeps its hosts or takes the backup's,
  and what becomes of its accounts: replaced by the backup's (as before), kept as they are, or brought in disabled.
  A site's own restore asks about accounts, and now also keeps the site's suspension and maintenance state.
  **Create a site from a backup** can bring the accounts, bring them disabled, or bring none. The activity line
  records the choices.
- **A restore refuses another site's backup** (its manifest or `site.yml` names a different site) before anything
  changes. Bring such a backup in with *Create a site from a backup*.
- **Audit lines for changes are written at once.** A site's audit line for a change made in the console or through
  the API (a user, a role, a superadmin, a backup, a token) is on disk before the action answers, instead of going
  through the queue a flood of traffic can fill. Access lines, refused sign-ins and refused token secrets keep the
  queue.
- **The site console's Users screen** runs on the same operation as the API. Creating a user now refuses an empty
  or blank password and checks the recovery address and the display name's length as an edit does, and a few
  refusals read differently (an invalid access tier, an unknown user).
- **Other new refusals in the console:** creating a site, installing a demo or creating a superadmin refuses a blank
  password; creating a site checks its name and languages the way editing one does.
- **Restore lines name the choices.** `site.restored` now ends with the choices made, for example
  `acme/backup-20261217-101500-001.zip users=replace routing=archive` in the platform's activity log (`acme (upload)
  …` for an uploaded file) and `backup-20261217-101500-001.zip users=replace routing=keep` in the site's audit log;
  `site.created-from-backup` ends with `users=…`. A change made through the API writes the same shapes.
- **A transfer copy is brought in with *Create a site from a backup*.** It keeps its own site's id, so a restore over
  a site with another id is now refused (it used to leave the target's record naming the other site).
- Principal ids starting with `api-` are reserved for API tokens; a user record with one is refused.
- The admin API names its site in the path (`/__api/v1/sites/{siteId}/…`), never through the Host header, and the
  suspended, maintenance, bandwidth and essential-plugin gates leave `/__api` to the API's own checks.

## [1.3.0] — 2026-12-08

_A minor release: every console upload has its own size limit (a backup to restore, a plugin, a site template), and
the size limits that were fixed in the code are now settings, with the same defaults. A plugin's settings page no
longer fails between the plugin's upload and the restart that loads it. The plugin contract is unchanged (SPI
`1.2.0`): every plugin that runs on 1.2.0 loads unchanged._

### Upgrading — read this first

**From `1.2.0`: a kernel upgrade, no flag.** From `1.1.2`, `1.1.1`, `1.1.0`, `1.0.1` or `1.0.0`, read the
*Upgrading* sections of the releases in between first, then install this release directly. Paths are the installer
defaults (`/opt/runway`, `/opt/runway-data`).

**Upload limits you already set keep working.** If you raised `spring.servlet.multipart.max-file-size` and
`max-request-size`, backups, plugins and site templates keep that limit: their new keys default to `0`, which follows
it. Every other new key defaults to the value that was fixed in the code before, so no limit changes on upgrade.

**The database plugin.** `database` 2.0.1, released with this version, adds a one-line hint under each connection
test on its settings page. It also runs on 1.2.0; install it whenever you like.

**1. Back up.** Take each site's backup (**Backups**) and copy `/opt/runway-data/external/` somewhere **outside**
`external/plugins/`.

**2. Upgrade the kernel:**

```bash
chmod +x runway-1.3.0.bin
sudo ./runway-1.3.0.bin -y
```

The essential plugin moves with the kernel to `1.3.0` (its descriptor changes in version only, and its jar is
rebuilt), so the installer refreshes it; expect these lines, once:

```
refreshing bundled plugin 'protection' from this release (it moves with the kernel; files you edited are backed up)
plugin 'protection': plugin.yml replaced (the previous one kept as plugin.yml.bak, for a rollback)
plugin 'protection': runway-plugin-protection.jar replaced (the previous one kept as runway-plugin-protection.jar.bak, for a rollback)
keeping the bundled plugins in the release: /opt/runway-1.3.0/seed/ (the repair copy — Administration §12)
```

**3. Check.**
- **About Runway** shows `1.3.0`.
- On **Plugins**, every row is *Loaded* and none *Blocked*; protection shows `1.3.0`.
- **Settings → Server settings**, *Request limits*, lists the new upload limits, each with its default.
- A site's **Static files** screen names the largest file it accepts (25 MB unless you changed it).

**4. Rollback**, if needed: `sudo bash runway-1.2.0.bin -y` puts 1.2.0 back, its protection files included. 1.2.0
does not read the new keys: it logs `ignoring settings key '…': not a console-managed kernel setting` for each one
set in the console and starts normally. A limit you set only through them falls back to the multipart limit (256 MB
unless you raised it) or to the old fixed value; to keep a larger backup limit after a rollback, set the two
multipart keys before it.

### Added

- **Every console upload has its own size limit**, on Settings → Server settings, *Request limits* (applies after a
  restart):
  - a backup to restore, or to create a site from (`runway.backups.max-upload-bytes`);
  - a plugin (`runway.plugins.max-upload-bytes`);
  - a site template (`runway.site-templates.max-upload-bytes`).

  Each defaults to `0`, which follows `spring.servlet.multipart.max-file-size` (256 MB), so a server that raised
  only the multipart keys keeps what it had. Runway now raises the multipart limits to the largest upload limit
  set, so one kind's key is enough on its own. An upload over its kind's limit is refused with the limit named.
  ADMINISTRATION §13 says what to check before restoring a backup over 256 MB.
- **Limits that were fixed in the code are now settings, with the same defaults:**

  | What | Key | Default |
  |---|---|---|
  | A file on a site's Static files screen | `runway.static-files.max-file-bytes` | 25 MiB |
  | A file on a site's Documents screen | `runway.documents.max-file-bytes` | 25 MiB |
  | An icon on a site's Icons screen | `runway.icons.max-file-bytes` | 256 KiB |
  | A file inside a site template being imported | `runway.site-templates.max-entry-bytes` | 8 MiB |
  | A form body from a signed-in user | `runway.http.max-form-content-bytes` | 16 MiB |
  | The fields in one form | `runway.http.max-form-keys` | 100000 |

  The Static files, Documents and Icons screens show the limit in force.

### Fixed

- **A plugin's settings page failed with an error (HTTP 500) between its upload and the restart that loads it**,
  when the plugin ships its own panel for that page (the database plugin's connection tests, for example). The page
  now shows the settings form and says that the plugin's panel appears once the plugin is running; the same applies
  to a disabled or blocked plugin, and to the per-site settings page.
- **The database setup steps (ADMINISTRATION §11.1) asked for the connection test before the first restart**, which
  is when the tests become available. The test now comes after the restart, and a new paragraph says how to test a
  later change before the restart that applies it.

## [1.2.0] — 2026-10-30

_A minor release: a site's audit journal records its backups (saved, downloaded, deleted, restored), a restore no
longer erases the site's logs, password settings are never filled in by the browser with your console login, and
the plugin contract gains one method (SPI `1.2.0`: `PluginSettings.savedApp`) that the database plugins 2.0.0 use for
their connection tests. Every plugin that runs on 1.1.2 loads unchanged._

### Upgrading — read this first

**From `1.1.2`: a kernel upgrade, no flag.** From `1.1.1`, `1.1.0`, `1.0.1` or `1.0.0`, read the *Upgrading*
sections of the releases in between first, then install this release directly. Paths are the installer defaults
(`/opt/runway`, `/opt/runway-data`).

**The database plugins.** `database`, `database-postgresql` and `database-mariadb` 1.0.0 keep running on this
release unchanged. Their 2.0.0, released with it, needs it: the server's settings move from the `database` plugin to
the provider plugin, and the connection tests move to the `database` plugin's settings page. Upgrade the kernel
first, then those three plugins together, and move the settings **before** saving the `database` plugin's settings
form (Administration §11.1, *Upgrading from database 1.x*; the plugins' own release notes).

**1. Back up.** Take each site's backup (**Backups**) and copy `/opt/runway-data/external/` somewhere **outside**
`external/plugins/`.

**2. Upgrade the kernel:**

```bash
chmod +x runway-1.2.0.bin
sudo ./runway-1.2.0.bin -y
```

The essential plugin moves with the kernel to `1.2.0` (its two settings pages mark the reCAPTCHA secret as a new
password), so the installer refreshes it; expect these lines, once (a template you edited is backed up instead, and
the line names the copy):

```
refreshing bundled plugin 'protection' from this release (it moves with the kernel; files you edited are backed up)
plugin 'protection': plugin.yml replaced (the previous one kept as plugin.yml.bak, for a rollback)
plugin 'protection': runway-plugin-protection.jar replaced (the previous one kept as runway-plugin-protection.jar.bak, for a rollback)
plugin 'protection': templates/admin-app.html updated (unchanged since it was installed — no backup needed)
plugin 'protection': templates/site-protection.html updated (unchanged since it was installed — no backup needed)
keeping the bundled plugins in the release: /opt/runway-1.2.0/seed/ (the repair copy — Administration §12)
```

**3. Check.**
- **About Runway** shows `1.2.0`.
- On **Plugins**, every row is *Loaded* and none *Blocked*; protection shows `1.2.0`.
- On a site's console, save a backup (**Backups**, *Save a backup on the server*): the site's **Logs** journal
  shows `backup.saved` with your name and the backup's.

**4. Rollback**, if needed: `sudo bash runway-1.1.2.bin -y` puts 1.1.2 back, its protection files included. Nothing
this release saves is read differently by 1.1.2. Put the database plugins back to 1.0.0 first if you moved them to
2.0.0 (with the server's settings back in `database.yml`): 2.0.0 needs SPI `1.2.0` and is refused by 1.1.2.

### Added

- **SPI 1.2.0: `PluginSettings.savedApp(key)`.** A plugin can read one of its own app-level settings as it is saved
  now, before the restart that applies it (a secret in clear), so it can check a change first. The database plugins
  2.0.0 use it for their connection test. Existing plugins load unchanged: the method only adds to the contract. See
  `docs/SPI-STABILITY.md`.
- **The site's audit journal records backups.** On the site console, saving a backup on the server (`backup.saved`),
  downloading one (`backup.downloaded`: `full`, `transfer`, or `full` and a saved backup's name),
  deleting one (`backup.deleted`) and restoring the site (`site.restored`) are now journal lines, with who did it. A
  refused act writes nothing. On the application console, downloads join the platform's activity log, which already
  had saves, deletes and restores.
- **Journal labels for every recorded action.** User changes (`user.updated`, `user.suspended`, `user.resumed`) and
  static-file changes (`static.uploaded`, `static.folder-created`, `static.deleted`) were recorded but shown only by
  their key; they now have English and Spanish labels like the others.

### Fixed

- **A restore erased the site's logs.** A restore replaced the whole site folder, and a backup never carries logs
  or stats, so the access log and the audit journal started again from nothing (the bandwidth history file too,
  until its next periodic save rewrote it from memory). A restore now keeps both folders; if it is interrupted, or
  the logs cannot be carried over at once, the next restore of the site or the next start finishes it. Logs or
  stats inside an archive are ignored: no backup writes them.
- **A restore could lose the site it replaced.** If a log line was written in the instant between moving the site
  folder aside and moving the restored copy in, the site folder came back holding only logs: the restore failed, the
  rollback was skipped, and the next start deleted the previous copy. That folder is now set aside and the move
  retried, and a folder without a `site.yml` is never taken for the site.
- **A browser could fill a plugin's password setting with your own console login.** On a plugin's settings page, a
  text box followed by a password box looks like a login form, and browsers fill it in with the saved console
  username and password, ignoring `autocomplete="off"`. A save would then store your console password as the
  plugin's credential. Password settings (plugin and widget settings, the protection plugin's CAPTCHA secret, a
  master administrator's password reset) are now marked as new passwords, which browsers do not fill in.

## [1.1.2] — 2026-10-29

_A patch release: the access log now records every public request that gets past the protection edge, including the
ones a filter answers on its own: login attempts, refused form posts, a suspended or maintenance site, a slow body's
`408`, an oversized form's `413`, plugin routes such as `robots.txt` and the sitemap._

### Upgrading — read this first

**From `1.1.1`: a kernel upgrade, no flag.** From `1.1.0`, `1.0.1` or `1.0.0`, read `1.1.1`'s and `1.1.0`'s
*Upgrading* first, then install this release directly. Paths are the installer defaults (`/opt/runway`,
`/opt/runway-data`).

**Your access log will carry more lines.** Nothing is removed and the line format is unchanged, but requests that
used to leave no line now leave one: in the `runway.access` stream and in each site's own access log (its **Logs**
screen). Expect, among others, `POST /login -> 302` for a login attempt, `POST /login -> 403` for a form post refused
for its missing token, `-> 503` while a site is suspended, in maintenance or over its quota, `-> 408` for a refused
slow body, `-> 413` for a `PUT`/`PATCH`/`DELETE` form over `runway.endpoints.max-form-bytes`, and `GET /robots.txt`,
`GET /sitemap.xml` and other plugin routes. A tool that reads `runway.access` (a
log shipper, an alert on `4xx`/`5xx` counts, a ban list fed by failed logins) sees these from now on; check any
threshold that assumed they were absent; under a flood of login attempts that gets past the protection edge, the
`runway.access` stream now grows by one line per attempt, which a journal rate limit may also count. Each site's
**Insights** does not count the refusals (it counts only `GET` page views and `404`s), but it now sees plugin routes:
a page a plugin serves counts as a page view, and a plugin route answering `404` (a missing blog post, an icon the
site has not set) appears among the top 404s. Requests the protection edge turns away (`403`/`429`) still go to
`runway.protect` only, throttled, as before.

**1. Back up.** Take each site's backup (**Backups**) and copy `/opt/runway-data/external/` somewhere **outside**
`external/plugins/`.

**2. Upgrade the kernel:**

```bash
chmod +x runway-1.1.2.bin
sudo ./runway-1.1.2.bin -y
```

The essential plugin moves with the kernel to `1.1.2` (its descriptor changes in version only, and its jar is
rebuilt), so the installer refreshes it; expect these lines, once:

```
refreshing bundled plugin 'protection' from this release (it moves with the kernel; files you edited are backed up)
plugin 'protection': plugin.yml replaced (the previous one kept as plugin.yml.bak, for a rollback)
plugin 'protection': runway-plugin-protection.jar replaced (the previous one kept as runway-plugin-protection.jar.bak, for a rollback)
keeping the bundled plugins in the release: /opt/runway-1.1.2/seed/ (the repair copy — Administration §12)
```

**3. Check.**
- **About Runway** shows `1.1.2`.
- On **Plugins**, every row is *Loaded* and none *Blocked*; protection shows `1.1.2`.
- A login form posted without its token appears in the access log:
  `curl -s -o /dev/null -w '%{http_code}\n' -H 'Host: <a site host>' -d 'username=x&password=y' http://127.0.0.1:8080/login`
  answers `403`, and `journalctl -u runway --since '-5min' | grep 'runway.access' | grep -c 'POST /login -> 403'` is
  at least `1`.

**4. Rollback**, if needed: `sudo bash runway-1.1.1.bin -y` puts 1.1.1 back, its protection files included; those
requests then leave no access-log line again. Nothing this release saves is read differently by 1.1.1.

### Fixed

- **The access log records every public request past the protection edge.** It used to be written by the innermost
  filter, so any request answered by a filter further out left no line in either the platform log or the site's
  own: every attempt at a site's login page, successful or not (Spring Security answers it itself), a form post
  refused for its missing token, the `503` of a suspended, maintenance or over-quota site, a request body refused for
  arriving too slowly, a `PUT`/`PATCH`/`DELETE` form refused unread for its size, and every plugin route
  (`robots.txt`, the sitemap, `llms.txt`, a plugin's form). A password-guessing run against a site's login was
  invisible in its access log. The log is now written just inside the protection edge, from where it sees how each
  request was answered. A plugin page served by a route now also counts in **Insights** like any other page.
- **Audit lines are kept ahead of access lines when a site's log queue is full.** Both share one queue
  (`runway.logs.queue-capacity`); an eighth of it is now held for audit lines, so a flood that fills it drops access
  lines first and keeps the `login.failure` records of the very attack that filled it.

### Documentation

- OPERATIONS §3 (what the access log records, and since when), PLUGIN-DEVELOPMENT (which plugin filters' answers are
  logged), SITE-MANAGER-GUIDE §3 and §10 (login attempts and refusals on **Logs**; not counted by **Insights**).

## [1.1.1] — 2026-10-29

_A patch release: the slow-request-body limit 1.1.0 introduced now covers form posts and multipart uploads too, and
after a restore the Backups screen shows how the site is reached, for review._

### Upgrading — read this first

**From `1.1.0`: a kernel upgrade, no flag.** From `1.0.1` or `1.0.0`, read `1.1.0`'s *Upgrading* first (behind a
reverse proxy its step 1 matters), then install this release directly: `1.1.0` itself is not needed in between. Paths
are the installer defaults (`/opt/runway`, `/opt/runway-data`).

**1. Back up.** Take each site's backup (**Backups**) and copy `/opt/runway-data/external/` somewhere **outside**
`external/plugins/`.

**2. Upgrade the kernel:**

```bash
chmod +x runway-1.1.1.bin
sudo ./runway-1.1.1.bin -y
```

The essential plugin moves with the kernel to `1.1.1` (its descriptor changes in version only, and its jar is
rebuilt), so the installer refreshes it; expect these lines, once:

```
refreshing bundled plugin 'protection' from this release (it moves with the kernel; files you edited are backed up)
plugin 'protection': plugin.yml replaced (the previous one kept as plugin.yml.bak, for a rollback)
plugin 'protection': runway-plugin-protection.jar replaced (the previous one kept as runway-plugin-protection.jar.bak, for a rollback)
keeping the bundled plugins in the release: /opt/runway-1.1.1/seed/ (the repair copy — Administration §12)
```

**3. Check.**
- **About Runway** shows `1.1.1`.
- On **Plugins**, every row is *Loaded* and none *Blocked*; protection shows `1.1.1`.
- The start log says `request bodies slower than 4096 bytes/s are refused (runway.http.min-request-data-rate)`, with
  your value if you changed it.

**4. Rollback**, if needed: `sudo bash runway-1.1.0.bin -y` puts 1.1.0 back, its protection files included; slow form
posts are then held until the idle timeout again. Nothing this release saves is read differently by 1.1.0.

### Fixed

- **Slow request bodies are refused on every path, as 1.1.0 said they would be.** In 1.1.0
  `runway.http.min-request-data-rate` was enforced only where a body was read as a stream. Form posts — every login
  form, the console's forms, a plugin's form — and multipart uploads were read past it, so a client trickling one in
  still held a request thread until the 30-second idle timeout, as in 1.0.1. Runway now checks the rate on every read
  of a request body and answers `408 Request Timeout`: within about two seconds for a steady drip (measured: form and
  multipart posts at 20 bytes a second, on both login pages and a plugin's form route), and for a client that pauses
  between packets when its next packet arrives, within one idle timeout. Only time spent waiting for the client
  counts, and a body that has arrived complete is never refused, however late its last packet came. A proxy that
  buffers the whole request body before forwarding it kept such clients off Runway already, in 1.1.0 too.
- **Sending part of a body fast no longer buys a long drip.** 1.1.0 averaged over the whole body, so a client that
  sent most of a large one at full speed could then drip the rest for the body's size divided by the rate (16 MiB at
  4 KiB/s: over an hour). Bytes sent early now earn at most 30 seconds of waiting.
- **A request refused for a slow body is answered `408`.** Depending on how the code above handled the failed read,
  1.1.0 could answer it `400` (a form parser's "unable to parse") or an empty `200`.

### Changed

- **After a restore, the Backups screen shows how the site is reached.** On the application console, after a restore
  or after creating a site from a backup, the screen shows the site's hosts and base URL as they now are, with the
  same editor as **Sites → Edit hosts**: a restore made there brings back the hosts and base URL saved in the backup,
  which may not be how this installation reaches the site. On a site's own console the hosts are shown read-only: a
  restore made there keeps them. See `docs/ADMINISTRATION.md` §10.

### Documentation

- **Exempting a same-host proxy's health check from the rate limit** (`docs/ADMINISTRATION.md` §12.4): the proxy sends
  its check with a fixed `X-Forwarded-For` that no visitor can produce, and that one address is listed in protection's
  allowlist, so the check never shares a rate-limit bucket with a local crawl and loopback stays limited.

## [1.1.0] — 2026-10-29

_A minor release: plugins can keep their data in PostgreSQL or MariaDB through the new database plugins, platform
mail can sign in with OAuth2 (Microsoft 365), the client address is read from the right of `X-Forwarded-For`, slow
request bodies are refused, and password-reset links go only to an address an administrator set. The plugin contract
gains one method (SPI `1.1.0`); every plugin that runs on 1.0.1 loads unchanged._

### Upgrading — read this first

**From `1.0.1` or `1.0.0`: a kernel upgrade, no flag. Behind a reverse proxy, check it first (step 1).** Coming from
an older release: read each newer release's *Upgrading* first, oldest first. Paths are the installer defaults
(`/opt/runway`, `/opt/runway-data`).

**1. Behind a reverse proxy: before you upgrade.** This release reads the client address from the right of
`X-Forwarded-For` and no longer reads the `Forwarded` header (see *Security* and *Changed*). Without a proxy, when
visitors reach Runway directly, skip this step.

- **List every proxy of yours in `runway.proxy.trusted-cidrs`:** the reverse proxy and anything in front of it, such
  as a CDN, a load balancer or a second proxy (for a CDN, its published address ranges). Runway now walks
  `X-Forwarded-For` from the right and stops at the first address that is not listed. An outer hop that is missing
  from the list becomes every visitor's address, so all visitors share one set of login lockouts and rate limits.
  Until now the leftmost entry was used, so a missing outer hop went unnoticed.
- **A proxy that sends only `Forwarded`** must be set to send `X-Forwarded-For`, `X-Forwarded-Proto` and
  `X-Forwarded-Host` instead. Otherwise every visitor appears as the proxy, and the scheme and host as the proxy's
  connection.
- **Recommended for every release:** the proxy sets `X-Forwarded-Proto` and `X-Forwarded-Host` and deletes
  `X-Forwarded-Port`, `X-Forwarded-Prefix` and `X-Forwarded-Ssl`. `docs/ADMINISTRATION.md` §7 has the HAProxy and
  nginx lines.

**2. Password-reset links.** A reset link now points at a site's own address and, on the application console, at a
host listed in `runway.console.hosts` or else at the default site's address (see *Security*). A site's address is
its base URL, or else `https://` and its **first** host name, with no port:

- **A site served over plain `http` or on a port other than 443** must have its **base URL** set (**Sites → Edit
  hosts**), or its reset links point at `https://` and port 443. The same goes for the default site when
  `runway.console.hosts` is not set, for the console's links.
- Where there is no address, the login page no longer offers **Forgot your password?**: on a site with no host name,
  or whose first host is `localhost` (as the setup wizard leaves the default site) and that has no base URL; on the
  application console, when `runway.console.hosts` is not set and the default site has no such address. To keep it,
  set `runway.console.hosts`, or give the default site its public host name first, or a base URL.
- Without `runway.console.hosts`, the default site's address decides where the platform accounts' reset links go,
  so its hosts and base URL can now be edited only by the application master or a wildcard administrator, even where
  `MANAGE_SITE_HOSTS` is delegated, and a restore made from a site's own console keeps the site's hosts and base URL
  instead of the backup's.

See `docs/ADMINISTRATION.md` §8.3.

**3. Back up.** Take each site's backup (**Backups**) and copy `/opt/runway-data/external/` somewhere **outside**
`external/plugins/`.

**4. Upgrade the kernel:**

```bash
chmod +x runway-1.1.0.bin
sudo ./runway-1.1.0.bin -y
```

The essential plugin moves with the kernel to `1.1.0` (its descriptor changes in version only, and its jar is
rebuilt), so the installer refreshes it; expect these lines, once:

```
refreshing bundled plugin 'protection' from this release (it moves with the kernel; files you edited are backed up)
plugin 'protection': plugin.yml replaced (the previous one kept as plugin.yml.bak, for a rollback)
plugin 'protection': runway-plugin-protection.jar replaced (the previous one kept as runway-plugin-protection.jar.bak, for a rollback)
keeping the bundled plugins in the release: /opt/runway-1.1.0/seed/ (the repair copy — Administration §12)
```

**5. Check.**
- **About Runway** shows `1.1.0`.
- On **Plugins**, every row is *Loaded* and none *Blocked*; protection shows `1.1.0`.
- The start log says `plugins: N registered, 0 blocked`.
- Behind a proxy, **About Runway → This request** shows your own public address as the client address, and the
  connection as a trusted proxy.

**What changes without any action.** None of these needs a setting changed, unless it affects you:
- **Slow request bodies are refused.** A request body that arrives at fewer than 4096 bytes per second is answered
  `408` (`runway.http.min-request-data-rate`; Settings → Server settings → Request limits; `0` turns the check off).
  Lower it only if your users upload large files over very slow links.
- **Sign-in lines in a site's audit log now carry the address in full** (`ip=…`). A site's setting to anonymize
  client addresses applies to its access log only.
- **Platform mail can sign in with OAuth2 (Microsoft 365).** This is optional; password accounts work as before.
- **Plugins.** Every plugin that runs on 1.0.1 loads unchanged: SPI `1.1.0` only adds a method. This release also
  carries:
  - the database plugins (`database`, `database-postgresql`, `database-mariadb`) and the `runway-demo-database`
    example, all new and optional; see `docs/ADMINISTRATION.md` §11.1;
  - demo `2.1.1`, whose feedback form now asks the site's CAPTCHA.

**6. Rollback**, if needed: `sudo bash runway-1.0.1.bin -y` puts 1.0.1 back, its protection files included.
- The database plugins need 1.1.0 and are *Blocked* on 1.0.1; their data stays in the database.
- 1.0.1 has no OAuth2 sign-in, so an OAuth2 mail account stops sending there. Anything 1.0.1 saves to the platform
  settings also drops the OAuth2 fields.

### Added

- **SPI 1.1.0: `PluginSettings.appSecret(key)`.** A plugin can now read its own `secret`-typed app-level setting
  (`settings:` in `plugin.yml`) in clear: a credential that belongs to the whole installation, such as a database
  password. Until now only per-site secrets could be read in clear; an app-level one reached the plugin only in its
  encrypted `ENC(...)` form. The value is the one the running application started with, so a change saved on the
  console applies after a restart, like every app-level setting. A plugin that uses it declares
  `requiresSpi: ">=1.1.0"`. See `docs/SPI-STABILITY.md`.
- **Database plugins, published with this release:** `database`, `database-postgresql` and `database-mariadb`
  `1.0.0`, and the example `runway-demo-database` `1.0.0`. Plugins can keep their own data in PostgreSQL 14+ or
  MariaDB 10.11+: one schema per site, per-plugin migrations, per-site backup and restore (also between the two
  products), and a **Database** screen in the application console. Runway's own data stays on files, and Runway
  starts whether or not the database is reachable. See `docs/ADMINISTRATION.md` §11.1.
- **Testkit: `FakePluginSettings.appSecret(key, clearValue)`**, so a plugin's unit tests can hand it an app-level
  secret the way the running application would.
- **About Runway → This request.** The request that loaded the page as Runway saw it: the connection it came from and
  whether that is a trusted proxy, the `X-Forwarded-For` list as received, the client address Runway used, and the
  scheme and host. A reverse-proxy setup (`runway.proxy.*`) can now be checked from the browser. See
  `docs/ADMINISTRATION.md` §7.
- **`runway.http.min-request-data-rate`** (default `4096` bytes per second; Settings → Server settings → Request
  limits). A request body that arrives more slowly is answered `408 Request Timeout` and its request thread freed. Until now a client sending a byte now and then could
  hold a request thread for as long as it kept sending. `server.jetty.connection-idle-timeout` (`30s`, Jetty's own
  default) is now stated in the shipped configuration.
- **Platform mail can sign in with an OAuth2 token (Microsoft 365).** Settings → Platform settings → Platform mail
  gains a sign-in method: *OAuth2 token*. Runway obtains an access token from the configured token endpoint with a
  client ID and client secret (the client-credentials grant), keeps it until shortly before it expires, and signs in
  to the mail server with SASL `XOAUTH2`. This is how Microsoft 365 accepts application mail once password sign-in
  to SMTP is retired. The client secret is stored encrypted, like the password; an OAuth2 account requires STARTTLS or
  implicit TLS and an `https` token endpoint. **Send test email** says whether the token or the mail server failed.
  Existing password accounts are unchanged. See `docs/ADMINISTRATION.md` §8.1.
- **A site's audit log records where a sign-in came from.** `login.success`, `login.failure` and `logout` now carry
  the client address (`ip=…`), as the application activity log already did; behind a trusted proxy, the visitor's
  address. Until now the field was empty. The address is kept in full: a site's setting to anonymize client
  addresses applies to its access log only.

### Security

- **The client address behind a trusted proxy is read from the right of `X-Forwarded-For`.** Runway took the
  leftmost entry, which the client can write itself: behind a proxy that appends to the header (HAProxy's
  `option forwardfor`, nginx's `$proxy_add_x_forwarded_for`), a client could choose the address that rate limits,
  login lockouts, the access log and plugins saw. Runway now skips the addresses in `runway.proxy.trusted-cidrs` from
  the right and takes the first one that is not a trusted proxy. An entry that is not an IP address there attributes
  the request to the proxy. **Every proxy in front of Runway, a CDN included, must now be listed in
  `trusted-cidrs`** (*Upgrading*, step 1).
- **A password-reset email no longer links to the host name the request named.** The link was built from the
  request's `Host` (or the `X-Forwarded-Host` of a trusted proxy), so anyone could have the platform mail a real user
  a genuine reset link pointing at a site of the sender's choosing, and take over the account if the link was
  opened. A site's link now points at the site's own address (its base URL, or its first host name), and the
  application console's at a host listed in `runway.console.hosts` (spelled and, if listed with one, numbered as
  listed) or else at the default site's address. Where there is no such address, or only `localhost`, "Forgot your
  password?" is not offered. See `docs/ADMINISTRATION.md` §8.3.
- **Only a platform administrator can change where the console's reset links go.** Without `runway.console.hosts`
  they go to the default site's address, which anyone holding the delegable `MANAGE_SITE_HOSTS` permission could
  edit, and a site manager could set through a restore of a backup file they wrote. The default site's hosts and
  base URL now need the application master or a wildcard administrator, and a restore made from a site's own
  console keeps the site's hosts and base URL.
- **A stored platform-mail secret is no longer sent to a server it was not saved for.** A blank password field kept
  the stored password even when the same save changed the mail host, so anyone allowed to edit Platform settings
  could point the account at a server of theirs and receive the password at the next send, without knowing it. The
  password is now kept only while the host, port and username stay the same, and the OAuth2 client secret only while
  the token endpoint, client ID, mail server and scope do (the token minted from it goes to the mail server);
  otherwise the password is cleared and must be entered again, and an OAuth2
  account is not saved without its secret. The activity log's `platform.settings-changed` line now names the
  settings each save changed (never their values). See `docs/ADMINISTRATION.md` §8.1.

### Changed

- **The standard `Forwarded` header (RFC 7239) is no longer read**, even from a trusted proxy; Runway reads the
  `X-Forwarded-*` headers only. A client could otherwise send its own `Forwarded` through a proxy that manages only
  `X-Forwarded-*` and choose its address, host and scheme. A proxy that sends only `Forwarded` must send
  `X-Forwarded-For`, `X-Forwarded-Proto` and `X-Forwarded-Host` instead.

### Fixed

- **`PluginSiteFiles.readText`, `stat` and `list` no longer report a file or folder they cannot reach as absent.**
  When a folder cannot be searched (its permissions, a stale network mount), these calls now throw `IOException`, as
  their contract said; only a path that is certainly not there answers empty. A plugin that treated "absent" as "start
  afresh" could otherwise act on a passing read failure. The testkit's `TempDirSiteFiles` behaves the same way.
- **`Sites.find` no longer answers "no such site" for a site whose folder it cannot read.** It throws instead, so a
  plugin cannot take a live site for a deleted one; site lists leave such a site out and log it, as before.

## [1.0.1] — 2026-10-21

_A patch release: every first-party plugin is now published with Runway — blog, carousel-manager, contact and
discoverability join demo, search, search-lucene and lucene-provider — the installed release carries its license
files, the install instructions work as written, and the 1.0.0 upgrade notes are corrected. The plugin contract is unchanged (SPI `1.0.0`); every plugin release that
`1.0.0` paired with loads unchanged. Built on the `1.0.1-SNAPSHOT` line after `1.0.0`._

### Upgrading — read this first

**From `1.0.0`: a kernel upgrade, no flag, no setting; plugin upgrades optional.** Coming from an older release: read each
newer release's *Upgrading* first, oldest first. Paths are the installer defaults (`/opt/runway`, `/opt/runway-data`).

**1. Back up.** Take each site's backup (**Backups**) and copy `/opt/runway-data/external/` somewhere **outside**
`external/plugins/`. Nothing in `platform.yml` changes in this release.

**2. Upgrade the kernel:**

```bash
chmod +x runway-1.0.1.bin
sudo ./runway-1.0.1.bin -y
```

The essential plugin moves with the kernel to `1.0.1` (its descriptor changes in comments and version only, and its
jar is rebuilt), so the installer refreshes it; expect these lines, once:

```
refreshing bundled plugin 'protection' from this release (it moves with the kernel; files you edited are backed up)
plugin 'protection': plugin.yml replaced (the previous one kept as plugin.yml.bak, for a rollback)
plugin 'protection': runway-plugin-protection.jar replaced (the previous one kept as runway-plugin-protection.jar.bak, for a rollback)
keeping the bundled plugins in the release: /opt/runway-1.0.1/seed/ (the repair copy — Administration §12)
```

**3. Check.** **About Runway** shows `1.0.1`; on **Plugins** every row is *Loaded*, none *Blocked*, and protection
shows `1.0.1`; the start log says `plugins: N registered, 0 blocked`. `/opt/runway-1.0.1/` now holds `LICENSE`,
`LICENSE-EXCEPTION` and `THIRD-PARTY-NOTICES`.

**4. Plugins (optional).** This release carries blog 2.1.0, carousel-manager 2.1.0, contact 2.1.0 and
discoverability 2.3.0, each built for Runway 1.0.0 with its license files, and search 2.3.1 (French strings for
visitors); their earlier releases keep working on 1.0.1. To upgrade one, read its CHANGELOG section, replace its folder with the new zip and restart.

**5. Rollback**, if needed: `sudo bash runway-1.0.0.bin -y` puts 1.0.0 back, its protection files included.

### Fixed
- **The installed release carries its license files.** The installer now copies `LICENSE`, `LICENSE-EXCEPTION`
  and `THIRD-PARTY-NOTICES` into the release directory (`/opt/runway-<version>/`). In `1.0.0` they were in the
  distribution zip and inside the jars (`META-INF/`), but not at the top of an installed release.
- **The install and upgrade instructions set the execute bit.** A downloaded `.bin` is not executable, so the
  documented `sudo ./runway-<version>.bin` failed; README, Administration §3 and §15 and
  Operations now run `chmod +x` first (`sudo bash runway-<version>.bin` works too).

### Added
- **blog, carousel-manager, contact and discoverability are published**, under the GNU AGPL v3.0 with the additional
  permission for plugins, and attached to this release beside demo, search, search-lucene and lucene-provider.
  `KNOWN-LIMITATIONS.md` no longer lists the missing sitemap/robots/llms.txt/structured-data plugin, and the docs list
  all eight plugins.
- **search 2.3.1 speaks French to visitors**: the search box, the results heading and count, "no results" and the
  rate-limit notice.

### Changed
- Code comments across the kernel, the SPI's version log (`RunwaySpi`) and the protection descriptor no longer refer
  to releases before `1.0.0`.

### Notes
- **An upgrade to 1.0.0 printed more protection-refresh lines than its notes listed:** besides the jar, the installer
  replaced protection's `plugin.yml` (keeping `plugin.yml.bak`) and updated `templates/admin-app.th.xml` and
  `templates/app-dos.th.xml`, which changed in comments only. Upgrading to 1.0.1 prints the four lines listed above.
- The documentation links the releases page directly (<https://g.quest.mx/quest/runway/releases>), and
  Administration §11 says where each plugin's zip comes from.

## [1.0.0] — 2026-10-21

The first public release of Runway: a multi-site web platform built as a small multi-tenant kernel, with every
domain feature delivered as a plugin.

- **Kernel**: sites with their own hosts, pages, templates, messages and static files; the operator console
  (application and per-site realms) with the setup wizard, the page editor, roles and permissions, per-site
  backups, platform mail and password recovery; optional in-app TLS termination; Prometheus metrics; an
  optional cluster mode. The essential `protection` plugin (rate limiting and login protection) is bundled.
- **Plugin contract**: SPI `1.0.0`, frozen for the `1.x` line — it changes only additively
  ([docs/SPI-STABILITY.md](docs/SPI-STABILITY.md)). Plugin authors build against the `runway-spi` and
  `runway-spi-testkit` jars attached to each release ([docs/PLUGIN-DEVELOPMENT.md](docs/PLUGIN-DEVELOPMENT.md)).
- **Public plugins** in `plugins/`, attached to this release: `runway-demo` 2.1.0 (the reference plugin, Apache-2.0),
  `search` 2.3.0, `search-lucene` 3.3.0 and `lucene-provider` 10.4.0.
- **Install**: `runway-1.0.0.bin` (self-extracting installer) or `runway-1.0.0-dist.zip`, verified against
  `SHA256SUMS` ([docs/ADMINISTRATION.md](docs/ADMINISTRATION.md) §3).
- **License**: GNU AGPL v3.0 with an additional permission for plugins (`LICENSE`, `LICENSE-EXCEPTION`);
  third-party components are listed in `THIRD-PARTY-NOTICES`.
