# Changelog

All notable changes are recorded here. Versions follow [Semantic Versioning](https://semver.org/).

## [2.2.0] — 2026-12-31

### Added

- **Delete every note, with a code.** The console screen asks someone who has two-factor sign-in for a code before it
  deletes the notes for good (`SecondFactor`).
- **A demo member with a second factor of its own**: an account the plugin keeps itself, set up with a QR code and checked
  with codes and recovery codes (`OneTimeCodes`). It shows what the service leaves to a plugin: limiting wrong codes, using a
  code once, activating after the first code. `member.yml` is declared personal data.
- **Sign-in through an identity provider** at `/demo/sign-in`, in English and Spanish: the providers the operator offers the
  site's plugins, the way there and back, and a greeting (`ExternalSignIn`). It keeps no account. It shows what the service
  leaves to a plugin: a `__Host-` cookie for the state, a limit on the attempts of one address, and a log line when a sign-in
  cannot begin. The address to register at a provider is `/demo/sign-in/back?sso=<provider id>` on the site's host.

### Changed

- **Requires SPI `1.3.0`** (`requiresSpi: ">=1.3.0"`), which Runway 1.8.0 brings.

### Upgrade

Upgrade Runway to 1.8.0 first, then replace the plugin folder with this release's zip and restart. No setting or stored
file changes.

## [2.1.1] — 2026-10-29

### Security

- **The feedback form asks the site's CAPTCHA.** The public "leave a message" form (`POST /demo/feedback`) had a
  honeypot, a length cap and a per-address rate limit, but never asked the challenge a site manager can turn on in
  the site's protection settings, so a site with a CAPTCHA configured still took messages from scripts. The form now
  shows the site's challenge, and the route keeps no message without it solved (`?demo-feedback=captcha`). A site
  with no CAPTCHA configured sees no change.

### Upgrade

Replace the plugin folder with this release's zip and restart. No setting or stored file changes.

## [2.1.0] — 2026-10-21

First public release of `runway-demo`, the reference ("kitchen-sink") plugin: it exercises every extension axis and
every service of the Runway SPI, and is meant to be copied as the start of a new plugin. Requires SPI `1.0.0`
(Runway `1.0.0` or later). Licensed under the Apache License 2.0 (`LICENSE`, `NOTICE`).
