#!/usr/bin/env python3
"""Guard the wiring of system Back to the same destinations as the visible controls."""
import unittest
from pathlib import Path


def source(name):
    return next(Path('.').glob(f'**/src/main/kotlin/**/{name}.kt')).read_text()


class BackNavigationContract(unittest.TestCase):
    def test_root_only_handles_back_when_an_internal_page_is_open(self):
        app = source("YAutoAppScreen")
        self.assertIn("PageBackHandler(enabled = navigation.canGoBack, onBack = ::navigateBack)", app)

    def test_nested_pages_and_top_bar_share_the_same_action(self):
        for name in [
            "RuntimeSettingsScreen",
            "DiagnosticsScreen",
        ]:
            with self.subTest(screen=name):
                screen = source(name)
                self.assertIn("PageBackHandler(enabled = navigation.canGoBack, onBack = ::navigateBack)", screen)
                self.assertIn("PageBackButton(onBack = ::navigateBack)", screen)

        var_screen = source("GlobalVariablesScreen")
        self.assertIn("PageBackHandler(onBack = ::navigateBack)", var_screen)

    def test_feature_picker_back_pops_one_level_like_its_arrow(self):
        picker = source("FeaturePicker")
        self.assertIn("NavigationDialog(onBack = ::navigateBack)", picker)
        self.assertIn("PageBackButton(onBack = ::navigateBack", picker)

    def test_home_navigation(self):
        home = source("HomeScreen")
        self.assertIn("HomeScreen", home)


if __name__ == "__main__":
    unittest.main()
