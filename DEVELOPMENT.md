# Development

The reproducible development environment uses mise. The setup script currently
supports Linux x86_64; other platforms need a compatible Android SDK and JDK setup.

## Setup

Install mise, Bash, Git, curl, unzip and tar using your platform's package manager,
then run:

```sh
./dev setup
./dev check
```

Version pins live in `mise.toml`. Tool binaries, SDK data and build caches stay
under ignored `.toolchains/`. Setup accepts the Android SDK licenses and does
not replace existing tool installations implicitly.

Java 17 runs Gradle. Java 21 runs JVM tests that load Quartz crypto classes;
this does not change the shipped app's Java target.

## Commands

| Command | Purpose |
| --- | --- |
| `./dev` | Open the project shell |
| `./dev -- COMMAND` | Run a command in the project environment |
| `./dev doctor` | Inspect local toolchain and signing configuration |
| `./dev check` | Run JVM tests, lint, minified release, benchmark compilation and Python tests |
| `./dev tooling:test` | Test local launch guards without a device or Android SDK |
| `./dev privacy` | Check staged and publishable working files for private metadata |
| `./dev privacy:secrets` | Scan local Git history for secrets with redacted output |
| `./dev build` | Build the minified release APK |
| `./dev debug` | Build the separate development app |
| `./dev devices` | List connected Android devices |
| `./dev install` | Build and update release in place |
| `./dev install:debug` | Build and install the separate development app |

The debug app uses `com.unsilence.app.dev`, allowing it to coexist with release.
The local build gate does not require a phone. Benchmark compilation is not a
device performance measurement.

## Private relay transport

Private onion rooms use the Tor transport through a dedicated OkHttp WebSocket.
Loopback and Tailscale rooms use Java-WebSocket 1.6.0 and SLF4J API 2.0.13 without
a logging provider. The app checks both JARs against SHA-256 pins before building.
When updating either dependency, review its [notice](app/src/main/assets/notices/),
version constraint and checksum together. Both MIT notices ship in the APK.

## Open-source notices

The [offline catalogue](app/src/main/assets/notices/third-party.json) lists
runtime libraries, credits and source locations. The release build checks its
coordinates against Gradle, verifies the pinned native inputs and rejects
missing notice text. It warns about stale Android entries. You can also run
the check on its own.

```sh
./dev -- ./gradlew :app:verifyReleaseNotices
```

When updating a dependency, review its published licence, bundled code and
assets, including any NOTICE files inside AARs and JARs. Add or edit the
library record using its exact coordinate. Keep source links specific to the
shipped material where required. Reuse an existing text only if it preserves
all applicable credits. Keep the two separate transport notices in sync.

After rebuilding the native libraries, compare the catalogue with the normal
dependencies for all four targets using the local Cargo cache. Update any
changed licences, including bundled C code and the Rust standard library.
The following command prints the new native fingerprints once the crate list
matches. Review those changes before updating the catalogue's `native` field.

```sh
./dev -- python3 tools/dev/verify_notices.py --review-native
```

## Native Tor library

The Arti bridge uses the Android API 26 NDK toolchain. On Linux x86_64 the following commands provision the pinned Rust compiler, Android target libraries and NDK, then build all four Android ABIs.

```sh
./dev -- python3 native/tor/provision.py
./dev -- python3 native/tor/build.py
```

The build reads `native/tor/Cargo.lock` with Cargo's `--locked` flag. It prints the JNI library directory under `.toolchains/tor-native/`. On subsequent builds it checks each library against the fingerprints in `native/tor/libraries.sha256.json` before reusing it. Pass `--offline` once Cargo has cached the dependencies. All generated native libraries stay outside Git.

## Device access and signing

Enable USB debugging, connect a data-capable cable, and authorize the computer.
Configure USB permissions using your platform's Android tooling documentation.
ADB must report the device as authorized; do not run ADB as root.

Local release and benchmark builds currently use the locally generated
development key. They are not publisher-signed release artifacts. Keep keys
private and backed up. An installed app can only be updated with a compatible
signing key; stop on a mismatch. Do not uninstall or clear app data automatically.

## Validation

Unit tests, lint and builds do not validate real scrolling, navigation or media
behavior. Runtime changes also need human validation on a device. Do not publish,
react, pay, change accounts or weaken device security settings for automated tests.

Lint runs in separate worker processes to avoid sharing its Kotlin analysis state
with the long-lived Gradle daemon. All source sets and checks remain enabled.

Account-free rendered tests use the separate debug app. Offline minified crypto
coverage uses `ReleaseCryptoTest` with `-PvalidationBuildType=release`; a debug pass
does not establish release-shrinker correctness.

Baseline-profile generation uses the non-minified `baselineProfile` variant;
performance measurements use the release-like `benchmark` variant. Generation
requires ART JIT profiling and a populated feed. An empty output is not a measured
profile. Use a suitable test device or the optional isolated emulator:

```sh
./dev profile:emulator:setup
./dev profile:emulator
```

The emulator requires host KVM access. Disposable test-identity provisioning is
restricted to that isolated emulator and must never run on a personal device.

An optional `.toolchains/profile-emulator-preflight` executable can enforce a
checkout's local maintenance policy before the emulator starts. An absent hook
allows launch. If present, it must be a readable, executable regular file with a
valid interpreter or executable format; symlinks and special files block launch.
The hook runs from the project root with the project environment and must exit
zero to allow launch. Configuration errors must produce a nonzero exit status;
failed checks, signals and execution errors prevent the emulator from starting.
Scripts should explicitly propagate failures and bound any waits they perform.
Keep the hook, its configuration and evidence in ignored `.toolchains/` paths.
The hook's result reflects its own checks; the launcher does not independently
certify the emulator's state. `./dev tooling:test` exercises this launch boundary
using temporary files and stub commands.

## Local-only information

Keep personal setup notes in ignored `*.local.md` files, configuration overrides
in `mise.local.toml`, and logs, screenshots, traces and build evidence under
`.toolchains/`. Do not commit device identifiers, personal paths, installation
histories, signing keys or raw diagnostic output. Review staged changes before
committing; ignore rules do not protect files that are already tracked.

The build gate includes a privacy metadata check. See
[privacy checks and local commit hooks](tools/privacy/README.md) for secret
scanning, machine-specific denylisting and protection of staged contents.
