"""Keep the shared Kotlin inspection policy and test-only exception consistent."""

import re
import unittest
import xml.etree.ElementTree as ET
from fnmatch import fnmatchcase
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PROFILES = ROOT / ".idea/inspectionProfiles"
SCOPES = ROOT / ".idea/scopes"
TEST_SCOPE_NAME = "Kotlin Test Sources"


def matches_test_scope(pattern, module_name, relative_path):
    """Check membership for the simple file globs used by the shared scope."""
    for term in pattern.split("||"):
        match = re.fullmatch(r"file(?:\[([^\]]+)\])?:(.+)", term)
        if match is None:
            raise ValueError(f"Unexpected test scope term: {term}")
        module_glob, path_glob = match.groups()
        if module_glob is not None and not fnmatchcase(module_name, module_glob):
            continue
        if fnmatchcase(relative_path, path_glob.replace("//*", "/*")):
            return True
    return False


class KotlinInspectionProfileTest(unittest.TestCase):
    def test_project_selects_the_shared_profile(self):
        settings = ET.parse(PROFILES / "profiles_settings.xml").getroot()
        options = {
            option.attrib["name"]: option.attrib["value"]
            for option in settings.findall("./settings/option")
        }
        self.assertEqual("WebviewKiosk", options["PROJECT_PROFILE"])
        self.assertEqual("true", options["USE_PROJECT_PROFILE"])

    def test_reported_inspections_remain_errors_in_all_required_scopes(self):
        profile = ET.parse(PROFILES / "WebviewKiosk.xml").getroot()
        name_option = profile.find("./profile/option[@name='myName']")
        self.assertIsNotNone(name_option)
        self.assertEqual("WebviewKiosk", name_option.get("value"))
        for name in (
            "BooleanLiteralArgument",
            "CanConvertToMultiDollarString",
            "ConvertLongToDuration",
            "DestructingShortFormNameMismatch",
            "ProtectedInFinal",
            "RedundantIf",
            "RedundantSuppression",
            "RemoveExplicitTypeArguments",
            "UnusedSymbol",
            "UsePropertyAccessSyntax",
        ):
            with self.subTest(inspection=name):
                tools = profile.findall(
                    f"./profile/inspection_tool[@class='{name}']"
                )
                self.assertEqual(1, len(tools))
                tool = tools[0]
                self.assertEqual("true", tool.get("enabled"))
                self.assertEqual("true", tool.get("enabled_by_default"))
                self.assertEqual("ERROR", tool.get("level"))
                scopes = [
                    (scope.get("name"), scope.get("enabled"), scope.get("level"))
                    for scope in tool.findall("scope")
                ]
                if name == "UsePropertyAccessSyntax":
                    self.assertEqual(
                        [
                            (TEST_SCOPE_NAME, "false", "ERROR"),
                            ("Tests", "false", "ERROR"),
                        ],
                        scopes,
                    )
                else:
                    for _, enabled, level in scopes:
                        self.assertEqual("true", enabled)
                        self.assertEqual("ERROR", level)

    def test_shared_test_scope_covers_gradle_content_roots(self):
        scope = ET.parse(SCOPES / "Kotlin_Test_Sources.xml").getroot()
        self.assertEqual("DependencyValidationManager", scope.get("name"))
        definitions = scope.findall(f"scope[@name='{TEST_SCOPE_NAME}']")
        self.assertEqual(1, len(definitions))
        pattern = definitions[0].get("pattern")
        self.assertIsNotNone(pattern)
        self.assertCountEqual(
            [
                "file:src/test*//*",
                "file:src/androidTest*//*",
                "file:*/src/test*//*",
                "file:*/src/androidTest*//*",
                "file[*.unitTest]:*.kt*",
                "file[*.androidTest]:*.kt*",
                "file[*.test]:*.kt*",
                "file[*.testFixtures]:*.kt*",
            ],
            pattern.split("||"),
        )
        for module, path, is_test in (
            ("Webview_Kiosk.app", "src/androidTestDebug/IntegrationTest.kt", True),
            ("Webview_Kiosk.app", "app/src/testRelease/Test.kt", True),
            ("Webview_Kiosk.app.androidTest", "IntegrationTest.kt", True),
            ("Webview_Kiosk.adblock.testFixtures", "java/Fixture.kt", True),
            ("Webview_Kiosk.adblock.test", "fixtures/Setup.kts", True),
            ("Webview_Kiosk.app.main", "java/test/Production.kt", False),
            ("Webview_Kiosk.app.debug", "java/Production.kt", False),
        ):
            with self.subTest(module=module, path=path):
                self.assertEqual(is_test, matches_test_scope(pattern, module, path))

        for src in ROOT.glob("*/src"):
            module = f"Webview_Kiosk.{src.parent.name}"
            for path in src.rglob("*.kt"):
                source_set = path.relative_to(src).parts[0]
                is_test = source_set.startswith(("test", "androidTest"))
                # Gradle may import the entire module or split it by source set.
                for content_root in (ROOT, src.parent):
                    relative = path.relative_to(content_root).as_posix()
                    with self.subTest(module=module, path=relative):
                        self.assertEqual(
                            is_test, matches_test_scope(pattern, module, relative)
                        )

                if source_set.startswith("androidTest"):
                    suffix = "androidTest"
                elif source_set == "testFixtures":
                    suffix = "testFixtures"
                elif is_test and src.parent.name == "app":
                    suffix = "unitTest"
                elif is_test:
                    suffix = "test"
                else:
                    suffix = source_set
                source_module = f"{module}.{suffix}"
                relative = path.relative_to(src / source_set).as_posix()
                with self.subTest(module=source_module, path=relative):
                    self.assertEqual(
                        is_test,
                        matches_test_scope(pattern, source_module, relative),
                    )

    def test_test_sources_do_not_reintroduce_property_access_suppressions(self):
        for src in ROOT.glob("*/src"):
            for path in src.rglob("*.kt"):
                source_set = path.relative_to(src).parts[0]
                if not source_set.startswith(("test", "androidTest")):
                    continue
                with self.subTest(source=path.relative_to(ROOT)):
                    self.assertNotIn("UsePropertyAccessSyntax", path.read_text())

    def test_policy_worker_barriers_use_empty_lambdas(self):
        redundant = re.compile(r"\bDeviceOwnerManager\s*\.\s*withPolicy\s*\{\s*Unit\s*\}")
        for path in (ROOT / "app/src/test").rglob("*.kt"):
            source = path.read_text()
            for match in redundant.finditer(source):
                line = source.count("\n", 0, match.start()) + 1
                with self.subTest(source=path.relative_to(ROOT), line=line):
                    self.fail("Use DeviceOwnerManager.withPolicy {} for a worker barrier")

    def test_owner_shadow_callbacks(self):
        # Outside the shadow, tests must qualify the callbacks to install them.
        # Inside a subclass they are inherited from BlockingOwnerShadow.
        subclasses = re.compile(
            r"^class (\w+)\s*:\s*BlockingOwnerShadow\(\)\s*\{(.*?)^\}",
            re.MULTILINE | re.DOTALL,
        )
        # Robolectric invokes non-override implementations by reflection.
        methods = re.compile(
            r"((?:@\w+(?:\([^)]*\))?\s+)+)(?:public\s+)?fun\s+(\w+)"
        )
        for path in (ROOT / "app/src/test").rglob("*.kt"):
            for shadow, body in subclasses.findall(path.read_text()):
                with self.subTest(shadow=shadow):
                    self.assertIsNone(re.search(r"\bBlockingOwnerShadow\s*\.", body))
                for annotations, method in methods.findall(body):
                    if "@Implementation" in annotations:
                        with self.subTest(shadow=shadow, method=method):
                            self.assertRegex(annotations, r'@Suppress\([^)]*"unused"')


if __name__ == "__main__":
    unittest.main()
