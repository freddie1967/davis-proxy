#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
# SPDX-License-Identifier: GPL-3.0-only
"""Validate, smoke-test and assemble the tagged GitHub release; stdlib only.

Ordinary CI never needs a station. On Linux the PTY smoke tests use a simulated
console; on Windows the unit tests and extracted launcher checks run without
hardware. Source acquisition is deliberately separate from the Maven build.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parent.parent
TARGET = ROOT / "target"
DIST = ROOT / "dist"
NS = {"m": "http://maven.apache.org/POM/4.0.0"}
PLATFORMS = (("linux", "x64"), ("linux", "arm64"), ("windows", "x64"))
# Update this pair deliberately if the POM dependency changes. This tag's
# upstream repository has Java and native C sources and the build Makefiles.
JSERIAL_VERSION = "2.11.4"
JSERIAL_COMMIT = "743aa119c83e3b503ba1906604bb782b67f080c1"
DOCS = ("LICENSE", "COPYRIGHT.txt", "THIRD-PARTY-NOTICES.txt", "README.md",
        "QUICKSTART.md", "CHANGELOG.md", "RELEASING.md", "proxy.properties",
        "licenses/jSerialComm/LICENSE-APACHE-2.0",
        "deployment/install-linux.sh", "deployment/install.conf",
        "deployment/davis-proxy.service")


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def pom():
    return ET.parse(ROOT / "pom.xml").getroot()


def version():
    v = pom().findtext("m:version", namespaces=NS)
    require(v is not None and re.fullmatch(r"\d+\.\d+\.\d+", v),
            "Release requires a numeric X.Y.Z POM version")
    return v


def jdk_version():
    v = (ROOT / ".java-version").read_text().strip()
    require(re.fullmatch(r"21\.\d+\.\d+(?:\.\d+)?\+\d+", v),
            "Pin an exact Temurin 21 update and build in .java-version")
    return v


def check_tag(required=False):
    tag = os.environ.get("RELEASE_TAG", "")
    require(not required or tag, "RELEASE_TAG must be set")
    require(not tag or tag == "v" + version(),
            "Git tag must match pom.xml: expected v" + version())
    dep = next((d for d in pom().findall("m:dependencies/m:dependency", NS)
                if d.findtext("m:artifactId", namespaces=NS) == "jSerialComm"), None)
    require(dep is not None and dep.findtext("m:version", namespaces=NS) == JSERIAL_VERSION,
            "Update the pinned jSerialComm corresponding source for this dependency")


def parse_release(content):
    return dict((k, v.strip('"')) for line in content.splitlines()
                if "=" in line for k, v in [line.split("=", 1)])


def check_jdk(meta, plat, arch):
    require(meta.get("IMPLEMENTOR") == "Eclipse Adoptium" and
            meta.get("SEMANTIC_VERSION") == jdk_version() and
            meta.get("JAVA_RUNTIME_VERSION", "").removesuffix("-LTS") == jdk_version(),
            "JDK must be the exact Eclipse Temurin build pinned in .java-version")
    aliases = {"x64": {"amd64", "x86_64", "x64"},
               "arm64": {"aarch64", "arm64"}}
    require(meta.get("OS_ARCH", "").lower() in aliases[arch] and
            meta.get("OS_NAME", "").lower().startswith(plat),
            f"JDK does not match {plat}-{arch}")
    require(meta.get("SOURCE_REPO") == "https://github.com/adoptium/jdk21u.git" and
            meta.get("BUILD_SOURCE_REPO") == "https://github.com/adoptium/temurin-build.git" and
            re.fullmatch(r"git:[0-9a-f]{40}", meta.get("BUILD_SOURCE", "")),
            "Missing exact OpenJDK/Temurin build source metadata")


def run(*args, **kwargs):
    print("+", *args, flush=True)
    return subprocess.run([str(x) for x in args], check=True, timeout=kwargs.pop("timeout", 300), **kwargs)


def check(plat, arch):
    check_tag()
    java_home = os.environ.get("JAVA_HOME")
    require(java_home, "JAVA_HOME must point to the pinned Temurin JDK")
    check_jdk(parse_release((Path(java_home) / "release").read_text()), plat, arch)
    print("Validated project", version(), "and Temurin", jdk_version(), plat, arch)


def names():
    prefix = "davis-proxy-" + version()
    return prefix + "-release.zip", prefix + "-source.zip"


def runtime_name(plat, arch):
    return f"davis-proxy-{version()}-runtime-{plat}-{arch}.zip"


def inspect_zip(path, required, root=""):
    with zipfile.ZipFile(path) as z:
        entries = set(z.namelist())
        require(all(root + f in entries for f in required),
                f"Missing required files in {path.name}: "
                + ", ".join(f for f in required if root + f not in entries))
        require(all(not name.startswith(("/", "\\")) and ".." not in Path(name).parts
                    for name in entries), f"Unsafe ZIP entries in {path.name}")
        require(not any(Path(n).name in {"web-token", "archive-cache.bin", "proxy.properties.bak"}
                        for n in entries), f"State or secrets found in {path.name}")
        require(z.testzip() is None, f"CRC failure in {path.name}")
        if root:
            require(all(n.startswith(root) for n in entries), f"Unexpected top-level path in {path.name}")
        # Ensure the shipped properties are exactly the source-controlled template.
        if root + "proxy.properties" in entries:
            require(z.read(root + "proxy.properties") == (ROOT / "proxy.properties").read_bytes(),
                    f"Modified configuration shipped in {path.name}")


def unpack(path, dest):
    # Linux requires the ZIP's executable modes and symbolic links (jpackage).
    if os.name == "nt":
        with zipfile.ZipFile(path) as z:
            z.extractall(dest)
    else:
        run("unzip", "-q", path, "-d", dest)


def check_launcher(command, folder):
    result = run(*command, "--version", cwd=folder, capture_output=True, text=True)
    require(result.stdout.strip() == "Davis proxy " + version(),
            f"Wrong executable version: {result.stdout!r}")
    print(result.stdout.strip(), flush=True)
    run(*command, "--check-config", folder / "proxy.properties", cwd=folder)


def pty_tests(mode, executable):
    if sys.platform.startswith("linux"):
        for flags in (("--clock-sync", "--maintenance", "--persistent-cache", "--archive-catch-up"),
                      ("--archive-rollover",)):
            run(sys.executable, ROOT / "scripts/pty-smoke-test.py", mode, executable, *flags,
                cwd=ROOT, timeout=400)


def stage(plat, arch, runtime, smoke=True):
    check(plat, arch)
    out = TARGET / "release-assets"
    if out.exists():
        shutil.rmtree(out)
    out.mkdir()
    ordinary, source = names()
    inspect_zip(TARGET / ordinary, (*DOCS, "davis-proxy.jar"), root="davis-proxy/")
    inspect_zip(TARGET / source, (*DOCS, "pom.xml", ".java-version", ".gitignore",
                ".github/workflows/build.yml", ".github/workflows/release.yml",
                ".github/dependabot.yml", "scripts/release-tools.py",
                "scripts/pty-smoke-test.py",
                "src/main/resources/web/app.js"), root="davis-proxy/")
    with tempfile.TemporaryDirectory(prefix="davis-package-") as tmp:
        dest = Path(tmp)
        unpack(TARGET / ordinary, dest)
        folder = dest / "davis-proxy"
        jar = folder / "davis-proxy.jar"
        check_launcher(["java", "-jar", jar], folder)
        # The same tests exercise the extracted standalone JAR on ordinary CI,
        # and the extracted bundled launcher on the native release runners.
        if not runtime and smoke:
            pty_tests("--jar", jar)
    # Release assembly uses just one canonical copy of the platform-neutral
    # distributions. All CI jobs may retain their own copy for inspection.
    if not runtime or (plat, arch) == ("linux", "x64"):
        for name in (ordinary, source):
            shutil.copyfile(TARGET / name, out / name)
    if runtime:
        name = runtime_name(plat, arch)
        launch = "DavisProxy/DavisProxy.exe" if plat == "windows" else "DavisProxy/bin/DavisProxy"
        legal_prefix = "DavisProxy/runtime/legal/" if plat == "windows" else "DavisProxy/lib/runtime/legal/"
        inspect_zip(TARGET / name, (*DOCS, "BUILD-JDK-RELEASE.txt", "BUILD-JDK-INFO.txt", launch))
        with zipfile.ZipFile(TARGET / name) as z:
            require(any(n.startswith(legal_prefix) and n.endswith("/LICENSE") for n in z.namelist()),
                    "Missing runtime legal notices")
            check_jdk(parse_release(z.read("BUILD-JDK-RELEASE.txt").decode()), plat, arch)
        with tempfile.TemporaryDirectory(prefix="davis-runtime-") as tmp:
            folder = Path(tmp)
            unpack(TARGET / name, folder)
            launcher = folder / launch
            check_launcher([launcher], folder)
            if smoke:
                pty_tests("--launcher", launcher)
        shutil.copyfile(TARGET / name, out / name)
    print("Staged:", ", ".join(p.name for p in sorted(out.iterdir())), flush=True)


def digest(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def fetch(url, dest):
    run("curl", "--fail", "--silent", "--show-error", "--location",
        "--proto", "=https", "--proto-redir", "=https", "--retry", "3",
        "--connect-timeout", "15", "--max-time", "240", "--output", dest, url, timeout=300)
    require(dest.is_file() and dest.stat().st_size > 0, f"Empty download: {url}")


def fetch_asset(assets, name, dest):
    asset = assets.get(name)
    require(asset and re.fullmatch(r"sha256:[0-9a-f]{64}", asset.get("digest") or ""),
            f"Missing published SHA-256 for {name}")
    path = dest / name
    fetch(asset["browser_download_url"], path)
    require(digest(path) == asset["digest"].split(":", 1)[1], f"Upstream checksum mismatch: {name}")
    return path


def inspect_tar(path, suffixes):
    # No source archive is extracted on the release runner.
    found = set()
    with tarfile.open(path, "r:gz") as t:
        for m in t:
            for suffix in suffixes:
                if m.isfile() and m.name.endswith("/" + suffix):
                    found.add(suffix)
    require(found == set(suffixes), f"Incomplete upstream source archive: {path.name}")


def collect_sources(dest, metadata):
    """Stage exact upstream source, build recipes and provenance for review."""
    jdk = jdk_version()
    jdk_tag = "jdk-" + jdk
    jdk_filever = jdk.replace("+", "_")
    release_repo = "https://github.com/adoptium/temurin21-binaries"
    release_api = "https://api.github.com/repos/adoptium/temurin21-binaries/releases/tags/" + jdk_tag.replace("+", "%2B")
    with tempfile.TemporaryDirectory() as tmp:
        release_json = Path(tmp) / "release.json"
        fetch(release_api, release_json)
        release = json.loads(release_json.read_text())
    require(release.get("tag_name") == jdk_tag and not release.get("prerelease"),
            "Upstream Temurin release is not the pinned GA tag")
    assets = {a["name"]: a for a in release["assets"]}
    source_name = f"OpenJDK21U-jdk-sources_{jdk_filever}.tar.gz"
    source = fetch_asset(assets, source_name, dest)
    inspect_tar(source, ["make/Init.gmk", "src/hotspot/share/runtime/java.cpp",
                         "src/java.base/share/classes/java/lang/Object.java"])
    fetch_asset(assets, source_name + ".json", dest)
    checksum = fetch_asset(assets, source_name + ".sha256.txt", dest)
    require(checksum.read_text().split()[0].lower() == digest(source),
            "Temurin source checksum file disagrees with downloaded source")
    build_commits = set()
    source_commits = set()
    for (plat, arch), meta in metadata.items():
        vendor_arch = "aarch64" if arch == "arm64" else "x64"
        name = f"OpenJDK21U-sbom_{vendor_arch}_{plat}_hotspot_{jdk_filever}.json"
        data = json.loads(fetch_asset(assets, name, dest).read_text())
        jdk_component = next((c for c in data.get("components", []) if c["name"] == "JDK Component"), None)
        require(jdk_component is not None and jdk_component.get("version", "").removesuffix("-LTS") == jdk,
                f"Missing matching JDK component in {name}")
        props = {p["name"]: p["value"] for p in jdk_component.get("properties", [])}
        commit = props.get("OpenJDK Source Commit", "").rsplit("/", 1)[-1]
        require(re.fullmatch(r"[0-9a-f]{40}", commit) and
                meta.get("SOURCE", "").startswith(".:git:") and
                commit.startswith(meta["SOURCE"].removeprefix(".:git:")),
                f"SBOM source commit disagrees with packaged JDK: {name}")
        source_commits.add(commit)
        build_commit = meta["BUILD_SOURCE"].removeprefix("git:")
        require(props.get("Temurin Build Ref") ==
                f"https://github.com/adoptium/temurin-build/commit/{build_commit}",
                f"SBOM build commit disagrees with packaged JDK: {name}")
        build_commits.add(build_commit)
    require(len(source_commits) == 1, "Different JDK source commits; review and collect each independently")
    # The vendor source archive and build recipes are kept as separate assets.
    for commit in sorted(build_commits):
        path = dest / f"temurin-build-{commit}-source.tar.gz"
        fetch(f"https://github.com/adoptium/temurin-build/archive/{commit}.tar.gz", path)
        inspect_tar(path, ["README.md", "makejdk-any-platform.sh"])
    serial_src = dest / f"jSerialComm-{JSERIAL_VERSION}-corresponding-source.tar.gz"
    fetch(f"https://github.com/Fazecast/jSerialComm/archive/{JSERIAL_COMMIT}.tar.gz", serial_src)
    inspect_tar(serial_src, ["Makefile", "src/main/c/Posix/SerialPort_Posix.c",
                            "src/main/c/Windows/SerialPort_Windows.c",
                            "src/main/java/com/fazecast/jSerialComm/SerialPort.java"])
    index = [
        "# Third-party corresponding source and build provenance", "",
        f"Proxy source: davis-proxy-{version()}-source.zip (the tagged project).",
        f"jSerialComm {JSERIAL_VERSION}: https://github.com/Fazecast/jSerialComm/tree/{JSERIAL_COMMIT}",
        f"Temurin {jdk}: {release_repo}/releases/tag/{jdk_tag.replace('+', '%2B')}",
        f"OpenJDK source commit: https://github.com/adoptium/jdk21u/commit/{next(iter(source_commits))}",
        "", "Exact Temurin build recipe commits:",
        *[f"- https://github.com/adoptium/temurin-build/tree/{c}" for c in sorted(build_commits)],
        "", "Archives and vendor SBOMs are attached. Verify their completeness for the",
        "distributed runtime/launcher and any incorporated covered components before publishing.",
        "See RELEASING.md for the publisher's manual licence and source-coverage review.",
    ]
    (dest / "THIRD-PARTY-SOURCES.md").write_text("\n".join(index) + "\n")


def assemble():
    check_tag(required=True)
    staged, dest = DIST / "staged", DIST / "assets"
    require(not dest.exists(), "Use a clean dist/assets directory")
    dest.mkdir(parents=True)
    ordinary, source = names()
    metadata = {}
    for plat, arch in PLATFORMS:
        folder = staged / f"packages-{plat}-{arch}"
        expected = {runtime_name(plat, arch)}
        if (plat, arch) == ("linux", "x64"):
            expected.update((ordinary, source))
        require(folder.is_dir() and {p.name for p in folder.iterdir()} == expected,
                f"Missing or unexpected staged files for {plat}-{arch}")
        for name in expected:
            shutil.copyfile(folder / name, dest / name)
        with zipfile.ZipFile(dest / runtime_name(plat, arch)) as z:
            meta = parse_release(z.read("BUILD-JDK-RELEASE.txt").decode())
            check_jdk(meta, plat, arch)
            metadata[(plat, arch)] = meta
    collect_sources(dest, metadata)
    with (dest / "SHA256SUMS.txt").open("w", newline="\n") as out:
        for path in sorted(dest.iterdir()):
            if path.name != "SHA256SUMS.txt":
                out.write(f"{digest(path)}  {path.name}\n")
    changelog = (ROOT / "CHANGELOG.md").read_text()
    match = re.search(r"^## " + re.escape(version()) + r"(?:\s|$).*?$(.*?)(?=^## |\Z)",
                      changelog, flags=re.MULTILINE | re.DOTALL)
    require(match, "Add release notes to CHANGELOG.md for " + version())
    # Keep only the current release's heading and bullet list.
    section = match[0].strip()
    notes = section + "\n\n" + (
        "Choose the standard release ZIP if Java 21+ is installed, or the matching runtime ZIP "
        "for Linux x64, Linux arm64 or Windows x64. See QUICKSTART.md and README.md inside the ZIP. "
        "Verify SHA256SUMS.txt before installing. The corresponding source and vendor build "
        "information are provided alongside the binaries.\n"
    )
    (DIST / "release-notes.md").write_text(notes)
    print("Draft assets ready:", *sorted(p.name for p in dest.iterdir()), sep="\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    for cmd in ("check", "stage"):
        p = sub.add_parser(cmd)
        p.add_argument("--platform", choices=("linux", "windows"), required=True)
        p.add_argument("--arch", choices=("x64", "arm64"), required=True)
        if cmd == "stage":
            p.add_argument("--runtime", action="store_true")
    sub.add_parser("assemble")
    a = parser.parse_args()
    if a.command == "assemble":
        assemble()
    elif a.command == "check":
        check(a.platform, a.arch)
    else:
        stage(a.platform, a.arch, a.runtime)


if __name__ == "__main__":
    main()
