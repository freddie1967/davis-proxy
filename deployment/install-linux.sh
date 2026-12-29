#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
# SPDX-License-Identifier: GPL-3.0-only
set -euo pipefail
umask 027
die(){ echo "ERROR: $*" >&2; exit 1; }
[[ $(uname -s) == Linux ]] || die "This installer is for Linux with systemd."
[[ $EUID == 0 ]] || die "Run via sudo after reviewing deployment/install.conf."
command -v systemctl >/dev/null || die "systemd is required."
base=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
settings="$base/deployment/install.conf"
[[ -f "$settings" ]] || die "Missing installer configuration."
service_user=davisproxy
serial_group=dialout
# Parse a small, explicitly allowed set of fields. Never source a config as shell code.
while IFS= read -r line || [[ -n $line ]]; do
    line=${line%$'\r'}
    [[ -z $line || $line == \#* ]] && continue
    case "$line" in
        service.user=*) service_user=${line#*=};;
        serial.group=*) serial_group=${line#*=};;
        *) die "Unrecognised install.conf setting: $line";;
    esac
done < "$settings"
[[ $service_user =~ ^[a-z_][a-z0-9_-]{0,30}$ && $service_user != root ]] || die "Invalid or privileged service user."
[[ $serial_group =~ ^[a-z_][a-z0-9_-]{0,30}$ && $serial_group != root ]] || die "Invalid serial group."
getent group "$serial_group" >/dev/null || die "Serial group $serial_group does not exist; check the device ownership."
if systemctl is-active --quiet davis-proxy.service; then
    die "Stop davis-proxy.service first. This installer never stops or starts it."
fi
existing_user=$(systemctl show davis-proxy.service -p User --value 2>/dev/null || true)
if [[ -n $existing_user && $existing_user != "$service_user" ]]; then
    die "Existing unit uses $existing_user. Match install.conf or migrate the account manually."
fi
app=/opt/davis-proxy
etc=/etc/davis-proxy
state=/var/lib/davis-proxy
unit=/etc/systemd/system/davis-proxy.service
for dir in "$app" "$etc" "$state"; do
    [[ ! -L $dir ]] || die "Refusing symbolic-link directory $dir"
    [[ ! -e $dir || -d $dir ]] || die "$dir is not a directory"
done
# Select the executable supplied by the release archive.
if [[ -x "$base/DavisProxy/bin/DavisProxy" ]]; then
    launcher="$app/DavisProxy/bin/DavisProxy"
    bundled=true
    "$base/DavisProxy/bin/DavisProxy" --version >/dev/null || die "Bundled Java launcher cannot run on this machine."
elif [[ -f "$base/davis-proxy.jar" ]]; then
    launcher="/usr/bin/java -jar $app/davis-proxy.jar"
    bundled=false
    [[ -x /usr/bin/java ]] || die "Install OpenJDK 21 or later, or use a bundled runtime release."
    /usr/bin/java -jar "$base/davis-proxy.jar" --version >/dev/null || die "Java 21 or later is required."
else
    die "Neither the release JAR nor the bundled runtime image was found."
fi
if ! id "$service_user" >/dev/null 2>&1; then
    useradd --system --user-group --no-create-home --home-dir "$state" --shell /usr/sbin/nologin "$service_user"
fi
[[ $(id -u "$service_user") != 0 ]] || die "Refusing UID 0."
service_group=$(id -gn "$service_user")
[[ $service_group =~ ^[a-z_][a-z0-9_-]{0,30}$ && $service_group != root ]] || die "Unsafe primary group."
usermod -a -G "$serial_group" "$service_user"
# Do not alter existing configuration/cache ownership or overwrite their contents.
# The program directory and systemd unit are root-controlled.
if [[ -d $app ]]; then
    [[ $(stat -c '%u' "$app") == 0 ]] || die "Existing $app must be root-owned; migrate it manually."
    chmod 0755 "$app"
else
    install -d -o root -g root -m 0755 "$app"
fi
# A new private configuration directory is service-owned so the authenticated
# editor can atomically replace its properties file. Never chmod/chown an existing one.
if [[ ! -d $etc ]]; then install -d -o "$service_user" -g "$service_group" -m 0750 "$etc"; fi
if [[ ! -d $state ]]; then install -d -o "$service_user" -g "$service_group" -m 0750 "$state"; fi
runuser -u "$service_user" -- test -w "$state" || die "Service user cannot write $state; review its ownership."
if [[ -e "$etc/proxy.properties" || -L "$etc/proxy.properties" ]]; then
    runuser -u "$service_user" -- test -r "$etc/proxy.properties" || die "Service user cannot read existing properties."
fi

# Stage application files under the root-owned application directory.
stage=$(mktemp -d "$app/.install.XXXXXXXX")
trap 'rm -rf -- "$stage"' EXIT
if $bundled; then
    cp -a --no-preserve=ownership "$base/DavisProxy" "$stage/DavisProxy"
    if [[ -e "$app/DavisProxy" || -L "$app/DavisProxy" ]]; then
        [[ -d "$app/DavisProxy" && ! -L "$app/DavisProxy" ]] || die "Unsafe existing image path."
        mv -T "$app/DavisProxy" "$stage/previous-image"
    fi
    if ! mv -T "$stage/DavisProxy" "$app/DavisProxy"; then
        [[ ! -d "$stage/previous-image" ]] || mv -T "$stage/previous-image" "$app/DavisProxy"
        die "Unable to install image."
    fi
else
    install -m 0644 "$base/davis-proxy.jar" "$stage/davis-proxy.jar"
    mv -Tf "$stage/davis-proxy.jar" "$app/davis-proxy.jar"
fi
# Documentation and licence files stay beside the application.
for name in README.md QUICKSTART.md CHANGELOG.md RELEASING.md LICENSE COPYRIGHT.txt THIRD-PARTY-NOTICES.txt BUILD-JDK-INFO.txt BUILD-JDK-RELEASE.txt; do
    if [[ -f "$base/$name" ]]; then
        install -m 0644 "$base/$name" "$stage/$name"
        mv -Tf "$stage/$name" "$app/$name"
    fi
done
if [[ -d "$base/licenses" ]]; then
    [[ ! -e "$app/licenses" || ( -d "$app/licenses" && ! -L "$app/licenses" ) ]] || die "Unsafe licences path."
    cp -a --no-preserve=ownership "$base/licenses" "$stage/licenses"
    if [[ -d "$app/licenses" ]]; then mv -T "$app/licenses" "$stage/previous-licenses"; fi
    mv -T "$stage/licenses" "$app/licenses"
fi
if [[ ! -e "$etc/proxy.properties" && ! -L "$etc/proxy.properties" ]]; then
    # Create without root following a symlink in a potentially group-writable directory.
    sed -e 's|^archive.cache.file=.*|archive.cache.file=/var/lib/davis-proxy/archive-cache.bin|' \
        -e 's|^web.token-file=.*|web.token-file=/var/lib/davis-proxy/web-token|' "$base/proxy.properties" > "$stage/proxy.properties"
    chmod 0640 "$stage/proxy.properties"
    # Use the service account, not root, to create files inside its own directories.
    if [[ $(stat -c '%u:%a' "$etc") == 0:750 ]]; then
        # Root-owned, not writable by the service or other non-root users.
        install -o "$service_user" -g "$service_group" -m 0640 "$stage/proxy.properties" "$etc/proxy.properties"
    else
        runuser -u "$service_user" -- sh -c 'set -C; umask 027; cat > "$1"' sh "$etc/proxy.properties" < "$stage/proxy.properties" ||
            die "Cannot safely create configuration; create it manually."
    fi
else
    echo "Preserving existing $etc/proxy.properties"
fi
if ! runuser -u "$service_user" -- test -w "$etc"; then
    echo "Existing config directory is not service-writable; see README before enabling browser edits."
fi
# Generate a unique random management password only if none exists. The service user creates it.
if [[ ! -e "$state/web-token" && ! -L "$state/web-token" ]]; then
    runuser -u "$service_user" -- sh -c 'set -C; umask 077; od -An -N32 -tx1 /dev/urandom | tr -d " \n" > "$1"' sh "$state/web-token"
fi
# Do not follow a symlink at the systemd unit destination: rename a staged regular file.
sed -e "s|^User=.*|User=$service_user|" -e "s|^Group=.*|Group=$service_group|" \
    -e "s|^SupplementaryGroups=.*|SupplementaryGroups=$serial_group|" \
    -e "s|^ExecStart=.*|ExecStart=$launcher $etc/proxy.properties|" \
    "$base/deployment/davis-proxy.service" > "$stage/davis-proxy.service"
install -m 0644 "$stage/davis-proxy.service" "$unit.new"
mv -Tf "$unit.new" "$unit"
systemctl daemon-reload
echo "Files installed. Existing configuration and archive cache were not reset."
echo "Review $etc/proxy.properties and the serial device permissions."
echo "When ready: sudo systemctl enable --now davis-proxy"
echo "Management: http://127.0.0.1:8088/ (username admin; default fresh installation)"
echo "Password: sudo cat $state/web-token"
echo "Management instructions: $app/README.md"
