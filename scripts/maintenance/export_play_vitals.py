#!/usr/bin/env python3
"""Export Webview Kiosk's Google Play crash and ANR issues and reports.

Python 3.10+. Run from the repository root:
    python3 scripts/maintenance/export_play_vitals.py

The script creates and reuses its own Python virtual environment and installs
missing dependencies automatically. It writes JSON files and a .tar.gz archive.

The service account needs View app information (read-only) for the app.
Enable the Google Play Developer Reporting API in its Google Cloud project.

Store the private JSON key as .wk-sa-key.json in the
repository root. The script never exports credentials.
By default, export the active Play Store production release with the greatest
version code, including all its version codes, for the last 90 days.
Use --help for manual version codes, date ranges and smaller issue-only exports.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import tarfile
import tempfile
from contextlib import contextmanager
from datetime import date, datetime, time, timedelta, timezone
from pathlib import Path
from typing import Any, Callable, Iterable, Iterator, TextIO

BASE_URL = "https://playdeveloperreporting.googleapis.com/v1beta1"
SCOPE = "https://www.googleapis.com/auth/playdeveloperreporting"
ROOT = Path(__file__).resolve().parents[2]
DEFAULT_KEY = ROOT / ".wk-sa-key.json"
DEFAULT_OUTPUT = ROOT / "build/reports/play-vitals"
VENV_DIR = ROOT / "build/play-vitals-venv"
DEPENDENCY = "google-auth[requests]"
# The Play Store branch retains the original package name.
DEFAULT_PACKAGE = "com.nktnet.webview_kiosk"
UTC = timezone.utc
JsonObject = dict[str, Any]
Fetch = Callable[[str, JsonObject], JsonObject]

# Check imports in a fresh interpreter and distinguish missing dependencies
# from an unusable environment. Never install into a non-virtual environment.
MISSING_DEPENDENCIES = 3
DEPENDENCY_PROBE = """
from pathlib import Path
import sys

prefix = Path(sys.prefix).resolve()
if prefix != Path(sys.argv[1]).resolve() or prefix == Path(sys.base_prefix).resolve():
    sys.exit(2)

try:
    from google.auth.exceptions import GoogleAuthError
    from google.auth.transport.requests import AuthorizedSession
    from google.oauth2.service_account import Credentials
    from requests.adapters import HTTPAdapter
    from requests.exceptions import RequestException
    from urllib3.util.retry import Retry
except ImportError:
    sys.exit(3)
"""


class ExportError(Exception):
    """An error that can be reported without exposing credentials."""


def positive_int(value: str) -> int:
    try:
        number = int(value)
    except ValueError:
        raise argparse.ArgumentTypeError("must be a positive integer") from None
    if number <= 0:
        raise argparse.ArgumentTypeError("must be a positive integer")
    return number


def utc_date(value: str) -> date:
    try:
        return date.fromisoformat(value)
    except ValueError:
        raise argparse.ArgumentTypeError("expected YYYY-MM-DD (UTC)") from None


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument(
        "--key", type=Path, default=DEFAULT_KEY,
        help=f"service-account JSON key (default: {DEFAULT_KEY.name} in the repository root)",
    )
    parser.add_argument("--package", default=DEFAULT_PACKAGE,
                        help=f"Play Store package name (default: {DEFAULT_PACKAGE})")
    parser.add_argument("--version-code", action="append", type=positive_int,
                        help="override release detection (repeat for multiple version codes)")
    interval = parser.add_mutually_exclusive_group()
    interval.add_argument("--days", type=positive_int, default=90,
                          help="number of days to look back (default: 90)")
    interval.add_argument("--since", type=utc_date,
                          help="export from midnight UTC on YYYY-MM-DD")
    parser.add_argument("--issues-only", action="store_true",
                        help="export only issue clusters, with a sample report per issue")
    parser.add_argument("--output", type=Path,
                        help="new output directory and neighbouring .tar.gz archive "
                             "(default: under build/reports/play-vitals/)")
    return parser.parse_args(argv)


def in_managed_environment() -> bool:
    prefix = Path(sys.prefix).resolve()
    return prefix == VENV_DIR.resolve() and prefix != Path(sys.base_prefix).resolve()


def environment_python() -> Path:
    relative = "Scripts/python.exe" if sys.platform == "win32" else "bin/python"
    python = VENV_DIR / relative
    if not python.is_file() or not (VENV_DIR / "pyvenv.cfg").is_file():
        print(f"Creating Python environment: {VENV_DIR}", flush=True)
        subprocess.run([sys.executable, "-I", "-m", "venv", str(VENV_DIR)], check=True)
        if not python.is_file() or not (VENV_DIR / "pyvenv.cfg").is_file():
            raise ExportError(f"Virtual environment creation did not produce {python}.")
    return python


def dependencies_ready(python: Path) -> bool:
    result = subprocess.run(
        [str(python), "-I", "-c", DEPENDENCY_PROBE, str(VENV_DIR)],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False,
    )
    if result.returncode == 0:
        return True
    if result.returncode == MISSING_DEPENDENCIES:
        return False
    raise ExportError(
        f"The managed Python environment is unusable: {VENV_DIR}. "
        "Remove that environment and run the exporter again.",
    )


def ensure_dependencies(python: Path) -> bool:
    """Install only missing dependencies, returning whether installation occurred."""
    if dependencies_ready(python):
        return False

    print(f"Installing Play Vitals dependencies in {VENV_DIR} ...", flush=True)
    pip = [str(python), "-I", "-m", "pip"]
    if subprocess.run([*pip, "--version"], stdout=subprocess.DEVNULL,
                      stderr=subprocess.DEVNULL, check=False).returncode != 0:
        subprocess.run([str(python), "-I", "-m", "ensurepip", "--upgrade"], check=True)
    subprocess.run([*pip, "install", DEPENDENCY], check=True)
    if not dependencies_ready(python):
        raise ExportError("The Play Vitals dependencies could not be imported after installation.")
    return True


def prepare_environment(argv: list[str]) -> int | None:
    """Run the exporter in its isolated environment, preserving the user's arguments."""
    managed = in_managed_environment()
    python = Path(sys.executable) if managed else environment_python()
    installed = ensure_dependencies(python)
    # A fresh process is needed after installing packages. Isolated mode
    # also prevents PYTHONPATH or user site-packages from overriding the venv.
    if managed and not installed and sys.flags.isolated:
        return None
    result = subprocess.run(
        [str(python), "-I", str(Path(__file__).resolve()), *argv], check=False,
    )
    return result.returncode if result.returncode >= 0 else 128 - result.returncode


def make_fetch(session: Any) -> Fetch:
    """Create a read-only GET client. The authorised session handles OAuth."""
    def fetch(endpoint: str, params: JsonObject) -> JsonObject:
        with session.get(f"{BASE_URL}/{endpoint}", params=params,
                         timeout=(15, 90), allow_redirects=False) as response:
            if not 200 <= response.status_code < 300:
                try:
                    detail = response.json().get("error", {}).get("message")
                except (ValueError, AttributeError):
                    detail = None
                message = f"{endpoint}: HTTP {response.status_code}"
                if detail:
                    message += f" - {detail}"
                if response.status_code in (401, 403):
                    message += ("\nCheck that the Play Developer Reporting API is enabled "
                                "and the service account has View app information (read-only).")
                raise ExportError(message)
            try:
                payload = response.json()
            except ValueError:
                raise ExportError(f"{endpoint}: invalid JSON response") from None
            if not isinstance(payload, dict):
                raise ExportError(f"{endpoint}: unexpected response format")
            return payload
    return fetch


def objects(payload: JsonObject, field: str) -> list[JsonObject]:
    records = payload.get(field, [])
    if not isinstance(records, list) or any(not isinstance(item, dict) for item in records):
        raise ExportError(f"Unexpected {field} format in the API response")
    return records


def paginate(fetch: Fetch, endpoint: str, field: str,
             params: JsonObject) -> Iterator[JsonObject]:
    """Read every page, even when a page is empty but has a continuation token."""
    query = dict(params)
    seen_tokens: set[str] = set()
    while True:
        page = fetch(endpoint, query.copy())
        yield from objects(page, field)
        token = page.get("nextPageToken")
        if not token:
            return
        if not isinstance(token, str) or token in seen_tokens:
            raise ExportError(f"{endpoint}: invalid or repeated page token")
        seen_tokens.add(token)
        query["pageToken"] = token


def select_app(fetch: Fetch, package: str) -> JsonObject:
    for app in paginate(fetch, "apps:search", "apps", {"pageSize": 1000}):
        if app.get("packageName") == package:
            return app
    raise ExportError(
        f"Package {package!r} is not accessible. Invite the service account in Play Console "
        "and grant it View app information (read-only) for the app.",
    )


def is_production(track: JsonObject) -> bool:
    track_type = str(track.get("type", "")).strip().upper().replace("-", "_")
    return (track_type in {"PRODUCTION", "PRODUCTION_TRACK", "TRACK_TYPE_PRODUCTION",
                           "TRACK_PRODUCTION"}
            or str(track.get("displayName", "")).strip().casefold() == "production")


def select_release(fetch: Fetch, app_name: str,
                   override: list[int] | None) -> JsonObject:
    if override:
        return {"selection": "manual", "versionCodes": sorted(set(override))}

    options = fetch(f"{app_name}:fetchReleaseFilterOptions", {})
    candidates: list[JsonObject] = []
    tracks = objects(options, "tracks")
    for track in tracks:
        if not is_production(track):
            continue
        for release in objects(track, "servingReleases"):
            raw_codes = release.get("versionCodes", [])
            if not isinstance(raw_codes, list):
                raise ExportError("Unexpected versionCodes format in the release response")
            if not raw_codes:
                continue
            try:
                if any(not re.fullmatch(r"[0-9]+", str(code)) for code in raw_codes):
                    raise ValueError("Version codes must be integers")
                codes = sorted({int(code) for code in raw_codes})
            except (ValueError, TypeError):
                raise ExportError("Unexpected version code in the release response") from None
            if any(code <= 0 for code in codes):
                raise ExportError("Unexpected version code in the release response")
            candidates.append({
                "track": track.get("displayName", "Production"),
                "displayName": release.get("displayName", ""),
                "versionCodes": codes,
            })
    if not candidates:
        available = ", ".join(
            str(track.get("displayName", track.get("type", "?")))
            for track in tracks
        ) or "none"
        raise ExportError("No active production release found. "
                          f"Available tracks: {available}. Use --version-code to select manually.")

    highest = max(max(candidate["versionCodes"]) for candidate in candidates)
    latest = [candidate for candidate in candidates if highest in candidate["versionCodes"]]
    # Active releases do not expose a release date. Use the greatest version
    # code and include its sibling version codes (for example, multi-APK releases).
    codes = sorted({code for candidate in latest for code in candidate["versionCodes"]})
    return {"selection": "highest_active_production_version_code",
            "releases": latest, "versionCodes": codes}


def interval_bounds(args: argparse.Namespace,
                    now: datetime | None = None) -> tuple[datetime, datetime]:
    # Search endpoints require an hourly boundary in UTC.
    end = (now or datetime.now(UTC)).astimezone(UTC).replace(minute=0, second=0, microsecond=0)
    if args.since:
        start = datetime.combine(args.since, time.min, tzinfo=UTC)
    else:
        try:
            start = end - timedelta(days=args.days)
        except OverflowError:
            raise ExportError("The requested lookback is too large.") from None
    if start >= end:
        raise ExportError("The start must be earlier than the current completed UTC hour.")
    return start, end


def interval_params(start: datetime, end: datetime) -> JsonObject:
    params: JsonObject = {}
    for label, value in (("startTime", start), ("endTime", end)):
        prefix = f"interval.{label}"
        # The API uses UTC when the datetime's timezone is unspecified.
        params.update({f"{prefix}.year": value.year, f"{prefix}.month": value.month,
                       f"{prefix}.day": value.day, f"{prefix}.hours": value.hour})
    return params


def version_filter(codes: list[int], error_type: str) -> str:
    versions = " OR ".join(f"versionCode = {code}" for code in codes)
    if len(codes) == 1:
        return f"{versions} AND errorIssueType = {error_type}"
    return f"({versions}) AND errorIssueType = {error_type}"


@contextmanager
def atomic_output(path: Path) -> Iterator[TextIO]:
    """Publish a finished file and remove an incomplete temporary file."""
    temporary = path.with_suffix(path.suffix + ".part")
    created = False
    try:
        with temporary.open("x", encoding="utf-8") as file:
            created = True
            yield file
        temporary.replace(path)
    finally:
        if created:
            temporary.unlink(missing_ok=True)


def write_json_array(path: Path, records: Iterable[JsonObject]) -> int:
    """Stream large exports without keeping every report in memory."""
    count = 0
    with atomic_output(path) as file:
        file.write("[")
        for record in records:
            file.write(",\n" if count else "\n")
            # Preserve Google's entire response object, including reportText.
            file.write(json.dumps(record))
            count += 1
        file.write("\n]\n" if count else "]\n")
    return count


def archive_path(directory: Path) -> Path:
    return directory.with_name(directory.name + ".tar.gz")


def require_new_archive(path: Path) -> None:
    if path.exists() or path.is_symlink():
        raise FileExistsError(f"Archive already exists: {path}")


def write_archive(directory: Path, filenames: Iterable[str]) -> Path:
    """Compress only the completed export files, without credentials or local metadata."""
    destination = archive_path(directory)
    require_new_archive(destination)
    temporary: Path | None = None
    try:
        # A private temporary file avoids exposing reports or leaving a broken
        # .tar.gz if compression is interrupted. It is on the same filesystem.
        with tempfile.NamedTemporaryFile(
            mode="wb", dir=destination.parent, prefix=".play-vitals-",
            suffix=".tar.gz.part", delete=False,
        ) as output:
            temporary = Path(output.name)
            with tarfile.open(name="", fileobj=output, mode="w:gz", compresslevel=6) as archive:
                for filename in filenames:
                    source = directory / filename
                    if Path(filename).name != filename or source.is_symlink() or not source.is_file():
                        raise ExportError(f"Expected a regular export file: {filename}")
                    with source.open("rb") as content:
                        member = tarfile.TarInfo(filename)
                        member.size = os.fstat(content.fileno()).st_size
                        member.mode = 0o600
                        archive.addfile(member, content)
        require_new_archive(destination)
        temporary.replace(destination)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)
    return destination


def export(fetch: Fetch, args: argparse.Namespace) -> Path:
    start, end = interval_bounds(args)
    app = select_app(fetch, args.package)
    package = app.get("packageName")
    name = app.get("name")
    if (not isinstance(package, str) or not re.fullmatch(r"[A-Za-z0-9_.]+", package)
            or not isinstance(name, str) or not re.fullmatch(r"apps/[^/?#]+", name)):
        raise ExportError("The selected app is missing its package or resource name.")
    release = select_release(fetch, name, args.version_code)
    codes = release["versionCodes"]
    timestamp = datetime.now(UTC).strftime("%Y%m%dT%H%M%S%fZ")
    directory = (args.output or DEFAULT_OUTPUT /
                 f"{package}-{max(codes)}-{timestamp}").expanduser()
    if directory.exists() or directory.is_symlink():
        raise FileExistsError(f"Output directory already exists: {directory}")
    require_new_archive(archive_path(directory))
    directory.mkdir(parents=True, exist_ok=False, mode=0o700)

    print(f"App: {app.get('displayName', package)} ({package})")
    print(f"Version code(s): {', '.join(map(str, codes))}")
    print(f"Interval: {start.isoformat()} to {end.isoformat()} (UTC)")
    print(f"Output: {directory.resolve()}", flush=True)

    counts: dict[str, int] = {}
    ranges = interval_params(start, end)
    # Export the compact, useful issue summaries first.
    for resource, response_field, suffix, extra in (
        ("errorIssues", "errorIssues", "issues",
         {"pageSize": 1000, "sampleErrorReportLimit": 1, "orderBy": "distinctUsers desc"}),
        ("errorReports", "errorReports", "reports", {"pageSize": 100}),
    ):
        if suffix == "reports" and args.issues_only:
            continue
        for error_type, label in (("CRASH", "crash"), ("ANR", "anr")):
            filename = f"{label}_{suffix}.json"
            params = {**ranges, **extra, "filter": version_filter(codes, error_type)}
            print(f"Fetching {filename} ...", flush=True)
            records = paginate(fetch, f"{name}/{resource}:search", response_field, params)
            counts[filename] = write_json_array(directory / filename, records)
            print(f"  {counts[filename]:,} records", flush=True)

    summary = {
        "app": app,
        "release": release,
        "interval": {"startInclusive": start.isoformat(), "endExclusive": end.isoformat()},
        "files": counts,
        "issuesOnly": args.issues_only,
        "notes": [
            "Counts in files are exported records, not total crash or ANR events.",
            "Issue objects include occurrence counts and a sample error report when available.",
            "Google deduplicates identical reports and collects only available telemetry.",
        ],
    }
    with atomic_output(directory / "summary.json") as file:
        json.dump(summary, file, indent=2)
        file.write("\n")
    print("Creating compressed archive ...", flush=True)
    archive = write_archive(directory, [*counts, "summary.json"])
    print(f"Export complete: {directory.resolve()}")
    print(f"Archive: {archive.resolve()}")
    return directory


def main(argv: list[str] | None = None) -> int:
    arguments = list(sys.argv[1:] if argv is None else argv)
    args = parse_args(arguments)
    key = args.key.expanduser()
    if not key.is_file():
        print(f"Key not found: {key}. Supply --key /path/to/key.json.", file=sys.stderr)
        return 1

    try:
        result = prepare_environment(arguments)
        if result is not None:
            return result
    except (ExportError, OSError, subprocess.CalledProcessError) as error:
        print(f"Unable to prepare the Play Vitals Python environment: {error}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("\nEnvironment preparation cancelled.", file=sys.stderr)
        return 130

    try:
        from google.auth.exceptions import GoogleAuthError
        from google.auth.transport.requests import AuthorizedSession
        from google.oauth2.service_account import Credentials
        from requests.adapters import HTTPAdapter
        from requests.exceptions import RequestException
        from urllib3.util.retry import Retry
    except ImportError:
        print("Unable to import dependencies from the managed Python environment.", file=sys.stderr)
        return 1

    try:
        credentials = Credentials.from_service_account_file(str(key), scopes=[SCOPE])
    except (ValueError, TypeError, OSError, GoogleAuthError):
        print("Unable to load the service-account key. Check the private JSON file.",
              file=sys.stderr)
        return 1

    retry = Retry(
        total=5, backoff_factor=1, respect_retry_after_header=True,
        status_forcelist=(429, 500, 502, 503, 504),
        allowed_methods=frozenset({"GET"}), raise_on_status=False,
    )
    try:
        with AuthorizedSession(credentials) as session:
            session.mount(BASE_URL + "/", HTTPAdapter(max_retries=retry))
            export(make_fetch(session), args)
    except (ExportError, OSError, tarfile.TarError) as error:
        print(f"Export failed: {error}", file=sys.stderr)
        return 1
    except GoogleAuthError:
        print("Authentication failed. Check that the service account and key are still active.",
              file=sys.stderr)
        return 1
    except RequestException:
        print("The API request failed after retries. Check your connection and try again.",
              file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("\nExport cancelled. Completed files remain in the output directory.", file=sys.stderr)
        return 130
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
