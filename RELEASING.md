# Public release checklist

The project's original source is GPL-3.0-only. For release downloads, see
`LICENSE`, `COPYRIGHT.txt` and `THIRD-PARTY-NOTICES.txt`. This document
describes the intended distribution workflow; it is not a warranty of legal
compliance and does not replace the applicable licence texts.

## GitHub Actions release process (recommended)

Use the same source repository for the build and release. Do not commit
`target/`, `dist/`, production properties, token files, logger caches, ZIPs or
JVM binaries. The source-controlled `.java-version` pins an exact Eclipse
Temurin 21 update/build (currently 21.0.13.1+2), and the workflow uses the
official GitHub actions pinned to full commit SHAs. Dependabot proposes
action/dependency updates; review them, especially jSerialComm and its source
and notice requirements. Review and update the Temurin pin whenever an
OpenJDK security update is released.

1. Create a public GitHub repository, commit the complete source tree
   (including hidden `.github/` and `.java-version`), and push the main branch.
   Do not push real station data/configuration. Open Actions and ensure
   **Build and test** succeeds on Linux x64, Linux arm64 and Windows x64.
   This workflow tests the project but does not publish anything.
2. Test the code against physical hardware locally. Update `pom.xml` and
   `CHANGELOG.md` for the new version; the tag must match the POM exactly.
3. Commit and push the intended release revision, then tag that commit:

       git tag -a v0.5.3 -m "Davis Proxy 0.5.3"
       git push origin v0.5.3

   Substitute the intended project version. Only a tag push starts
   **Prepare release**. The workflow calls the same three-platform build,
   additionally creating native application images with the pinned JDK.
   It verifies ZIP contents, the manifest/launcher version and config
   validation after extraction, and runs the Linux PTY integration tests
   (including rollover) against the extracted launcher. Windows runs the
   JUnit tests and launcher/config validation, not the Linux-only PTY tests.
4. After all matrix jobs pass, the final job downloads their staged ZIPs.
   Only the x64 Linux job supplies the platform-independent ordinary/source
   archives. Each job supplies one native runtime archive. The final job
   checks metadata and collects the matching official Temurin source archive,
   platform SBOMs, pinned Temurin build recipes and jSerialComm Java/native
   source archives. It generates a source/provenance index and SHA256SUMS.txt.
   Fetch or checksum failures halt the job; no draft is created.
5. The workflow uses the repository's temporary GITHUB_TOKEN with
   `contents: write` only in the draft job. No personal access token or
   repository secret is required. GitHub/repository policies must allow
   this job permission; the build jobs are read-only. GitHub may require
   Actions to be enabled for a new repository.
6. In **Releases**, review the unpublished draft, verify all packages and
   source assets, review exact source coverage (see the sections below),
   and download and smoke-test the packages on their intended platforms.
   Verify the checksums and inspect the release notes. In particular,
   test real serial hardware on each intended proxy-host platform before
   claiming complete hardware support. Do not publish a draft with missing
   corresponding source or unsupported artifacts. Either complete testing
   or remove the unsupported binary, regenerate its checksum list and
   update the notes before publication. Retain matching source for all
   distributed binaries.
7. Click **Publish release** only after you approve the draft. The workflow
   never publishes automatically. Consider enabling immutable releases in
   the repository settings after confirming the workflow; never replace
   published binaries for an existing version. If a fix is needed, publish
   a new version/tag.

If a build fails, review the Actions log and retained JUnit reports. You can
re-run the failed workflow jobs. If draft creation partially succeeded,
review/delete only that unpublished draft before retrying; the workflow
refuses to overwrite an existing release. If source code changes are needed,
use a new version/tag. Never force-move a published tag.

To add a repository-specific status badge, open Actions > Build and test >
Create status badge and copy the generated Markdown into README.md. This
avoids guessing the repository owner/name.

### Expected release assets

For version 0.5.3, the workflow prepares:

- `davis-proxy-0.5.3-release.zip` (standard JAR and installer)
- `davis-proxy-0.5.3-source.zip` (including workflows/build scripts)
- `davis-proxy-0.5.3-runtime-linux-x64.zip`
- `davis-proxy-0.5.3-runtime-linux-arm64.zip`
- `davis-proxy-0.5.3-runtime-windows-x64.zip`
- Matching jSerialComm source, Temurin OpenJDK source, vendor build
  recipes and source/SBOM metadata, plus THIRD-PARTY-SOURCES.md.
- `SHA256SUMS.txt` covering the attached assets (not itself or GitHub's
  automatically generated source snapshots).

The workflow is not a legal compliance certification. Verify exact source
coverage, including any additional incorporated covered components and
platform-specific patches/build materials, manually before publishing.
See the [Adoptium build provenance documentation](https://adoptium.net/docs/slsa).
Local Maven builds do not download corresponding source archives.

## Ordinary executable JAR

Build with a supported OpenJDK 21+ JDK and Maven:

```sh
mvn clean verify -Prelease
java -jar target/davis-proxy.jar --version
```

The JAR includes the project licence and notices plus the exact jSerialComm
2.11.4 upstream licence/attribution files under `META-INF/davis-proxy/`. It does not
include a JVM. The JAR filename stays constant across releases. The release profile also
creates a versioned ZIP with the JAR, default properties, documentation and
Linux installer, plus a separate ZIP of the proxy source. Both ZIPs use the fixed
root directory `davis-proxy/`; the version remains part of the ZIP filename.

When publishing the JAR on a public download page (GPLv3 section 6(d)):

1. Provide the exact proxy source tree for that version, including the POM,
   scripts and other material needed to build and install the application.
   Do not distribute only a link to a moving development branch.
2. Provide the corresponding source of the included jSerialComm version
   (native code and associated build scripts included). The upstream
   release reference for 2.11.4 is:
   https://github.com/Fazecast/jSerialComm/tree/v2.11.4 .
   Verify the source corresponds to the actual distributed Maven binary;
   preserve the complete matching source locally in a release asset, or
   document equivalent, maintained source access next to the binary.
   A Java-only Maven sources JAR is not a substitute for the native source.
   Include any additional required build material. The Apache-2.0 licence
   choice does not remove the need to make the GPLv3 application's complete
   corresponding source available.
3. Retain the licence text, copyright and third-party notices. The
   `LICENSE`, `COPYRIGHT.txt`, `THIRD-PARTY-NOTICES.txt` and `licenses/`
   files are part of the source distribution and embedded in the JAR.
4. Offer these source downloads at no further charge alongside the
   binary download, and keep them available for as long as that release
   is available. The release publisher is responsible for their availability.

A source-only repository that declares the library in the POM does not
itself redistribute the Maven dependency binary.

## Application image with bundled OpenJDK

For a private test or public release candidate:

```sh
mvn clean verify "-Prelease,bundled-runtime"
```

Use an open-source OpenJDK build (for example the OS distribution's OpenJDK,
Eclipse Temurin or Amazon Corretto). Do not use a proprietary Oracle JDK
for public bundles. The profile uses Maven's actual running JDK to create
the runtime; check `mvn -version` and the generated metadata. It does not
automatically certify the JDK licence or obtain the JDK's source.

Build separately for each supported platform and architecture. Keep the
whole `target/distribution/` directory:

- The `DavisProxy` application image and all of its embedded runtime and
  legal notices. The runtime legal path varies by platform, e.g.
  `DavisProxy/lib/runtime/legal/` on Linux or `DavisProxy/runtime/legal/`
  on Windows. Do not strip these files; preserve symlinks where applicable.
- The project licence, copyright, third-party notices, complete jSerialComm
  licence files, README, release instructions and editable proxy properties.
- `BUILD-JDK-INFO.txt` (vendor, version, VM, operating system and architecture)
  and `BUILD-JDK-RELEASE.txt` (a verbatim copy of the build JDK's release
  metadata). These identify the concrete JDK, but are not corresponding
  source themselves.

Before making a runtime bundle public, obtain the exact complete
corresponding source for its JDK build, including any vendor-specific
patches, build/installation scripts and covered components incorporated
into the runtime/launcher. For a distribution-packaged OpenJDK this
generally means the matching source package (including distribution
patches), rather than just an upstream OpenJDK tag. For a vendor build,
use the vendor's matching source release and build material. Verify the
applicable licences and source coverage for that exact binary.

Make the source archive available at the same download location as the
binary release (GPLv2 section 3), alongside the proxy and jSerialComm
corresponding source described above. Hosting the archives together is
preferable to relying on a generic link to a vendor homepage. The JDK's
`lib/src.zip` is normally only Java library sources and is not the complete
corresponding source of the JVM, native code and launcher. Maintain the
matching source for every distributed JDK build. No change to the proxy's
GPLv3-only licence is necessary to bundle the separate GPLv2+CPE runtime.

For example, the public release assets could be arranged as:

```text
davis-proxy.jar
davis-proxy-<version>-source.zip
jSerialComm-2.11.4-corresponding-source.tar.gz
davis-proxy-<version>-runtime-linux-x64.zip
<exact-vendor-jdk-build>-corresponding-source.tar.gz
```

Repeat the matching OpenJDK source provision for other platform bundles
if their vendor/build/source differs. Maven generates the proxy source, ordinary release and runtime ZIPs; matching
third-party source assets must be obtained separately for manual local builds.
The GitHub release workflow stages them as described above; the final
source-coverage review remains mandatory. Check that the archives contain
complete source and build materials, not just matching filenames. Do not
publish a bundled binary until its corresponding source is available.

The bundled-runtime profile creates a ZIP using native zip -y on Unix to
preserve permissions and symbolic links; unpack with unzip. On Windows it
uses Ant ZIP. A tar archive preserving permissions and symlinks is also suitable on Unix. Test the native launcher and verify the notices and source links
before publishing. Do not include local credentials, a production-specific
proxy.properties file or a live station's archive-cache.bin in a release.

## Licence references

- GNU GPLv3, sections 4–6: https://www.gnu.org/licenses/gpl-3.0.html
- GNU GPLv2, section 3: https://www.gnu.org/licenses/old-licenses/gpl-2.0.html
- OpenJDK GPLv2 with Classpath Exception: https://openjdk.org/legal/gplv2+ce.html
- Apache License 2.0, section 4: https://www.apache.org/licenses/LICENSE-2.0
