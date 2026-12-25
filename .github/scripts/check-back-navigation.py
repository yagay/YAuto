#!/usr/bin/env python3
"""Guard the wiring of system Back to the same destinations as the visible controls."""
import unittest
from pathlib import Path


def source(name):
    return next(Path('.').glob(f'**/src/main/kotlin/**/{name}.kt')).read_text()


class BackNavigationContract(unittest.TestCase):
    def test_root_only_handles_back_when_an_internal_page_is_open(self):
        app = source("YAutoAppScreen")
        self.assertIn("BackHandler(enabled = page != AppPage.HOME, onBack = ::returnToHome)", app)
        self.assertEqual(app.count("onBack = ::returnToHome"), 6)
        self.assertLess(app.index("BackHandler("), app.index("when (page)"))

    def test_nested_pages_and_top_bar_share_the_same_action(self):
        for name, predicate in [
            ("RuntimeSettingsScreen", "page != RuntimeSettingsPage.OVERVIEW"),
            ("DiagnosticsScreen", "page != DiagnosticPage.Overview"),
            ("GlobalVariablesScreen", "draft != null"),
        ]:
            with self.subTest(screen=name):
                screen = source(name)
                self.assertIn(f"BackHandler(enabled = {predicate}, onBack = ::goBack)", screen)
                self.assertIn("TextButton(onClick = ::goBack)", screen)

    def test_feature_picker_back_pops_one_level_like_its_arrow(self):
        picker = source("FeaturePicker")
        self.assertIn("onDismissRequest = ::goBack", picker)
        self.assertIn("onClick = ::goBack", picker)
        self.assertIn("is PickerPage.Features -> page = PickerPage.Categories", picker)
        self.assertIn("is PickerPage.Configure -> page = current.fromCategory ?: PickerPage.Categories", picker)

    def test_home_tab_survives_editor_and_back_goes_to_home_first(self):
        app, home = source("YAutoAppScreen"), source("HomeScreen")
        self.assertIn('homeState.SaveableStateProvider("home")', app)
        self.assertIn("rememberSaveable { mutableStateOf(HomeTab.HOME) }", home)
        self.assertIn("BackHandler(enabled = tab != HomeTab.HOME) { tab = HomeTab.HOME }", home)


if __name__ == "__main__":
    unittest.main()
