#!/usr/bin/env python3
"""Ensure the experimental action only uses the existing, bounded accessibility path."""
from pathlib import Path
import unittest


def source(name):
    return next(Path("platform/accessibility/src/main").rglob(f"{name}.kt")).read_text()


class CircleSearchContract(unittest.TestCase):
    def test_action_is_registered_and_dispatched(self):
        for name in ("AccessibilityFeaturePack", "AccessibilityBackend"):
            self.assertIn("AccessibilityOperations.CIRCLE_TO_SEARCH", source(name))

    def test_does_not_guess_a_screen_coordinate_or_launch_a_different_app(self):
        action = source("CircleToSearch")
        for guard in ("isDeviceLocked", "isInteractive", "TYPE_SYSTEM", "com.android.systemui", "navigationBar.contains"):
            self.assertIn(guard, action)
        for substitute in ("startActivity(", "takeScreenshot(", "Runtime.getRuntime(", "Intent("):
            self.assertNotIn(substitute, action)


if __name__ == "__main__":
    unittest.main()
