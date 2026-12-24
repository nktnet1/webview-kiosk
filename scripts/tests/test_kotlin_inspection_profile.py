"""Keep the shared Kotlin inspection policy and test-only exception consistent."""

import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PROFILES = ROOT / ".idea/inspectionProfiles"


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
                    self.assertEqual([("Tests", "false", "ERROR")], scopes)
                else:
                    for _, enabled, level in scopes:
                        self.assertEqual("true", enabled)
                        self.assertEqual("ERROR", level)

    def test_test_sources_do_not_reintroduce_property_access_suppressions(self):
        for module in ("app", "adblock"):
            for path in (ROOT / module / "src").rglob("*.kt"):
                source_set = path.relative_to(ROOT / module / "src").parts[0]
                if not source_set.startswith(("test", "androidTest")):
                    continue
                with self.subTest(source=path.relative_to(ROOT)):
                    self.assertNotIn("UsePropertyAccessSyntax", path.read_text())


if __name__ == "__main__":
    unittest.main()
