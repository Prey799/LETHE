from pathlib import Path
import re
import unittest
from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
MAIN = (ROOT / 'LETHE-One.ps1').read_text(encoding='utf-8-sig')


def coords(expr: str):
    m = re.search(expr, MAIN)
    if not m:
        raise AssertionError(f'Missing main form coordinate: {expr}')
    return tuple(map(int, m.groups()))


class TestDarkUiLayout(unittest.TestCase):
    def test_banner_preserves_source_aspect_ratio(self):
        with Image.open(ROOT / 'assets' / 'lethe-header.png') as img:
            expected = img.width / img.height
        width, height = coords(r'\$headerBox\.Size=New-Object Drawing\.Size\((\d+),(\d+)\)')
        self.assertAlmostEqual(width / height, expected, delta=.03)
        self.assertIn('PictureBoxSizeMode]::Zoom', MAIN)
        self.assertNotIn('PictureBoxSizeMode]::StretchImage', MAIN)

    def test_main_window_has_no_vertical_collisions(self):
        _, h = coords(r'\$form\.ClientSize=New-Object Drawing\.Size\((\d+),(\d+)\)')
        _, header_y = coords(r'\$headerBox\.Location=New-Object Drawing\.Point\((\d+),(\d+)\)')
        _, header_h = coords(r'\$headerBox\.Size=New-Object Drawing\.Size\((\d+),(\d+)\)')
        _, status_y = coords(r'\$statusPanel\.Location=New-Object Drawing\.Point\((\d+),(\d+)\)')
        _, traffic_y = coords(r'\$trafficPanel\.Location=New-Object Drawing\.Point\((\d+),(\d+)\)')
        (btn_y,) = coords(r"\$connect=MkBtn 'ПОДКЛЮЧИТЬ' 24 (\d+) 319 45")
        (settings_y,) = coords(r"\$settings=MkBtn 'НАСТРОЙКИ' 24 (\d+) 319 43")
        logs_x, logs_y, logs_w, logs_h = coords(r"\$logsBtn=MkBtn 'ЛОГИ' (\d+) (\d+) (\d+) (\d+)")
        exit_x, exit_y, exit_w, exit_h = coords(r"\$exitBtn=MkBtn 'ВЫХОД' (\d+) (\d+) (\d+) (\d+)")
        feedback_x, feedback_y = coords(r'\$script:feedback\.Location=\[Drawing.Point\]::new\((\d+),(\d+)\)')
        feedback_w, _ = coords(r'\$script:feedback\.Size=\[Drawing.Size\]::new\((\d+),(\d+)\)')
        (window_w, _) = coords(r'\$form\.ClientSize=New-Object Drawing\.Size\((\d+),(\d+)\)')
        self.assertLess(header_y + header_h, status_y)
        self.assertLess(status_y + 126, traffic_y)
        self.assertLess(traffic_y + 136, btn_y)
        self.assertLess(btn_y + 45, settings_y)
        self.assertLess(settings_y + 43, logs_y)
        self.assertLess(logs_y + logs_h, h)
        self.assertEqual(logs_y, exit_y)
        self.assertEqual(feedback_y, logs_y)
        self.assertLess(feedback_x + feedback_w, logs_x)
        self.assertLess(logs_x + logs_w, exit_x)
        self.assertLess(exit_x + exit_w, window_w)
        self.assertLess(exit_y + exit_h, h)

    def test_dwm_theme_is_optional_and_propagates(self):
        self.assertIn('DwmSetWindowAttribute', MAIN)
        self.assertIn('Set-LetheDarkTitleBar $form', MAIN)
        self.assertIn('Add_HandleCreated', MAIN)
        self.assertIn('catch (DllNotFoundException)', MAIN)
        self.assertIn('catch (EntryPointNotFoundException)', MAIN)
        for rel, name, expected_count in [
            ('scripts/Settings-Panel.ps1', '$d', 1),
            ('scripts/Settings-Panel.ps1', '$pd', 1),
            ('scripts/Deployment-Panel.ps1', '$d', 1),
            ('scripts/Deployment-Panel.ps1', '$rd', 1),
        ]:
            self.assertEqual((ROOT/rel).read_text(encoding='utf-8-sig').count('Set-LetheDarkTitleBar '+name+'\n'), expected_count)

    def test_package_versions_agree(self):
        self.assertIn("$form.Text='LETHE | 0.7.4.3'", MAIN)
        self.assertIn("('LETHE v0.7.4.3 / '+$Action.ToUpper())", (ROOT/'scripts/Entry-One.ps1').read_text(encoding='utf-8-sig'))
        self.assertIn("version='0.7.4.3'", (ROOT/'scripts/02-Start-One.ps1').read_text(encoding='utf-8-sig'))
        self.assertIn('AssemblyVersion("0.7.4.3")', (ROOT/'src/AppHost.cs').read_text(encoding='utf-8-sig'))
        self.assertIn('AppVersion "0.7.4.3"', (ROOT/'build/installer.iss').read_text())


if __name__ == '__main__':
    unittest.main()
