"""Regression guard for Android's pre-process window and themed first frame."""
import pathlib
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parent.parent
ANDROID = ROOT / "android/app/src/main"
NS = "{http://schemas.android.com/apk/res/android}"


class StartupThemeTests(unittest.TestCase):
    def test_launcher_has_its_own_preview_theme_not_global_light_theme(self):
        manifest = ET.parse(ANDROID / "AndroidManifest.xml").getroot()
        activity = next(a for a in manifest.findall("./application/activity")
                        if a.get(NS + "name") == ".MainActivity")
        self.assertEqual(activity.get(NS + "theme"), "@style/MyGoLaunchTheme")
        styles = ET.parse(ANDROID / "res/values/styles.xml").getroot()
        base = styles.find("./style[@name='MyGoLaunchThemeBase']")
        items = {i.get("name"): i.text for i in base.findall("item")}
        self.assertEqual(items["android:windowDisablePreview"], "true")
        self.assertEqual(items["android:windowBackground"], "#141414")
        self.assertEqual(styles.find("./style[@name='MyGoLaunchTheme']").get("parent"),
                         "MyGoLaunchThemeBase")

    def test_modern_system_splash_uses_nonwhite_fallback(self):
        style = ET.parse(ANDROID / "res/values-v31/styles.xml").getroot().find(
            "./style[@name='MyGoLaunchTheme']")
        self.assertEqual(style.get("parent"), "MyGoLaunchThemeBase")
        self.assertEqual(style.find("./item[@name='android:windowSplashScreenBackground']").text,
                         "#141414")


if __name__ == "__main__":
    unittest.main()
