#!/usr/bin/env python3
"""Guard the Circle to Search action's Root-only execution and UI bounds."""
from pathlib import Path
import unittest

class CircleSearchContract(unittest.TestCase):
    def test_action_requires_root_without_fallback(self):
        src = next(Path(".").rglob("AndroidCircleToSearchFeaturePack.kt"), None)
        self.assertIsNotNone(src, "Root Circle to Search action is missing")
        body = src.read_text()
        for expected in ('preferredBackendId = "root"', 'allowFallback = false', 'isDeviceLocked', 'isInteractive',
                         'isVisible(WindowInsets.Type.navigationBars())', 'input swipe'):
            self.assertIn(expected, body)
        for unwanted in ('CapabilityIds.ACCESSIBILITY', 'startActivity(', 'takeScreenshot('):
            self.assertNotIn(unwanted, body)

    def test_accessibility_backend_no_longer_executes_circle_search(self):
        body = next(Path("platform/accessibility").rglob("AccessibilityBackend.kt")).read_text()
        self.assertNotIn("CIRCLE_TO_SEARCH", body)

if __name__ == "__main__":
    unittest.main()
