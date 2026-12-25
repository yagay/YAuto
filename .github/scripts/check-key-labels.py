#!/usr/bin/env python3
"""Check that the Android key picker is presentation-only and uses localized labels."""
from pathlib import Path
from xml.etree import ElementTree as ET
import re
import unittest

EDITOR = Path("ui/editor/src/main/kotlin/com/yagay/yauto/ui/editor")
RES = Path("ui/design/src/main/res")


class KeyLabelContract(unittest.TestCase):
    def test_numeric_key_fields_have_picker_and_keep_raw_input(self):
        editor = (EDITOR / "GenericFeatureConfigEditor.kt").read_text()
        self.assertIn("isAndroidKeyCodeField(descriptorId, field.key)", editor)
        self.assertIn("onValueChange = onValue", editor)
        self.assertIn("onValue(code.toString())", editor)

    def test_labels_used_in_both_saved_rule_summaries(self):
        for name in ("AutomationEditorPresentation.kt", "FlowEditorScreen.kt"):
            with self.subTest(screen=name):
                text = (EDITOR / name).read_text()
                self.assertTrue("localizedEditorFieldValue(" in text or "localizedFieldLabelShared(" in text)

    def test_common_physical_keys_have_translations(self):
        path = EDITOR / "AndroidKeyLabels.kt"
        self.assertTrue(path.exists(), "missing Android key labels")
        labels = path.read_text()
        for key in ("VOLUME_UP", "VOLUME_DOWN", "POWER", "MEDIA_PLAY_PAUSE", "BACK"):
            self.assertIn(f"KeyEvent.KEYCODE_{key} to ", labels)
        for config in ("values", "values-zh-rCN"):
            names = {s.attrib["name"] for p in (RES / config).glob("*.xml")
                     for s in ET.parse(p).getroot().findall("string")}
            self.assertGreaterEqual(names, set(re.findall(r"TextR.string.(\w+)", labels)))


if __name__ == "__main__":
    unittest.main()
