# Contributing

## Verification

Run checks from the repository root. Use JDK 21, the Android SDK, Python 3.10+
and Node.js 24. Documentation checks also require the pnpm version in
`docs/package.json` and installed browser-test dependencies.

For full verification, including the R8 release audit and Android 16 emulator
probes, run:

```bash
python3 scripts/verify.py
```

The script uses a compatible test emulator or a disposable AVD. It does not
wipe existing AVDs or install to a connected phone. `--skip-avd`, `--skip-docs`
and `--skip-browser` result in partial verification.

For focused checks:

```bash
./gradlew spotlessApply
./gradlew checkFormatting
./gradlew lint --warning-mode=all
./gradlew :adblock:test :app:testDebugUnitTest :app:testLegacyUnitTest
python3 scripts/ci/test_local.py checks
```

The Gradle pre-commit hooks append `--enable-native-access=ALL-UNNAMED` to
`GRADLE_OPTS` for the launcher, which may run on JDK 24 or newer before starting
the pinned JetBrains JDK 21 daemon. When invoking the wrapper directly with such
a launcher, add the same option to `GRADLE_OPTS` or use JDK 21 instead. This
allows Gradle's native-platform library to load without suppressing Android lint
warnings.

For documentation:

```bash
pnpm -C docs install --frozen-lockfile
pnpm -C docs check
pnpm -C docs typecheck
pnpm -C docs test
pnpm -C docs test:e2e
```

See [docs/README.md](../docs/README.md) for site development.

## Google Play crash and ANR exports

Enable the [Google Play Developer Reporting API](https://developers.google.com/play/developer/reporting/overview)
in your Google Cloud project. Create a service account and invite it in Play
Console with **View app information (read-only)** access to Webview Kiosk.
Save the downloaded service account JSON key as
`.wk-sa-key.json` in the repository root.
This file is ignored by Git. Never commit or share the key.

From the repository root, run:

```bash
python3 scripts/maintenance/export_play_vitals.py
```

The script automatically creates and reuses an isolated Python environment
under `build/play-vitals-venv/` and installs the required packages when they
are missing. The first run requires internet access for the package installation.
No system Python packages are modified.

The exporter uses the Play Store package (`com.nktnet.webview_kiosk`) and finds
the active production release with the highest version code, including any
other version codes in that release. It searches the last 90 days up to the
latest completed UTC hour.

Each export creates a new directory under `build/reports/play-vitals/`, which
is ignored by Git, containing:

- `crash_issues.json` and `anr_issues.json`: grouped issues, affected user
  totals, occurrence counts and a sample report when available.
- `crash_reports.json` and `anr_reports.json`: all available detailed reports
  matching the selected version codes and time range.
- `summary.json`: the selected app, release, UTC time range and file counts.

Once the JSON export is complete, the script also creates a `.tar.gz` archive
next to the export directory and prints its path. The archive contains only
the exported JSON files, including the summary, and never the local
service-account key or Python environment. The original JSON files are kept.

Use `--issues-only` for a smaller diagnostic export, `--since YYYY-MM-DD` or
`--days N` to change the date range, and `--version-code N` (repeatable) to
select exact version codes instead of the latest production release.
`--key` can select a different credentials file.

Reports are limited to telemetry available through the API. Google
deduplicates identical reports, so the number of exported detailed reports
is not the total number of crashes or ANRs. Google also documents that ANRs
from Android 10 and earlier are [only available in Play Console](https://support.google.com/googleplay/android-developer/answer/9859174).

## Android Studio inspections

The root Gradle project marks the website directory (`docs/`) as excluded in
the IDE project model. Sync the project with Gradle to pick up the exclusion. The
`adblock/docs/` documentation remains part of the IDE project.

Use Australian English (`en-AU`) in documentation and user-facing strings.
Select the project-level **WebviewKiosk** profile under **Editor > Inspections**
and again in **Code > Inspect Code**. Use a Git-tracked or Git-ignored-excluding
scope to avoid `.env*`, generated files and local diagnostics.

The profile disables specific noisy HTML and Java inspections and US-English
style suggestions. Grammar and spelling remain enabled for maintained Markdown
only. Disable individual false-positive grammar rules under **Editor > Natural
Languages > Grammar and Style > Rules**. Keep Android Lint and correctness
inspections enabled.

The shared profile treats the Kotlin inspections for multi-dollar strings,
unused declarations, protected members in final classes, destructuring name
mismatches, legacy `Long` time overloads, redundant conditional statements,
redundant suppressions, unnecessary type arguments and unnamed Boolean
literal arguments as errors.
Use square brackets for positional destructuring, multi-dollar interpolation
for literal dollar signs, typed `Duration` values for coroutine timeouts and
delays, and Kotlin property access when Java getters and setters expose a
matching Kotlin property. The Java property-access inspection is an error in
production code but disabled in the shared Kotlin Test Sources scope and the
IDE's Tests scope so explicit Robolectric shadow setters do not need individual
suppressions. The shared scope covers Gradle test source-set paths and split
IDE test modules even when the IDE does not recognise their test roots. If SDK
types prevent a writable property in production, retain the explicit setter and
document a narrowly scoped inspection exception. Keep
Robolectric `@Implementation` methods public in final shadows and document
a narrowly scoped `@Suppress("unused")` when they are invoked only by reflection.

The compiler rejects destructuring name mismatches, and
`./gradlew checkFormatting` also rejects protected members in final classes.
Run **Code > Inspect Code** with the shared profile for the remaining
type-aware IDE inspections, which are not part of Android Lint or Spotless.

## Releases and CI

CI checks are defined in [Android CI](./workflows/tests.yaml) and
[documentation CI](./workflows/docs-ci.yaml). Docs-only changes may skip Android
CI, but release verification runs the full Android checks.

Android CI separately caches Robolectric's instrumented Android runtime JARs
in `~/.m2/repository`. Before the JVM tests start, it verifies each download's
SHA-512 checksum and retrieves missing or damaged artifacts from Google's
Maven Central mirror first. Maven Central is a fallback for artifacts that the
mirror does not yet contain. Both sources receive bounded retries if they fail.
The verified cache is saved before unit tests so later failures do not force
fresh multi-gigabyte downloads. Test assertions are never retried.
When a test adds a new Android SDK level, update `ROBOLECTRIC_SDK_VERSIONS` in
`scripts/android/export_android_test_assets.py` so the prefetch and offline
asset export stay in sync.

The R8 audit can also run independently:

```bash
python3 scripts/r8/r8_audit.py --require-mapping --fail-on-warnings
```

Use a disposable emulator for any `--device` or `--runtime` audit. Audit copied
release APKs with their matching `mapping.txt`. Runtime probes do not replace
manual NFC, external MQTT TLS/WSS and download acceptance tests.
