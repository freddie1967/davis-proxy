# Changelog

## 0.5.5

- Corrected the syntax of a Maven command, as the Windows GitHub Actions runner 
  uses PowerShell, which interprets the unquoted comma differently from the Linux shell.

## 0.5.4

- Minor syntax changes in README.  Removed a version-specific README.

## 0.5.3

- Added GitHub Actions CI and tag-triggered draft release workflows for the
  standalone JAR and Temurin OpenJDK 21 Linux x64, Linux arm64 and Windows
  x64 runtime bundles, with package verification and SHA-256 checksums.
- Added a quick-start guide, release checklist and structured issue templates.
- The dashboard's last verified archive refresh displays the UTC timestamp
  to whole seconds; the stored timestamp and archive record precision are unchanged.
- Documented physical station rollover validation and the LXD host-only SSH
  tunnel pattern. The proxy's station and client protocol logic is unchanged
  from 0.5.2.

## 0.5.2

- Bounded an unexpected full archive download at logger pointer zero: cancel
  before the first page ACK, preserve the verified checkpoint, resume live
  polling, and retry after the pointer advances (or a bounded timeout).
- Added diagnostic page-count, offset, duration and new-timestamp logging.
- Fixed ordinary and source ZIP extraction roots to `davis-proxy/`.
- On 29 December 2026 a physical Vantage Pro2 announced 513 pages at pointer
  zero. The proxy cancelled after 87 ms, then downloaded two pages at pointer
  one in 337 ms using the same checkpoint. Both MX V5 and V6 received live
  packets continuously; both outstanding archive records were recovered.

## 0.5.1 / 0.5.0

- Added the always-enabled-by-default local management dashboard with
  authenticated configuration editing and Linux installation/distribution
  support.

## 0.4.1 / 0.4.0

- Persistent verified-overlap archive cache, multi-pass archive catch-up,
  stable-name JAR, startup/daily console clock checks and systemd deployment
  improvements.
- Validated persistent-cache restart and simultaneous real clients (Cumulus 1,
  CumulusMX V5 and V6) on a physical Vantage Pro2.

## Earlier development (0.1.0–0.3.0)

- Initial Java serial-to-TCP proxy, multi-client delivery, archive handling,
  offline logger interval maintenance and optional private Java runtime.
