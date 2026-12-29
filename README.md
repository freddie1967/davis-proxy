# Davis Vantage Pro2 TCP proxy (Java)

Version 0.5.3 — a proxy implementation for a physical Davis Vantage Pro2 console
or Envoy with a WeatherLink serial logger. Clients connect as though to a
Davis TCP/IP logger. Five concurrent clients are permitted by default; a sixth
is refused and may retry after another disconnects.

TCP clients are read-only. The proxy owns optional clock synchronisation and an explicit offline logger-interval maintenance command; it is not a byte-broadcast serial splitter.
It is not a replacement for WeatherLink Live or the newer WeatherLink Console API.

**Installing for the first time?** Download a published GitHub release and
follow the [quick-start guide](QUICKSTART.md). See [CHANGELOG.md](CHANGELOG.md)
for release history.

Three runtime bundle targets are prepared by GitHub Actions: Linux x64,
Linux arm64, and Windows x64. The standard JAR requires Java 21 or later.
MacOS bundles are deferred pending demand. Physical hardware/client
validation is distinct from the automated package tests; see below.

<!-- Repository owner: use Actions > Build and test > Create status badge,
     then paste the generated Markdown here. The GitHub repository URL is
     not assumed by this source archive. -->

## Architecture

    Davis Vantage Pro2 console + serial logger
                       |
                  19200 8N1
                       |
         StationWorker / ConsoleLink (one thread)
                       |
        WeatherStore (CRC-validated raw packets)
       LOOP, LOOP2, metadata and archive records
                       |
             ProxyServer : TCP 22222
           /     /     |     \     \
          MX1   MX2   MX3   Client4  Client5

During normal operation only StationWorker owns the serial device. No TCP session can write to that
device. The offline maintenance CLI opens the serial port only with the proxy stopped. ClientSession implements the necessary Davis wire-level conversation.
Every TCP client has its own command parser, stream count, wake/cancel handling,
and DMPAFT archive cursor. A slow or disconnected client cannot block serial
acquisition. Shared data are copied when published or returned; archive
downloads use an immutable snapshot.

### Physical poll and client streaming

The physical console is woken with LF and the LF/CR reply is verified. The
worker reads a batch of five LOOP1 packets followed by a LOOP2 packet
(`LPS 2 1`), by default. CRC-16 (polynomial 0x1021, initial value zero) and the
99-byte packet type/header are checked. Valid packets are retained unchanged,
including units, all extra sensors, alarm fields, wind gusts and rain totals.

Clients receive an ACK followed by the requested number/type of real binary
packets, paced every two seconds by default. LOOP1 and LOOP2 take turns using
the physical connection, so a client can receive the same latest packet more
than once, or miss an intermediate acquisition. This is a bounded latest-value
cache, not a lossless sample queue, and neither the sensor's internal update rate
nor the serial bandwidth is increased. LOOP1 older than 8 seconds and LOOP2
older than 30 seconds are not sent (configurable). During an extended serial or
archive interruption an in-progress stream is closed rather than transmitting
expired measurements. Clients must be able to reconnect.

On lost serial communication the live cache and metadata are invalidated. The
worker reopens the port after five seconds, re-reads metadata, refreshes the
archive and waits for valid live packets before accepting new connections.
An aligned packet with a corrupt CRC is dropped, while subsequent packets are
still read. Loss of framing or a timeout triggers recovery/reopen.

### Archive cache

If archive support is enabled, the worker obtains the logger's real
52-byte archive records using DMPAFT. The **first** startup (or a missing,
invalid or incompatible cache) needs a full download, which may take a few
minutes with a full logger. On subsequent restarts a validated, persisted
checkpoint is normally enough to download just a small overlap plus the new
records. The TCP listener refuses connections until initial fresh station
data are ready.

The disk cache is enabled by default and requires **no database**:

    archive.enabled=true
    archive.refresh-seconds=300
    archive.cache.enabled=true
    archive.cache.file=archive-cache.bin

The cache filename is relative to the directory containing the proxy's
configuration file, unless an absolute path is supplied. Use a private,
writable location used exclusively for the cache; for the supplied systemd
unit use `/var/lib/davis-proxy/archive-cache.bin` (see deployment below).
One cache file per physical station; do not share it among proxy processes.

The worker loads the saved raw records privately, verifies their format,
SHA-256 checksum, serial-port identifier and actual logger interval, and
then queries the physical logger from the **penultimate** cached timestamp.
The last cached record must be returned with all 52 bytes unchanged. If so,
the overlap is deduplicated and new records are merged. This catches a
missing/changed checkpoint after an overwritten, cleared or replaced logger.
If the overlap cannot be verified, the proxy discards the cache and performs
a full zero-timestamp DMPAFT download. An empty or one-record cache needs a
full transfer because there is no penultimate record. A missing checkpoint can
occasionally cost two transfers; this is deliberately a safe fallback rather
than combining unverified old history with new records. If the logger interval
cannot be read, persistence is bypassed and a full refresh is required.

During normal operation the worker refreshes the archive when the LOOP1
next-record pointer changes, plus a fallback refresh every 300 seconds.
Every physical archive transaction is now bracketed by fresh CRC-valid LOOP1
samples of the logger's next-record pointer. If the pointer advances while
the transfer is in progress, the worker performs another incremental DMPAFT
using the latest verified overlap checkpoint. It repeats until two samples
bracketing a completed transfer agree. For example, a full 150-second
download at a one-minute interval may need to collect two or three extra
records. These are merged and deduplicated before the archive is offered
to clients. Ring-buffer wrap also counts as a change.

There is an initial pass plus at most three catch-up passes per refresh.
If the pointer keeps changing, its samples are invalid, or a catch-up
transfer fails, already CRC-validated checkpoints are retained in RAM and
on disk (where enabled); the incomplete archive is not offered to clients.
Live polling resumes and the worker retries catch-up after a short interval
(at least 10 seconds, at the next maintenance opportunity). A failed full
download follows the configured full-refresh retry delay instead. Records
logged *after* the final successful pointer check are picked up by normal
LOOP polling and the fallback archive refresh. New records cannot be
detected instantaneously, and archive transfer still occupies the single
serial link.

CRC-invalid pages are requested again (up to three attempts). Up to 2,560
distinct console timestamps are retained, with all raw record bytes intact.
This is a bounded rolling cache, not a permanent historical backup.
A full cache is approximately 130 KiB plus a small header and checksum.
After each successful changed archive pass the cache is written to a temporary
file, flushed, and atomically moved over the previous snapshot; unchanged
records do not cause repeated disk writes. An incomplete download or failed
disk write does not replace the last good snapshot. If persistence fails,
the proxy logs a warning and continues using RAM. The filesystem must
support atomic replacement for persistent writes; directory flushing is
best effort on platforms that support it.

Live LOOP/LOOP2 packets, metadata and console clock samples are never persisted.
A restart or temporary serial reconnection still requires fresh physical
station measurements, metadata and a successful archive refresh before the
archive is offered to clients. Set `archive.cache.enabled=false` to retain the
RAM-only behaviour.

Each client's DMPAFT request is validated, including its timestamp CRC. The
proxy selects cached records strictly newer than the client's requested local
console timestamp (zero requests all cached records), constructs valid page
headers and 267-byte pages, pads unused record slots with 0xFF, and calculates
CRC values. ACK, NAK/retry and ESC are handled independently for each client.
No fake archive readings or derived records are generated. Unlike the physical
logger, which can send a full download if a timestamp is absent, the proxy
filters its snapshot by the requested timestamp. There may be a short lag
before the most recently logged record is fetched; if a refresh fails, the
proxy rejects DMPAFT rather than claiming there is no history.

The physical station cannot collect serial LOOP packets during an archive
transfer. A prolonged refresh or full re-download can therefore temporarily
interrupt live streaming. Since 0.5.2, if a freshly sampled physical logger
pointer is zero and a routine incremental request while live announces more
than eight pages, the proxy cancels it before ACKing the first page, retains
its checkpoint and continues LOOP polling. The archive is temporarily
unavailable to clients (DMPAFT receives NAK) until verified catch-up succeeds.
It retries when the pointer advances or after one logger interval plus 30
seconds (five minutes if the interval is unknown). A retry is not deferred
again if still at zero: genuine archive recovery must remain possible. If the
retry also announces a long download, live polling can still be interrupted.
Startup and full rebuilds are not limited. DMPAFT logs the checkpoint, announced
page count, first-page offset, examined slots, accepted records and duration;
a stale live-stream closure includes its reason.

An archive not available at startup does not stop
live-only clients, but a client requiring archive catch-up may need to wait.
The cache uses the local console timestamp as its key: clock changes/DST
overlaps can cause equal timestamps to be deduplicated, and backward clock
changes can cause a full refresh. It does not model historical time-zone
offsets. The proxy invalidates the cache on a significant backwards clock
adjustment and before its confirmed offline SETPER command. If you replace
the console/logger or intentionally clear it using external software, stop
the proxy and explicitly remove its dedicated cache file before restarting.
A corrupt cache can also be removed safely with the proxy stopped. A known
identity change should not rely solely on timestamp and record overlap.

## Supported client commands

| Command | Behaviour |
|---|---|
| LF or CR alone | LF/CR wake response; cancels only that client's LOOP stream |
| TEST | Echoes TEST with protocol line ending |
| LOOP n | ACK plus n cached LOOP1 packets (1–255) |
| LPS 1 n, LPS 2 n, LPS 3 n | LOOP1, LOOP2, or alternating LOOP1 and LOOP2, n total packets |
| NVER, VER | Actual cached firmware information |
| RXCHECK | Cached real reception diagnostics, refreshed approximately every 5 minutes |
| GETTIME | Actual console time sampled periodically and advanced using elapsed monotonic time; not the proxy's system clock |
| WRD followed by bytes 0x12 0x4D | Cached station type byte |
| HILOWS | Cached 438-byte high/low data including CRC, refreshed approximately every 5 minutes |
| GETEE, EEBRD addr count, EERD addr count | Read cached EEPROM; hexadecimal arguments; if GETEE fails, EEBRD/EERD 2D 01 can use the directly read logger interval |
| DMPAFT | Independent archive download from the cached records, including CRC and retransmission |

Identity and EEPROM are read at startup/reconnect. Optional metadata commands
that cannot be successfully queried return NAK, not invented data. All console
writes attempted by TCP clients and unknown commands return NAK (0x21). This includes SETTIME, SETPER,
CLRLOG, PUTRAIN, PUTET, EEWR, EEBWR, BAR=, BARREAD and full physical-page DMP.
Unsupported commands are not transmitted to the station. Some other weather
applications perform additional commands and may need further compatibility
work. Only single LF or single CR command termination is supported, as with VP2;
do not send CRLF for commands.

## Licence and public distribution

Davis Weather Proxy's original project material is licensed under the
GNU General Public License, version 3 only (GPL-3.0-only). See
`LICENSE` for the full text and `COPYRIGHT.txt` for attribution.

The shaded JAR includes jSerialComm 2.11.4 under its Apache-2.0 option.
See `THIRD-PARTY-NOTICES.txt` and `licenses/jSerialComm/` for the exact
upstream notices and licence texts. These files are also included under
`META-INF/davis-proxy/` in the JAR. JUnit and Maven build tools are not runtime
dependencies.

Use OpenJDK, not a proprietary Oracle JDK, for public JVM bundles.
The bundled-runtime profile preserves the JDK legal directory, copies
the project notices beside the image, and records the JDK build metadata.
For public binary releases, provide the exact corresponding proxy and
jSerialComm source alongside the download; for public runtime bundles,
also provide the complete corresponding source of the exact OpenJDK build.
The local Maven build does not obtain that source on your behalf. The GitHub
release workflow stages exact vendor source archives, build recipes and
provenance for manual source-coverage review. See the
**[public release checklist](RELEASING.md)** before publishing.

## Build

Requires a full Java 21 or later JDK, Maven 3.9+, and a supported platform for
jSerialComm. No Spring Boot or database is needed.

    mvn clean verify

The shaded, executable JAR is built at
`target/davis-proxy.jar`. The filename remains the same across releases;
the Maven project version is retained in the JAR manifest, the startup log,
and the version reported by:

    java -jar target/davis-proxy.jar --version

An upgrade only requires replacing the deployed JAR (with the service
stopped) and restarting it once the unit refers to the stable filename.
Keep a copy of the previous JAR and preserve the configuration and archive
cache. The JUnit tests exercise CRC, fragmented reads,
retransmission, live sampling, archive pagination, five concurrent TCP
connections, rejection of client writes, startup/daily clock scheduling and timezone
handling, SETTIME handshakes, guarded SETPER and readback, persistent cache
round-trip, corruption detection, overlap validation, cache invalidation,
archive pointer wrap, rollover deferral/timeout, cancellation before page ACK and multi-pass catch-up. A management-plane integration test covers authentication,
same-origin editing, validation, revision conflicts and backup preservation.

### Release archives

Build the platform-neutral release (requires a separately installed Java 21+ runtime):

    mvn clean verify -Prelease

This creates `target/davis-proxy-0.5.3-release.zip` (the version is filled in
by Maven) and `target/davis-proxy-0.5.3-source.zip`. The former contains the
stable-name executable JAR, a **default** configuration, documentation, all
proxy and jSerialComm legal notices, and the Linux installation files.
The latter contains the complete proxy sources, build and installation material.
Both ZIPs have the same top-level directory, `davis-proxy/`, in every release.
The release version is in the ZIP filename and the POM, not the directory name.
The source ZIP also includes the GitHub workflows, pinned JDK version,
issue templates, and build/release scripts.
Build from a clean source tree with the supplied default properties, not your
deployed configuration. Never package credentials or the live archive cache.

To generate the application image, runtime ZIP and ordinary release ZIPs
together, on each target OS/architecture:

    mvn clean verify -Prelease,bundled-runtime

The bundled ZIP is named
`davis-proxy-<version>-runtime-<platform>-<architecture>.zip`.
On Unix this profile also requires the system `zip` utility (with symbolic-link
support); use `unzip` to extract it so executable modes and symbolic links
are retained. On Windows the Ant ZIP task is used instead. Build on the
target platform with a full OpenJDK JDK; this is not a cross-compiler.
Architecture names in runtime ZIP filenames are normalised to x64 and arm64.
For public distribution, also provide the exact corresponding third-party
sources described in RELEASING.md.

### Automated public releases

GitHub Actions runs the Maven tests and verifies the standard ZIP packages
on pushes and pull requests. A version tag (for example `v0.5.3`) triggers
all three native runtime builds, package validation, upstream source
collection and a single unpublished draft release with SHA-256 checksums.
See [RELEASING.md](RELEASING.md) for the complete maintainer workflow.
The publisher, not CI, approves the final release.

### Optional standalone application with bundled Java runtime

A separate Maven profile uses JDK's `jpackage` to create an application image
with its own private JVM/runtime and a native launcher:

    mvn clean verify -Pbundled-runtime

This profile executes at the verify phase, after creation of the shaded JAR.
No separately installed Java is needed on the destination computer. The build
computer still needs a full JDK (not just a JRE), including jpackage and jlink.
The image is OS- and CPU-architecture-specific: build it on the target platform
(e.g. Linux x86-64 for Linux x86-64, Windows x86-64 for Windows x86-64).
It is an application image, not an MSI, DEB, RPM or other installer.

Output: `target/distribution/`. The external editable proxy.properties and
this README, licence and notice files, release checklist and JDK build
metadata are copied beside the image. Keep the whole directory, including
the application, libraries, launcher and private runtime; do not copy only
the launcher. Run from this directory or supply a configuration path.

Linux:

    cd target/distribution
    ./DavisProxy/bin/DavisProxy proxy.properties

Windows (PowerShell):

    cd target/distribution
    .\DavisProxy\DavisProxy.exe proxy.properties

On Windows the image launcher uses the console, not a GUI-only application.
The same maintenance command-line arguments work with either launcher. To
redistribute the Linux image, the profile now creates a ZIP preserving Unix
permissions and symbolic links (extract with unzip); Windows uses Ant ZIP.
The usual Maven build remains unchanged.
Rebuild the image periodically with a supported, patched JDK to update its
bundled runtime.

### Integration tests (Linux)

The optional end-to-end serial simulation uses jSerialComm native code and a
pseudo-terminal (Python standard library only). It never opens real hardware:

    python3 scripts/pty-smoke-test.py --jar target/davis-proxy.jar --clock-sync --maintenance --persistent-cache --archive-catch-up

The standalone pointer rollover test simulates a full ring, a 513-page
incremental announcement at pointer zero, and the subsequent advance to
pointer one. It verifies that the same TCP LOOP session stays alive, no
archive page is ACKed for the cancelled transfer, the disk cache is not
modified during deferral, and both new records are retrieved on retry:

    python3 scripts/pty-smoke-test.py --jar target/davis-proxy.jar --archive-rollover

To test the private-runtime image instead:

    python3 scripts/pty-smoke-test.py --launcher target/distribution/DavisProxy/bin/DavisProxy --clock-sync --maintenance --persistent-cache --archive-catch-up

The extended PTY test simulates two new records during the initial full
archive transfer and a further record during incremental catch-up; it checks
the resulting archive on the first client connection. It also tests startup
clock adjustment before the scheduled daily time, cache recovery after abrupt
termination, corrupt-cache fallback and offline logger-interval maintenance.
Version 0.5.2 passed the simulated rollover test, then passed the physical
station rollover on 29 December 2026: at pointer zero the console announced
513 pages, and the proxy cancelled the transfer before page acknowledgement
in 87 ms. At pointer one, the same checkpoint announced two pages and the
proxy recovered both new archive timestamps in a 337 ms download. The V5
and V6 client logs confirmed continuous two-second live packet delivery,
with no skipped LOOP packet numbers or reconnection. Version 0.5.3 carries
the same station and TCP protocol implementation. Automated package tests
exercise the extracted image on Linux with the simulated console; Windows
runs the JUnit and extracted launcher/configuration checks.

## Configure and run

1. Stop CumulusMX (and any other software currently connected to the physical
   serial port). Do not allow other processes to open that port.
2. Edit the supplied `proxy.properties`. The serial defaults are
   `/dev/ttyUSB0`, 19200 baud, 8 data bits, no parity, one stop bit, and no
   flow control. On Windows, use a device such as `COM3`. On Linux, prefer the
   stable `/dev/serial/by-id/...` name if the adapter provides one.
3. On Linux ensure the account running the proxy is authorised to open the serial
   device (`dialout` is common on Debian/Ubuntu; check with `ls -l`).
4. Run:

       java -jar target/davis-proxy.jar proxy.properties

   On newer Java versions that warn about JNI/native access, use:

       java --enable-native-access=ALL-UNNAMED -jar target/davis-proxy.jar proxy.properties

5. Wait for the log message "Ready: serving cached station data". For the very
   first trial, you can set `archive.enabled=false` to avoid downloading the full
   logger. Get live readings working first, then enable it and retest archive
   download. Disable use of the data logger in MX while testing with archive
   support disabled.
6. TCP binds to 127.0.0.1:22222 by default. For clients on other machines, set
   `tcp.bind` to a trusted private interface IP on the proxy host and allow
   the port only from trusted client IPs in the host/network firewall. The
   Davis wire protocol itself has no TLS or authentication. Never expose this
   port directly to the internet.

## Startup and daily clock synchronisation (optional)

The serial owner reads the console clock every minute. With clock sync
enabled it now checks drift on the first successful GETTIME read at service
startup (before the archive transfer) and subsequently on the daily schedule.
No additional thread or serial connection is used. It is disabled by default
to preserve existing read-only behaviour. Enable it explicitly in proxy.properties, e.g.:

    clock.sync.enabled=true
    clock.sync.time=04:10
    clock.sync.zone=Europe/London
    clock.sync.threshold-seconds=15

Choose the zone to match the intended physical console clock and weather
clients, not necessarily the proxy operating system's timezone. Europe/London
includes UK summer time; UTC never changes for DST; system uses the JVM's
default zone. A UTC host can still set the console to UK local time if that is
how the station is configured. Ensure the host's system time is correct (e.g.
NTP synchronised) before enabling this feature.

The startup check runs once per process, even before the daily scheduled time.
If startup is before the daily time, the usual daily check still runs later;
if at or after the daily time, the startup check also satisfies that day's
scheduled check. A serial reconnection does not re-arm the startup check.
Later checks run once on each local calendar date at or after the configured
time. SETTIME is only issued if the absolute drift reaches the threshold.
A restart checks the clock again, but there is no write if it is already accurate.

When adjustment is required the proxy waits for the command ACK, sends the
six time/date bytes and CRC, waits for the second ACK, pauses for five seconds,
then obtains GETTIME again to verify the result. The cached clock is invalidated
during this transaction. It does not blindly retry SETTIME after an uncertain
outcome within the same startup or daily check. A scheduled daily check can
still run later after a pre-schedule startup check. Results are logged with
Startup or Daily labels. A deliberate service restart resets the check memory.

The station's archive timestamps are local wall-clock values. Correcting a
substantially wrong clock or changing time zones/DST can create gaps or
duplicate timestamps; the proxy does not rewrite historical readings. Backward
adjustments of about a minute or more cause an archive refresh. A long archive
refresh or the short clock-setting pause can interrupt live streams, so clients
must support reconnecting. Keep time synchronisation disabled in all CumulusMX
clients, including if this proxy feature is enabled.

## Changing the logger interval (manual offline maintenance)

**SETPER erases the logger's on-console archive.** First ensure all required
archive records are downloaded and independently backed up (for example, in
CumulusMX logs/database). The proxy's bounded archive cache is not a backup. Do not use
this command as a routine configuration option.

Stop the proxy and any other application connected to the physical serial
port. jSerialComm uses its normal exclusive serial-port lock; stopping the proxy
also ensures its cached EEPROM and archive data are rebuilt after the operation.
The maintenance command opens the physical port directly and exits without
starting the TCP server.

Read the current interval (no destructive write):

    java -jar target/davis-proxy.jar --get-logger-interval proxy.properties

Change it deliberately, for example to 10 minutes:

    java -jar target/davis-proxy.jar --set-logger-interval 10 --confirm-clear-archive proxy.properties

Supported intervals: 1, 5, 10, 15, 30, 60 and 120 minutes. The confirmation flag
is mandatory for a set request and the interval checked before serial access.
The command reads EEPROM address 0x2D, validates the CRC and current value,
and skips SETPER entirely if the interval is already correct, retaining the
local cache. Otherwise it first invalidates the configured disk cache (even
if persistence is disabled) and aborts before writing if invalidation fails.
It then sends SETPER once, waits for ACK, allows the console to settle, and reads the
interval again. It does not retry an uncertain destructive write; use the
read-only query to inspect the actual value if acknowledgement or readback
fails. The interval change cannot be undone to restore the lost archive.

On systemd, for example (substitute desired interval only after backup):

    sudo systemctl stop davis-proxy
    sudo -u davisproxy -g dialout /usr/bin/java -jar /opt/davis-proxy/davis-proxy.jar --get-logger-interval /etc/davis-proxy/proxy.properties
    sudo -u davisproxy -g dialout /usr/bin/java -jar /opt/davis-proxy/davis-proxy.jar --set-logger-interval 10 --confirm-clear-archive /etc/davis-proxy/proxy.properties
    sudo systemctl start davis-proxy

The maintenance account must have access to the serial device. The example
uses sudo -g dialout for manual maintenance on a Debian/Ubuntu-style host.
Adjust the group for your device; the systemd unit's SupplementaryGroups
setting applies only to that service process. Reconcile CumulusMX logging
settings with the new interval before resuming production.

### Confirmed client compatibility and parallel migration

Version 0.4.1 has been successfully operated against a physical Davis Vantage
Pro2 with the following three clients connected concurrently:

| Weather application | Platform | Validation |
|---|---|---|
| Original Cumulus 1 | Windows | Operated successfully as a LAN client |
| CumulusMX 5.3.3 (build 5034) | Linux | Production instance, archive and live data |
| CumulusMX 6.0.0 beta (build 6008) | Linux | Independent test instance, archive and live data |

These are observed compatibility results, not a guarantee of support for every
release or every Davis command. Each client connects using the Davis TCP/IP
logger interface; no change to its software is required.

Two particularly useful applications of the proxy are:

- **Migrating from Cumulus 1 to CumulusMX.** Keep the established Cumulus 1
  installation recording weather while a separate CumulusMX instance receives
  the same station data. Compare archive handling, live values, calculations,
  historical records and uploads before switching the production data feed.
- **Testing new CumulusMX releases.** Run a beta or release candidate against
  the same physical station alongside the proven production release. This
  permits evaluation of changes to calculations, database integration,
  schemas, custom SQL, web tags and downstream integrations without handing
  responsibility for production recordings to an untested release.

Give each instance its own configuration, data directory and web/API ports
(where applicable). For testing database changes, use separate databases or
isolated test tables, and disable production uploads or direct them to a
separate test destination. Receiving the same station data does not make
different software calculations or database schemas automatically equivalent.
Disable client-owned console clock synchronisation and logger-interval changes;
the proxy remains the sole physical serial owner. Once the new installation
has been verified, migrate its downstream feeds deliberately, retaining the
production software and data backups for back-out.

### CumulusMX settings

Configure each instance separately. Back up the instance's configuration and
data before changing from serial to TCP/IP. Suggested settings:

| Setting | Value |
|---|---|
| Station type | Davis Vantage Pro2 |
| Connection type | TCP/IP |
| IP address | Proxy host (127.0.0.1 if same host) |
| TCP port | 22222 |
| Use LOOP2 | On if station.loop2=true and console firmware supports it |
| Synchronise station clock | Off |
| Set Davis logger interval | Off |
| Force VP 1-minute barometer update | Off |
| Periodic disconnect | 0 |
| Use data logger | On only once archive support has been validated |

In the INI, common settings are VP2ConnectionType=2, VP2IPAddr,
VP2TCPPort=22222, UseDavisLoop2=1, ForceVPBarUpdate=0 and
VP2PeriodicDisconnectInterval=0. Prefer the MX administrative interface; option
labels vary by release. Each MX instance still requires its own data directory
and separate web/API ports. No modification to its source code is required to
attempt this standard TCP connection.

Use the proxy-owned clock synchronisation and offline logger interval commands described above. For other console calibration, stop the proxy and use one authorised maintenance process. Do not enable writes from multiple weather clients.

### Linux installation from a release ZIP

Extract the ordinary release ZIP into a temporary directory. For a Linux
runtime ZIP, extract it into its own empty directory: its files sit at the
ZIP root. Review `deployment/install.conf` first:

    service.user=davisproxy
    serial.group=dialout

The dedicated service account defaults to `davisproxy` and the serial
device group to `dialout`; check the device with `ls -l /dev/ttyUSB0`.
Some distributions use a different serial group. Never use root as the service
account. The separate installer configuration is trusted by the privileged
installer; the browser-editable Java properties cannot set account or unit
privileges.

    sudo bash deployment/install-linux.sh

This assumes a systemd Linux host. The installer creates or reuses the
unprivileged account, adds it to the serial-access group, installs the app
and legal notices under /opt/davis-proxy, creates /etc/davis-proxy and
/var/lib/davis-proxy as needed, and installs/reloads the systemd unit.
The program directory and systemd unit remain root-owned. For a fresh
installation, the private configuration directory, initial properties file
and state directory belong to the service account so the authenticated UI
can atomically save configuration changes without root privileges. A new
properties file points to /var/lib/davis-proxy/archive-cache.bin and enables
the dashboard and editor. The management token is generated privately in
/var/lib/davis-proxy/web-token. Existing directory ownership, configuration
and archive contents are preserved during upgrades.

The ordinary release uses /usr/bin/java (Java 21 or later). The bundled
Linux release uses /opt/davis-proxy/DavisProxy/bin/DavisProxy and does not
need a system Java installation. The installer does not enable/start the
service, and refuses to upgrade while it is running. It preserves an
existing properties file and archive contents; it refuses a changed service
account rather than silently migrating ownership. Keep independent copies
of the current application, configuration, and service unit before upgrading.
If a manually installed application directory is not root-owned, migrate
ownership deliberately before using this installer.

Edit /etc/davis-proxy/proxy.properties for the appropriate serial port, TCP
bind address and clock timezone; restrict the TCP weather port to trusted LAN
clients. Check permissions in the container if using an LXC device mapping.
Then:

    sudo systemctl enable --now davis-proxy
    sudo journalctl -u davis-proxy -f

On a subsequent upgrade, stop the proxy during an approved maintenance
window, run the new installer, review the existing settings, and explicitly
restart the service. The installer never clears the Davis logger or cache.
If you use a customised systemd unit or drop-in, back it up and review it
before using the installer, which installs the supplied unit template.

### Browser management

The management interface is built into the JAR using the Java 21 HTTP
server, without Spring Boot, another process, or a database. The dashboard
and configuration editor are enabled by default in the supplied properties
template from version 0.5.1. Existing installations retain their settings;
legacy properties without management entries remain disabled. It listens on **127.0.0.1 only**, independent
of the weather-client TCP bind address, and requires HTTP Basic authentication
with username `admin` and a private random token as the password. It exposes
no station write commands, no filesystem browsing and no restart endpoint.
The web server does not query the serial port. It reads the existing shared
cache and monotonic packet counters. If the management interface cannot
start (for example a port conflict or an inaccessible token), a warning is
logged and weather acquisition continues independently.

For the Linux installation, inspect the token (do not share it):

    sudo cat /var/lib/davis-proxy/web-token

On a new installation the token is generated automatically if missing.
Portable and Windows installations should extract into a private writable
directory; the default token path is `web-token`, alongside the properties
file. Read this file locally to obtain the password (on Windows, e.g.
`Get-Content .\web-token` in PowerShell). The token is never logged or included
in a release, and existing passwords are never overwritten or rotated by startup.
Automatic creation uses private POSIX permissions or a restricted Windows ACL;
if the filesystem cannot set private permissions, create a 32–128 character
cryptographically random URL-safe password in a private file manually.
The Windows permission-creation path still requires platform validation.

Fresh Linux installer settings (already set in the supplied template, with
the paths adjusted by the installer):

    web.enabled=true
    web.port=8088
    web.token-file=/var/lib/davis-proxy/web-token
    web.edit-enabled=true

For legacy upgrades, add these entries manually if you want to enable the UI.
For portable installations the token path is relative to the properties file.
Setting web.edit-enabled=false retains the monitoring dashboard with editing
disabled; setting web.enabled=false is available for intentionally headless
deployments. The HTTP server never listens on
all interfaces. On the same machine browse to http://127.0.0.1:8088/ .
For remote use establish a tunnel to the machine/container actually
running the proxy:

    ssh -N -L 8088:127.0.0.1:8088 youruser@apps

Then browse to http://127.0.0.1:8088/ on your desktop. If SSH is not configured
inside an LXD-managed container, create a host-loopback-only proxy device
on the LXD host, then tunnel to that host (no SSH server inside the container
is needed). For example, for a container called `apps`:

    sudo lxc config device add apps davis-web-tunnel proxy bind=host listen=tcp:127.0.0.1:18088 connect=tcp:127.0.0.1:8088

From your desktop, using your normal host SSH login:

    ssh -N -L 127.0.0.1:8088:127.0.0.1:18088 youruser@lxd-host

The proxy device is saved in the instance configuration. Close the SSH
session to close the desktop tunnel; optionally remove the host mapping
with `sudo lxc config device remove apps davis-web-tunnel`. Do not bind
the host listener to a public or LAN address.
You can use a different local tunnel port if 8088 is occupied. The TCP port
22222 remains available to weather clients independently.

The overview displays:

- Physical console status, uptime, number of clients, latest live packet ages.
- Cached archive count/capacity, oldest/newest timestamps, last verified refresh
  and actual physical logger next-record pointer on a circular dial. The dial
  does **not** assert that cached records map one-to-one to physical slots.
- Total LOOP1/LOOP2 physical acquisitions and client deliveries, plus completed
  client archive page transfers. Counters reset on proxy restart. Repeated
  deliveries of cached packets are counted as deliveries, not independent
  observations. Activity graphs are sampled every two seconds in the browser
  and retain the most recent minute only.

On a fresh installation, browser editing is enabled and the installer
creates the private service-owned configuration directory needed for atomic saves.
For an older manually configured installation, review ownership before enabling
editing. For the default service account and a **dedicated** configuration
directory:

    sudo chown davisproxy:davisproxy /etc/davis-proxy
    sudo chmod 0750 /etc/davis-proxy
    sudo chown davisproxy:davisproxy /etc/davis-proxy/proxy.properties
    sudo chmod 0640 /etc/davis-proxy/proxy.properties

Replace the user/group if you selected a different service account. Do not
make a shared system configuration directory writable. Restart the service
to enable editing. Existing installation directory permissions are deliberately
not changed automatically by an upgrade.
The form allows editing ordinary serial, client, archive and clock settings.
Privileged installation settings, disk-cache and token file paths, and web
access settings are intentionally edited manually. The form validates using
the same parser as startup, preserves unknown property values, detects stale
edits using a content hash, atomically replaces the file, and saves the exact
previous file as `proxy.properties.bak`. The rewritten file has normalised
properties syntax and does not retain the original comments (the backup and
shipped template retain them). The UI never automatically restarts or applies
settings to the running proxy. Review changes before the next maintenance
restart; back-out by restoring the previous configuration. The logger
interval remains an explicit offline maintenance operation, because changing
it clears the physical archive.

Validate a configuration without opening the serial port:

    java -jar /opt/davis-proxy/davis-proxy.jar --check-config /etc/davis-proxy/proxy.properties

For a bundled release use the native DavisProxy launcher with the same arguments.

### Example Linux systemd deployment

An example unit is included in `deployment/davis-proxy.service`. Adjust the
user/group, paths and serial permissions for your installation. Example for a
Debian/Ubuntu host using the dialout group:

    sudo useradd --system --no-create-home --shell /usr/sbin/nologin davisproxy
    sudo install -d -o root -g root -m 0755 /opt/davis-proxy
    sudo install -d -o davisproxy -g davisproxy -m 0750 /etc/davis-proxy /var/lib/davis-proxy
    sudo install -m 644 target/davis-proxy.jar /opt/davis-proxy/
    sudo install -o davisproxy -g davisproxy -m 0640 proxy.properties /etc/davis-proxy/
    sudo install -m 644 deployment/davis-proxy.service /etc/systemd/system/
    sudoedit /etc/davis-proxy/proxy.properties
    # Set archive.cache.file=/var/lib/davis-proxy/archive-cache.bin
    # Set web.token-file=/var/lib/davis-proxy/web-token
    sudo systemctl daemon-reload
    sudo systemctl enable --now davis-proxy
    sudo journalctl -u davis-proxy -f

If a system account already exists, do not recreate it. Use the service's
SupplementaryGroups setting or the group appropriate to your serial device.
The process does not need root privileges. The supplied unit declares
`StateDirectory=davis-proxy` so systemd creates a service-writable
`/var/lib/davis-proxy` directory. Set the absolute cache path above in the
configuration used by both the service and maintenance CLI; the default
relative path would otherwise point to the usually root-owned /etc directory.
For upgrades, install the new JAR/unit, retain the existing configuration and
add the cache path if not already present, then reload systemd and restart.
For version 0.4.0 the unit must be changed once to use
`/opt/davis-proxy/davis-proxy.jar`. Subsequent upgrades only need the new
JAR at that path; retain the existing unit and properties. The binary archive
cache format is unchanged from version 0.3.0, so a compatible cache can be
reused across this upgrade. Stop the service before replacement and keep the
previous JAR for back-out.

### Validation before deployment

Start with one MX client, then a second instance in a separate test directory.
Check live sensor data, rain totals, 10-minute gust, console clock and diagnostics
against the physical station. Test client start/stop independently. Simulate an
unexpected USB/serial disconnect, verify reconnection and test archive catch-up
after a client has been stopped for multiple logger intervals. Then test the
remaining clients. Avoid starting multiple production instances that write to
the same database tables without separately addressing concurrency and duplicate
writes.

The proxy is not a drop-in implementation of every command from every Davis
firmware. It is independently written using the published Davis protocol and
reviewed CumulusMX client behaviour. Version 0.4.1 has been operated successfully
with a physical Vantage Pro2 and three concurrent clients: Cumulus 1 on
Windows and CumulusMX 5.3.3 (build 5034) and 6.0.0 beta (build 6008) on Linux. Version 0.5.1 includes management and packaging; 0.5.2 adds rollover protection;
its serial regression and management integration checks passed with simulated
hardware and the physical rollover test described above. Windows Cumulus 1
was validated as a client, not as a Windows-hosted physical proxy. Linux ARM64
and Windows proxy-host compatibility should be confirmed on actual hardware
before claiming full hardware support. Hardware-specific timings and additional
commands may require tuning.

## Source navigation

- DavisProxy.java — entry point, offline command dispatch and shutdown
- DailyClockSync.java — startup and daily time zone-aware schedule and drift threshold
- Maintenance.java — confirmed offline logger interval inspection and change
- Config.java — validates the properties
- Transport.java — jSerialComm serial adapter, injectable transport for tests
- ConsoleLink.java — physical protocol, timeouts, wake, packet/CRC and archive reads
- StationWorker.java — sole port owner, polling, metadata and reconnection
- Protocol.java — CRC, binary framing, date and archive formats
- ArchiveCache.java — atomic, checksummed on-disk archive checkpoint
- ArchiveSync.java — overlapping-record verification and full-download fallback
- ArchiveCatchUp.java — before/after next-record pointer verification and bounded retry
- WeatherStore.java — shared latest-packet, clock, metadata and archive caches
- ProxyServer.java — listener, client admission cap and write watchdog
- ClientSession.java — independent per-client command interpreter and streaming
- ManagementServer.java — optional local HTTP monitoring and configuration
- ConfigEditor.java — revision-checked, validated atomic settings persistence
- WebConfig.java — independent, loopback-only management settings
- ManagementToken.java — private initial password generation and reuse
- src/main/resources/web — browser dashboard and settings form
- deployment/install-linux.sh — Linux release installation and account setup

## References

- Davis Instruments, Vantage Pro, Pro2 and Vue Serial Communication Reference
  Manual, revision 2.6.1, 29 March 2013:
  https://www.davisnet.com/pages/software-firmware-updates
  (SDK/communications reference)
  Mirror: https://www.davis.cz/download/VantageSerialProtocolDocs_v261.pdf
- CumulusMX source reviewed at main tree e18e8abce5f3cdfb22cbc3a17737495abce75731:
  https://github.com/cumulusmx/CumulusMX/blob/main/CumulusMX/Stations/DavisStation.cs
  https://github.com/cumulusmx/CumulusMX/blob/main/CumulusMX/Stations/DavisLoopReader.cs
- Cumulus configuration: https://www.cumuluswiki.org/a/Cumulus.ini
- Serial library: https://fazecast.github.io/jSerialComm/
- JDK packaging tool: https://docs.oracle.com/en/java/javase/21/docs/specs/man/jpackage.html

No CumulusMX binaries or C# source files are included. The proxy is an
independent implementation of the published wire protocol, informed by
CumulusMX client behaviour. The upstream CumulusMX repository is GPLv3.
The original proxy project is licensed under GPL-3.0-only. See
`THIRD-PARTY-NOTICES.txt` for interoperability acknowledgements and
`RELEASING.md` for the public distribution process.
