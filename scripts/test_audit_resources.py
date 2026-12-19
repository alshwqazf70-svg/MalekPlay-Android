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

    def test_file_provider_only_exposes_cache(self):
        paths = list(ET.parse(RES / "xml/file_paths.xml").getroot())
        self.assertEqual([("cache-path", "shared", ".")],
                         [(p.tag, p.get("name"), p.get("path")) for p in paths])
        # The canonical root excludes files/, external files and shared storage.
        cache = Path("/data/user/0/com.malekplay/cache")
        self.assertTrue((cache / "subtitle.srt").is_relative_to(cache))
        for rejected in (cache / "../shared_prefs/malekplay_family.xml",
                         Path("/storage/emulated/0/movie.mp4"),
                         Path("/data/user/0/com.malekplay/files/secret")):
            self.assertFalse(rejected.resolve().is_relative_to(cache))

    def test_release_jobs_run_independently_of_validation_jobs(self):
        workflow = (ROOT / ".github/workflows/android.yml").read_text()
        self.assertIn("python -B -m unittest discover -s scripts -p test_audit_resources.py -v", workflow)
        for name in ("release-apks", "release-aab"):
            job = re.search(r"^  " + name + r":\\n(.*?)(?=^  [\\w-]+:|\\Z)",
                            workflow, re.M | re.S).group(1)
            # Release artifacts must start in parallel with validation jobs.
            self.assertNotRegex(job, r"(?m)^    needs:")
            # No job-level condition may reintroduce a success gate.
            self.assertNotRegex(job, r"(?m)^    if:")

    def test_xml_translation_keys_and_argument_types(self):
        for path in RES.rglob("*.xml"):
            ET.parse(path)
        locales = []
        for folder in ("values", "values-ar"):
            entries = list(ET.parse(RES / folder / "strings.xml").getroot())
            resources = {e.attrib["name"]: e for e in entries}
            self.assertEqual(len(entries), len(resources), "Duplicate resource names")
            locales.append(resources)
        en, ar = locales
        self.assertEqual(en.keys(), ar.keys())
        placeholder = re.compile(r"%(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[a-zA-Z%]")
        for name in en:
            left = placeholder.findall("".join(en[name].itertext()))
            right = placeholder.findall("".join(ar[name].itertext()))
            if en[name].tag == "plurals":
                # Arabic one/two spell out the count; preserve those CLDR forms.
                self.assertEqual(set(left), set(right), name)
            else:
                self.assertEqual(sorted(left), sorted(right), name)


if __name__ == "__main__":
    unittest.main()
