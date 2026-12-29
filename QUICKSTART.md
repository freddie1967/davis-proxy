# Quick start: Davis Weather Proxy

This application allows several weather programs to share a single Davis
Vantage serial logger. It has been tested with a physical Vantage Pro2,
Cumulus 1 and CumulusMX V5/V6. Other console models and firmware have not
yet been validated. See [README.md](README.md) for complete instructions.

## 1. Choose a download

Open the project's GitHub **Releases** page and select a published release
(not the development branch or a workflow's temporary artifacts).

| Package | Choose it if… |
|---|---|
| `davis-proxy-VERSION-release.zip` | You already have Java 21 or later, or will install it. |
| `davis-proxy-VERSION-runtime-linux-x64.zip` | You have a 64-bit Intel/AMD Linux system and want Java included. |
| `davis-proxy-VERSION-runtime-linux-arm64.zip` | You have a 64-bit ARM Linux system (such as a Raspberry Pi running a 64-bit OS). |
| `davis-proxy-VERSION-runtime-windows-x64.zip` | You have 64-bit Intel/AMD Windows and want Java included. |

Use `uname -m` on Linux: `x86_64` means x64 and `aarch64` means arm64.
The ARM bundle will not run on a 32-bit operating system. These are ZIP
application distributions, not operating-system-specific installer packages.
MacOS runtime bundles are not currently distributed.

The standard release ZIP contains a fixed `davis-proxy/` directory. Runtime
ZIPs contain the complete `DavisProxy` image and its configuration at the ZIP
root; extract each into a new empty directory. The `-source.zip` and upstream
source archives are for developers and licence/source compliance, not for
running the application. Keep the complete image and all legal notices.

### Verify the file

Compare its SHA-256 hash against the matching entry in the release's
`SHA256SUMS.txt` before extraction:

Linux:
```sh
sha256sum davis-proxy-VERSION-release.zip
```

Windows PowerShell:
```powershell
Get-FileHash .\davis-proxy-VERSION-runtime-windows-x64.zip -Algorithm SHA256
```

Checksums detect corrupted or different downloads; obtain the ZIP and
checksum from the project's official GitHub release.

## 2. Identify your serial device

Stop any program currently using the station's serial port. Only the proxy
may access it once installed.

- Linux: use `ls -l /dev/serial/by-id/` to find the stable device path if
  available; otherwise identify the correct `/dev/ttyUSB0` or similar port.
  Use `ls -l /dev/ttyUSB0` (substitute your device) to identify its access group.
- Windows: open Device Manager, expand **Ports (COM & LPT)** and identify
  the COM port for your adapter (for example `COM3`).

Do not clear the logger or change its archive interval as part of installation.

## 3. Install and start

### Linux: recommended systemd installation

Extract using `unzip` to retain executable permissions and symbolic links.
Enter the directory containing `proxy.properties` and `deployment/`.

Review `deployment/install.conf` for the system account and serial access
group (default `davisproxy` and `dialout`). Review the installer before running:

```sh
sudo bash deployment/install-linux.sh
sudoedit /etc/davis-proxy/proxy.properties
```

Set `serial.port` to your actual device. The default TCP address is
`127.0.0.1:22222`. For clients on other computers, choose the proxy host's
private LAN address in `tcp.bind` and restrict source addresses at the firewall.
Do not expose the unauthenticated Davis TCP port to the internet.

For an ordinary release install OpenJDK 21+ first. The runtime bundle does
not need system Java.

Once the configuration is correct:
```sh
sudo systemctl enable --now davis-proxy
sudo journalctl -u davis-proxy -f
```

The initial archive synchronisation may take a few minutes. Wait for
`Ready: serving cached station data` before starting weather clients.

The installer creates the application under `/opt/davis-proxy`, configuration
under `/etc/davis-proxy` and persistent state under `/var/lib/davis-proxy`.
No root permissions are necessary for the running application.

### Windows: foreground application

Extract the selected ZIP to a directory you own. Open PowerShell in the
directory containing `proxy.properties`. Edit that file with Notepad; set
`serial.port=COM3` (replace with your actual COM port).

For the standard release (Java 21+ on PATH):
```powershell
java -jar .\davis-proxy.jar --check-config .\proxy.properties
java -jar .\davis-proxy.jar .\proxy.properties
```

For the included Java runtime:
```powershell
.\DavisProxy\DavisProxy.exe --check-config .\proxy.properties
.\DavisProxy\DavisProxy.exe .\proxy.properties
```

Keep the terminal running. Stop cleanly with Ctrl+C when needed. No Windows
service installer is supplied. For LAN clients set `tcp.bind` to the private
interface and restrict Windows Firewall access to trusted client IPs.

## 4. Open the management dashboard

On the proxy computer, visit http://127.0.0.1:8088/ in your browser.
Username: `admin`. A unique initial password is generated automatically.

On a fresh Linux systemd installation:
```sh
sudo cat /var/lib/davis-proxy/web-token
```

On Windows (default configuration):
```powershell
Get-Content .\web-token
```

The dashboard shows station state, connections, archive cache, current
pointer and activity. Its settings page can save validated changes, but a
manual service restart is required to apply them.

It listens only on loopback. For a remote Linux host use an SSH tunnel from
your computer (replace the account and address):
```sh
ssh -NT -L 127.0.0.1:8088:127.0.0.1:8088 user@proxy-host
```

Then open http://127.0.0.1:8088/ locally. If the proxy runs inside an LXD
container and you SSH only to the host, use the host-loopback LXD device
and tunnel pattern documented in [README.md](README.md).

Do not publish the token or expose the management interface to the internet.

## 5. Configure Cumulus or another weather client

Set the Davis station connection type to **TCP/IP**, enter the proxy's
private address (127.0.0.1 if it runs on the same computer), and TCP port
22222 unless you changed it. Do not enable any client-owned console clock
synchronisation, logger interval setting or forced barometer update. The
proxy owns the serial connection and its maintenance operations.

Start one client, check live data and archive recovery, then add other
clients one at a time. Each client needs its own data/configuration and
output destinations. Avoid having a test instance write to your production
database or upload the same feed.

## 6. Upgrades and back-out

Stop the proxy before changing its JAR or runtime image. Back up the current
application, service unit (if any), configuration, token and persistent
archive cache. Never copy a release's default configuration over your live
configuration or delete the archive cache just to upgrade.

On Linux, run the new installer after stopping the service; review any
custom unit/drop-ins separately. It preserves the existing settings and
cache and does not start the service. Alternatively, standard installations
can replace only the stable `/opt/davis-proxy/davis-proxy.jar`. Restart
explicitly and inspect the startup archive recovery and connected clients.

On Windows, extract a new release to a separate directory, copy your backed-up
configuration and state files to the correct locations (preserving any
absolute paths), run `--check-config`, and start the new version. Keep the
previous directory for rollback.

If necessary stop the new proxy, restore the previous app and compatible
configuration/state, then restart. Do not use logger-interval maintenance or
clear the physical logger as a rollback method.

See [README.md](README.md) for troubleshooting, scheduler/clock behaviour,
logger-interval maintenance and detailed installation options.
