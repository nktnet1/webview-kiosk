"""Test Play crash and ANR exports without credentials or network access."""

import contextlib
import io
import json
import os
import stat
import subprocess
import sys
import tarfile
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import MagicMock, Mock, patch

from scripts.maintenance import export_play_vitals as vitals

PACKAGE = "com.nktnet.webview_kiosk"
APP = {
    "name": f"apps/{PACKAGE}",
    "packageName": PACKAGE,
    "displayName": "Webview Kiosk",
}
RELEASES = {
    "tracks": [
        {
            "displayName": "Production",
            "type": "production",
            "servingReleases": [
                {"displayName": "Previous", "versionCodes": ["99"]},
                {"displayName": "Latest", "versionCodes": ["100", "101"]},
            ],
        },
        {
            "displayName": "Internal testing",
            "type": "internal",
            "servingReleases": [{"displayName": "Preview", "versionCodes": ["999"]}],
        },
    ],
}
START = datetime(2026, 12, 1, 0, tzinfo=timezone.utc)
END = datetime(2026, 12, 23, 5, tzinfo=timezone.utc)


def fake_environment(directory: Path) -> Path:
    python = directory / ("Scripts/python.exe" if sys.platform == "win32" else "bin/python")
    python.parent.mkdir(parents=True)
    python.touch()
    (directory / "pyvenv.cfg").write_text("include-system-site-packages = false\n")
    return python


class PlayVitalsTests(unittest.TestCase):
    def test_defaults_use_the_play_store_package_and_ignored_paths(self):
        args = vitals.parse_args([])
        self.assertEqual(PACKAGE, args.package)
        self.assertEqual(90, args.days)
        self.assertEqual(vitals.ROOT / ".wk-sa-key.json", args.key)
        self.assertEqual(vitals.ROOT / "build/reports/play-vitals", vitals.DEFAULT_OUTPUT)
        self.assertEqual(vitals.ROOT / "build/play-vitals-venv", vitals.VENV_DIR)
        self.assertFalse(args.issues_only)

    def test_first_run_creates_environment_installs_dependencies_and_forwards_arguments(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            environment = root / "Python environment"
            key = root / "local key.json"
            key.write_text("{}")
            arguments = ["--key", str(key), "--issues-only", "--output", str(root / "export")]
            python = environment / ("Scripts/python.exe" if sys.platform == "win32" else "bin/python")
            create = [sys.executable, "-I", "-m", "venv", str(environment)]
            probe = [str(python), "-I", "-c", vitals.DEPENDENCY_PROBE, str(environment)]
            pip = [str(python), "-I", "-m", "pip"]
            launch = [str(python), "-I", str(Path(vitals.__file__).resolve()), *arguments]
            calls = iter([
                (create, 0), (probe, vitals.MISSING_DEPENDENCIES),
                ([*pip, "--version"], 0), ([*pip, "install", vitals.DEPENDENCY], 0),
                (probe, 0), (launch, 17),
            ])

            def run(command, **kwargs):
                expected, returncode = next(calls)
                self.assertEqual(expected, command)
                self.assertNotIn("shell", kwargs)
                if command == create:
                    self.assertEqual(python, fake_environment(environment))
                return subprocess.CompletedProcess(command, returncode)

            with (patch.object(vitals, "VENV_DIR", environment),
                  patch.object(vitals.subprocess, "run", side_effect=run) as runner,
                  contextlib.redirect_stdout(io.StringIO())):
                self.assertEqual(17, vitals.main(arguments))
            self.assertEqual(6, runner.call_count)
            self.assertEqual([], list(calls))

    def test_existing_environment_with_dependencies_needs_no_installation(self):
        with tempfile.TemporaryDirectory() as temporary:
            environment = Path(temporary) / "existing"
            python = fake_environment(environment)
            arguments = ["--version-code", "101"]
            with (patch.object(vitals, "VENV_DIR", environment),
                  patch.object(vitals.subprocess, "run", return_value=SimpleNamespace(returncode=0)) as run):
                self.assertEqual(0, vitals.prepare_environment(arguments))
            self.assertEqual([
                [str(python), "-I", "-c", vitals.DEPENDENCY_PROBE, str(environment)],
                [str(python), "-I", str(Path(vitals.__file__).resolve()), *arguments],
            ], [call.args[0] for call in run.call_args_list])

    def test_managed_environment_is_compared_using_canonical_paths(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary).resolve()
            real = root / "real"
            real.mkdir()
            alias = root / "alias"
            alias.symlink_to(real, target_is_directory=True)
            environment = real / "build" / "play-vitals-venv"
            python = fake_environment(environment)
            alias_prefix = alias / "build" / "play-vitals-venv"
            with (patch.object(vitals, "VENV_DIR", environment),
                  patch.object(vitals.sys, "prefix", str(alias_prefix)),
                  patch.object(vitals.sys, "base_prefix", str(root / "base")),
                  patch.object(vitals.sys, "executable", str(python)),
                  patch.object(vitals.sys, "flags", SimpleNamespace(isolated=1)),
                  patch.object(vitals.subprocess, "run",
                               return_value=SimpleNamespace(returncode=0)) as run):
                self.assertTrue(vitals.in_managed_environment())
                self.assertIsNone(vitals.prepare_environment([]))
            run.assert_called_once()

    def test_managed_environment_relaunches_after_installing_dependencies(self):
        with tempfile.TemporaryDirectory() as temporary:
            environment = Path(temporary) / "managed"
            python = fake_environment(environment)
            results = [vitals.MISSING_DEPENDENCIES, 0, 0, 0, 0]
            with (patch.object(vitals, "VENV_DIR", environment),
                  patch.object(vitals.sys, "prefix", str(environment)),
                  patch.object(vitals.sys, "base_prefix", temporary),
                  patch.object(vitals.sys, "executable", str(python)),
                  patch.object(vitals.sys, "flags", SimpleNamespace(isolated=1)),
                  patch.object(vitals.subprocess, "run",
                               side_effect=[SimpleNamespace(returncode=code) for code in results]) as run,
                  contextlib.redirect_stdout(io.StringIO())):
                self.assertEqual(0, vitals.prepare_environment(["--issues-only"]))
            self.assertEqual([str(python), "-I", "-m", "pip", "install", vitals.DEPENDENCY],
                             run.call_args_list[2].args[0])
            self.assertEqual([str(python), "-I", str(Path(vitals.__file__).resolve()), "--issues-only"],
                             run.call_args.args[0])

    def test_missing_pip_is_repaired_before_installing_packages(self):
        with tempfile.TemporaryDirectory() as temporary:
            environment = Path(temporary) / "managed"
            python = fake_environment(environment)
            results = [vitals.MISSING_DEPENDENCIES, 1, 0, 0, 0]
            with (patch.object(vitals, "VENV_DIR", environment),
                  patch.object(vitals.subprocess, "run",
                               side_effect=[SimpleNamespace(returncode=code) for code in results]) as run,
                  contextlib.redirect_stdout(io.StringIO())):
                self.assertTrue(vitals.ensure_dependencies(python))
            self.assertEqual([
                [str(python), "-I", "-m", "ensurepip", "--upgrade"],
                [str(python), "-I", "-m", "pip", "install", vitals.DEPENDENCY],
            ], [call.args[0] for call in run.call_args_list[2:4]])

    def test_dependency_probe_refuses_to_install_into_system_python(self):
        with tempfile.TemporaryDirectory() as temporary:
            with patch.object(vitals, "VENV_DIR", Path(temporary) / "not-the-current-environment"):
                with self.assertRaisesRegex(vitals.ExportError, "environment is unusable"):
                    vitals.ensure_dependencies(Path(sys.executable))

    def test_dependency_installation_that_does_not_fix_imports_stops_without_relaunch(self):
        with tempfile.TemporaryDirectory() as temporary:
            environment = Path(temporary) / "managed"
            python = fake_environment(environment)
            results = [vitals.MISSING_DEPENDENCIES, 0, 0, vitals.MISSING_DEPENDENCIES]
            with (patch.object(vitals, "VENV_DIR", environment),
                  patch.object(vitals.subprocess, "run",
                               side_effect=[SimpleNamespace(returncode=code) for code in results]) as run,
                  contextlib.redirect_stdout(io.StringIO())):
                with self.assertRaisesRegex(vitals.ExportError, "could not be imported"):
                    vitals.ensure_dependencies(python)
            self.assertEqual(4, run.call_count)

    def test_virtual_environment_creation_failure_is_reported(self):
        with tempfile.TemporaryDirectory() as temporary:
            environment = Path(temporary) / "new"
            key = Path(temporary) / "key.json"
            key.write_text("{}")
            stderr = io.StringIO()
            with (patch.object(vitals, "VENV_DIR", environment),
                  patch.object(vitals.subprocess, "run",
                               side_effect=subprocess.CalledProcessError(1, "venv")) as run,
                  contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(stderr)):
                self.assertEqual(1, vitals.main(["--key", str(key)]))
            self.assertIn("Unable to prepare the Play Vitals Python environment", stderr.getvalue())
            run.assert_called_once()

    def assert_archive_contents(self, directory, filenames):
        path = directory.with_name(directory.name + ".tar.gz")
        with tarfile.open(path, "r:gz") as archive:
            self.assertCountEqual(filenames, archive.getnames())
            for filename in filenames:
                member = archive.getmember(filename)
                self.assertTrue(member.isfile())
                self.assertEqual((0, 0, "", ""), (member.uid, member.gid, member.uname, member.gname))
                self.assertEqual(0o600, member.mode)
                with archive.extractfile(member) as extracted:
                    self.assertEqual((directory / filename).read_bytes(), extracted.read())
        if os.name != "nt":
            self.assertEqual(0o600, stat.S_IMODE(path.stat().st_mode))
        self.assertEqual([], list(directory.parent.glob(".play-vitals-*.tar.gz.part")))

    def test_latest_release_is_numeric_and_includes_its_sibling_version_codes(self):
        fetch = Mock(return_value=RELEASES)
        result = vitals.select_release(fetch, APP["name"], None)
        self.assertEqual([100, 101], result["versionCodes"])
        self.assertEqual("Latest", result["releases"][0]["displayName"])
        fetch.assert_called_once_with(f"{APP['name']}:fetchReleaseFilterOptions", {})

    def test_manual_version_codes_skip_release_detection(self):
        fetch = Mock()
        release = vitals.select_release(fetch, APP["name"], [101, 100, 101])
        self.assertEqual({"selection": "manual", "versionCodes": [100, 101]}, release)
        fetch.assert_not_called()

    def test_no_active_production_release_requires_an_explicit_version(self):
        fetch = Mock(return_value={"tracks": RELEASES["tracks"][1:]})
        with self.assertRaisesRegex(vitals.ExportError, "Use --version-code"):
            vitals.select_release(fetch, APP["name"], None)

    def test_invalid_release_version_codes_are_not_silently_skipped(self):
        for codes in ("101", ["not-a-number"], ["0"], [10.5], [False]):
            with self.subTest(codes=codes):
                fetch = Mock(return_value={"tracks": [{
                    "displayName": "Production",
                    "servingReleases": [{"versionCodes": codes}],
                }]})
                with self.assertRaisesRegex(vitals.ExportError, "Unexpected version"):
                    vitals.select_release(fetch, APP["name"], None)

    def test_selects_only_the_requested_app_across_pages(self):
        fetch = Mock(side_effect=[
            {"apps": [{"name": "apps/other", "packageName": "other"}], "nextPageToken": "2"},
            {"apps": [APP]},
        ])
        self.assertEqual(APP, vitals.select_app(fetch, PACKAGE))
        self.assertEqual({"pageSize": 1000, "pageToken": "2"}, fetch.call_args.args[1])

    def test_inaccessible_app_does_not_fall_back_to_another_app(self):
        fetch = Mock(return_value={"apps": [{"name": "apps/other", "packageName": "other"}]})
        with self.assertRaisesRegex(vitals.ExportError, "is not accessible"):
            vitals.select_app(fetch, PACKAGE)

    def test_interval_is_hour_aligned_in_utc(self):
        local = timezone(timedelta(hours=11))
        now = datetime(2026, 12, 23, 16, 48, 13, tzinfo=local)
        start, end = vitals.interval_bounds(vitals.parse_args([]), now=now)
        self.assertEqual(END, end)
        self.assertEqual(timedelta(days=90), end - start)
        start, end = vitals.interval_bounds(
            vitals.parse_args(["--since", "2026-12-01"]), now=now,
        )
        self.assertEqual((START, END), (start, end))
        self.assertEqual({
            "interval.startTime.year": 2026,
            "interval.startTime.month": 12,
            "interval.startTime.day": 1,
            "interval.startTime.hours": 0,
            "interval.endTime.year": 2026,
            "interval.endTime.month": 12,
            "interval.endTime.day": 23,
            "interval.endTime.hours": 5,
        }, vitals.interval_params(start, end))

    def test_future_start_is_rejected(self):
        args = vitals.parse_args(["--since", "2026-12-24"])
        with self.assertRaisesRegex(vitals.ExportError, "start must be earlier"):
            vitals.interval_bounds(args, now=END)

    def test_filters_match_only_selected_versions_and_one_error_type(self):
        self.assertEqual("versionCode = 101 AND errorIssueType = CRASH",
                         vitals.version_filter([101], "CRASH"))
        self.assertEqual("(versionCode = 100 OR versionCode = 101) AND errorIssueType = ANR",
                         vitals.version_filter([100, 101], "ANR"))

    def test_pagination_preserves_filters_and_follows_empty_pages(self):
        fetch = Mock(side_effect=[
            {"errorReports": [{"reportText": "first"}], "nextPageToken": "2"},
            {"nextPageToken": "3"},
            {"errorReports": [{"reportText": "last"}]},
        ])
        params = {"filter": "versionCode = 101 AND errorIssueType = CRASH", "pageSize": 100}
        original = params.copy()
        result = list(vitals.paginate(fetch, "endpoint", "errorReports", params))
        self.assertEqual([{"reportText": "first"}, {"reportText": "last"}], result)
        self.assertEqual([original, {**original, "pageToken": "2"},
                          {**original, "pageToken": "3"}],
                         [call.args[1] for call in fetch.call_args_list])
        self.assertEqual(original, params)

    def test_repeated_page_token_is_an_error(self):
        fetch = Mock(return_value={"nextPageToken": "same"})
        with self.assertRaisesRegex(vitals.ExportError, "repeated page token"):
            list(vitals.paginate(fetch, "endpoint", "errorReports", {}))
        self.assertEqual(2, fetch.call_count)

    def test_malformed_record_list_is_an_error(self):
        fetch = Mock(return_value={"errorReports": "not-a-list"})
        with self.assertRaisesRegex(vitals.ExportError, "errorReports format"):
            list(vitals.paginate(fetch, "endpoint", "errorReports", {}))

    def test_api_client_uses_the_reporting_endpoint_and_reports_permission_errors(self):
        session = MagicMock()
        response = session.get.return_value.__enter__.return_value
        response.status_code = 200
        response.json.return_value = {"apps": [APP]}
        fetch = vitals.make_fetch(session)
        self.assertEqual({"apps": [APP]}, fetch("apps:search", {"pageSize": 1000}))
        session.get.assert_called_once_with(
            f"{vitals.BASE_URL}/apps:search", params={"pageSize": 1000},
            timeout=(15, 90), allow_redirects=False,
        )

        response.status_code = 403
        response.json.return_value = {"error": {"message": "Permission denied"}}
        with self.assertRaisesRegex(vitals.ExportError, "View app information"):
            fetch("apps:search", {})

    def test_export_writes_both_issue_and_report_files_with_all_pages(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary) / "export"
            args = vitals.parse_args(["--output", str(directory)])
            calls = []

            def fetch(endpoint, params):
                calls.append((endpoint, params))
                if endpoint == "apps:search":
                    return {"apps": [APP]}
                if endpoint == f"{APP['name']}:fetchReleaseFilterOptions":
                    return RELEASES
                resource = endpoint.split("/")[-1].removesuffix(":search")
                error_type = params["filter"].split("errorIssueType = ")[-1]
                first = "pageToken" not in params
                entry = {"type": error_type, "name": "first" if first else "second"}
                if resource == "errorIssues":
                    entry.update({"errorReportCount": "18", "distinctUsers": "5",
                                  "sampleErrorReports": [{"reportText": "sample\ntrace"}]})
                else:
                    entry.update({"reportText": "complete\ntrace", "appVersion": {"versionCode": "101"}})
                return {resource: [entry], **({"nextPageToken": "next"} if first else {})}

            stdout = io.StringIO()
            with (patch.object(vitals, "interval_bounds", return_value=(START, END)),
                  contextlib.redirect_stdout(stdout)):
                self.assertEqual(directory, vitals.export(fetch, args))

            summary = json.loads((directory / "summary.json").read_text())
            self.assertEqual([100, 101], summary["release"]["versionCodes"])
            self.assertEqual({"startInclusive": START.isoformat(), "endExclusive": END.isoformat()},
                             summary["interval"])
            filenames = {
                f"{kind}_{suffix}.json"
                for kind in ("crash", "anr") for suffix in ("issues", "reports")
            }
            self.assertEqual({name: 2 for name in filenames}, summary["files"])
            self.assertEqual(filenames | {"summary.json"},
                             {path.name for path in directory.iterdir()})
            self.assert_archive_contents(directory, filenames | {"summary.json"})
            self.assertIn(f"Archive: {vitals.archive_path(directory).resolve()}", stdout.getvalue())
            for filename in filenames:
                records = json.loads((directory / filename).read_text())
                self.assertEqual(["first", "second"], [record["name"] for record in records])
                error_type = "CRASH" if filename.startswith("crash") else "ANR"
                self.assertTrue(all(record["type"] == error_type for record in records))
                if filename.endswith("issues.json"):
                    self.assertEqual("18", records[0]["errorReportCount"])
                    self.assertEqual("sample\ntrace", records[0]["sampleErrorReports"][0]["reportText"])
                else:
                    self.assertEqual("complete\ntrace", records[0]["reportText"])

            searches = calls[2:]
            self.assertEqual(8, len(searches))
            for endpoint, params in searches:
                self.assertTrue(params["filter"].startswith("(versionCode = 100 OR versionCode = 101)"))
                self.assertEqual(vitals.interval_params(START, END),
                                 {key: value for key, value in params.items() if key.startswith("interval.")})
                if endpoint.endswith("errorIssues:search"):
                    self.assertEqual(1000, params["pageSize"])
                    self.assertEqual(1, params["sampleErrorReportLimit"])
                    self.assertEqual("distinctUsers desc", params["orderBy"])
                else:
                    self.assertEqual(100, params["pageSize"])
                    self.assertNotIn("sampleErrorReportLimit", params)

    def test_issues_only_exports_empty_arrays_when_no_errors_match(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary) / "export"
            args = vitals.parse_args([
                "--output", str(directory), "--issues-only", "--version-code", "101",
            ])
            fetch = Mock(side_effect=[{"apps": [APP]}, {}, {}])
            with contextlib.redirect_stdout(io.StringIO()):
                vitals.export(fetch, args)
            self.assertEqual({"crash_issues.json", "anr_issues.json", "summary.json"},
                             {path.name for path in directory.iterdir()})
            self.assertEqual([], json.loads((directory / "crash_issues.json").read_text()))
            self.assertEqual([], json.loads((directory / "anr_issues.json").read_text()))
            self.assert_archive_contents(directory, {"crash_issues.json", "anr_issues.json", "summary.json"})
            self.assertEqual(3, fetch.call_count)

    def test_failed_page_does_not_leave_a_truncated_report_file(self):
        def failing_records():
            yield {"reportText": "first"}
            raise vitals.ExportError("page failed")

        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "crash_reports.json"
            with self.assertRaisesRegex(vitals.ExportError, "page failed"):
                vitals.write_json_array(path, failing_records())
            self.assertFalse(path.exists())
            self.assertFalse(path.with_suffix(".json.part").exists())

    def test_incomplete_export_keeps_finished_files_without_a_completion_summary(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary) / "export"
            args = vitals.parse_args(["--output", str(directory), "--version-code", "101"])
            fetch = Mock(side_effect=[
                {"apps": [APP]}, {}, {},
                {"errorReports": [{"reportText": "first"}], "nextPageToken": "next"},
                vitals.ExportError("page failed"),
            ])
            with (contextlib.redirect_stdout(io.StringIO()),
                  self.assertRaisesRegex(vitals.ExportError, "page failed")):
                vitals.export(fetch, args)
            self.assertEqual({"crash_issues.json", "anr_issues.json"},
                             {path.name for path in directory.iterdir()})
            self.assertFalse(vitals.archive_path(directory).exists())

    def test_archive_contains_only_explicitly_selected_export_files(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary) / "export"
            directory.mkdir()
            (directory / "summary.json").write_text("{}")
            (directory / "crash_issues.json").write_text("[]")
            (directory / ".wk-sa-key.json").write_text("private placeholder")
            (directory / "unrelated.log").write_text("not an export")
            filenames = ["summary.json", "crash_issues.json"]
            self.assertEqual(vitals.archive_path(directory), vitals.write_archive(directory, filenames))
            self.assert_archive_contents(directory, filenames)

    def test_failed_archive_creation_leaves_no_incomplete_archive(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary) / "export"
            directory.mkdir()
            summary = directory / "summary.json"
            summary.write_text("{}")
            with self.assertRaisesRegex(vitals.ExportError, "regular export file"):
                vitals.write_archive(directory, ["summary.json", "missing.json"])
            self.assertFalse(vitals.archive_path(directory).exists())
            self.assertEqual([], list(directory.parent.glob(".play-vitals-*.tar.gz.part")))
            self.assertEqual("{}", summary.read_text())

    def test_existing_archive_is_not_overwritten(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary) / "export"
            archive = vitals.archive_path(directory)
            archive.write_bytes(b"previous archive")
            args = vitals.parse_args(["--output", str(directory), "--version-code", "101"])
            fetch = Mock(return_value={"apps": [APP]})
            with self.assertRaisesRegex(FileExistsError, "Archive already exists"):
                vitals.export(fetch, args)
            self.assertFalse(directory.exists())
            self.assertEqual(b"previous archive", archive.read_bytes())
            fetch.assert_called_once()

    def test_existing_output_directory_is_not_overwritten(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            existing = directory / "summary.json"
            existing.write_text("previous export")
            args = vitals.parse_args(["--output", str(directory), "--version-code", "101"])
            fetch = Mock(return_value={"apps": [APP]})
            with self.assertRaises(FileExistsError):
                vitals.export(fetch, args)
            self.assertEqual("previous export", existing.read_text())
            fetch.assert_called_once()

    def test_missing_key_is_reported_without_api_dependencies(self):
        with tempfile.TemporaryDirectory() as temporary:
            stderr = io.StringIO()
            with (contextlib.redirect_stderr(stderr),
                  patch.object(vitals.subprocess, "run") as run):
                result = vitals.main(["--key", str(Path(temporary) / "missing.json")])
            self.assertEqual(1, result)
            self.assertIn("Key not found", stderr.getvalue())
            run.assert_not_called()

    def test_help_does_not_create_an_environment(self):
        with (contextlib.redirect_stdout(io.StringIO()), patch.object(vitals.subprocess, "run") as run,
              self.assertRaises(SystemExit) as error):
            vitals.main(["--help"])
        self.assertEqual(0, error.exception.code)
        run.assert_not_called()


if __name__ == "__main__":
    unittest.main()
