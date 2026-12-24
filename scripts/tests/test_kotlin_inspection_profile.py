"""Keep the shared Kotlin inspection policy enabled for production and test code."""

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

    def test_reported_inspections_remain_errors_in_all_scopes(self):
        profile = ET.parse(PROFILES / "WebviewKiosk.xml").getroot()
        name_option = profile.find("./profile/option[@name='myName']")
        self.assertIsNotNone(name_option)
        self.assertEqual("WebviewKiosk", name_option.get("value"))
        for name in (
            "CanConvertToMultiDollarString",
            "ConvertLongToDuration",
            "DestructingShortFormNameMismatch",
            "ProtectedInFinal",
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
                for scope in tool.findall("scope"):
                    self.assertEqual("true", scope.get("enabled"))
                    self.assertEqual("ERROR", scope.get("level"))


if __name__ == "__main__":
    unittest.main()
