"""Run with python3 -m unittest discover -s scripts -p test_audit_resources.py."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / "app/src/main/res"


class AuditResourcesTest(unittest.TestCase):
    def test_pin_preferences_excluded_from_every_backup_transport(self):
        old = ET.parse(RES / "xml/backup_rules.xml").getroot()
        new = ET.parse(RES / "xml/data_extraction_rules.xml").getroot()
        for transport in (old, new.find("cloud-backup"), new.find("device-transfer")):
            includes = [(r.get("domain"), r.get("path")) for r in transport if r.tag == "include"]
            self.assertEqual({("sharedpref", "malekplay_network_profiles.xml"),
                              ("sharedpref", "malekplay_external_progress.xml")}, set(includes))
            self.assertNotIn(("sharedpref", "malekplay_family.xml"), includes)


if __name__ == "__main__":
    unittest.main()
