"""Unit tests for gradle/check_readme.py."""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

import check_readme


def _write_repo(root: Path, readme: str, version: str = "1.2.3", images: tuple[str, ...] = ("a.gif", "b.gif")) -> None:
    (root / "app").mkdir(parents=True)
    (root / "app" / "build.gradle").write_text(
        f'android {{\n    defaultConfig {{\n        versionName "{version}"\n    }}\n}}\n',
        encoding="utf-8",
    )
    (root / "images").mkdir()
    for name in images:
        (root / "images" / name).write_bytes(b"GIF89a")
    (root / "README.md").write_text(readme, encoding="utf-8")


GOOD_GALLERY = """### 功能

说明文字。

<p align="center">
  <img src="images/a.gif" width="200" alt="甲演示">
  <img src="images/b.gif" width="200" alt="乙演示">
</p>
<p align="center">
  <sub>甲　｜　乙</sub>
</p>

"""


def _readme(body: str = GOOD_GALLERY, version: str = "1.2.3") -> str:
    return f"# 项目\n\n当前版本：{version}\n\n## 使用指南\n\n{body}"


class CheckReadmeTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _violations(self, readme: str, version: str = "1.2.3", **kwargs) -> list[str]:
        _write_repo(self.root, readme, version=version, **kwargs)
        return check_readme.check_repo(self.root)

    def test_valid_readme_passes(self) -> None:
        self.assertEqual([], self._violations(_readme()))

    def test_version_mismatch_fails(self) -> None:
        violations = self._violations(_readme(version="1.2.2"))
        self.assertTrue(any("does not match app versionName" in item for item in violations))

    def test_missing_version_line_fails(self) -> None:
        readme = _readme().replace("当前版本：1.2.3", "")
        violations = self._violations(readme)
        self.assertTrue(any("missing '当前版本" in item for item in violations))

    def test_unreferenced_asset_fails(self) -> None:
        violations = self._violations(_readme(), images=("a.gif", "b.gif", "c.gif"))
        self.assertTrue(any("c.gif" in item and "never placed" in item for item in violations))

    def test_missing_referenced_asset_fails(self) -> None:
        readme = _readme().replace("images/b.gif", "images/missing.gif")
        violations = self._violations(readme)
        self.assertTrue(any("missing.gif" in item and "does not exist" in item for item in violations))

    def test_single_image_gallery_fails(self) -> None:
        readme = _readme(
            """### 功能

说明文字。

<p align="center">
  <img src="images/a.gif" width="200" alt="甲演示">
</p>
<p align="center">
  <sub>甲</sub>
</p>

"""
        )
        violations = self._violations(readme, images=("a.gif",))
        self.assertTrue(any("one-image gallery" in item for item in violations))

    def test_gallery_outside_h3_fails(self) -> None:
        readme = _readme().replace("### 功能\n\n说明文字。\n\n", "")
        violations = self._violations(readme)
        self.assertTrue(any("must be inside a ### feature section" in item for item in violations))

    def test_missing_caption_fails(self) -> None:
        readme = _readme().replace('<p align="center">\n  <sub>甲　｜　乙</sub>\n</p>\n', "")
        violations = self._violations(readme)
        self.assertTrue(any("no visible <sub> caption" in item for item in violations))

    def test_caption_label_count_must_match_images(self) -> None:
        readme = _readme().replace("<sub>甲　｜　乙</sub>", "<sub>甲</sub>")
        violations = self._violations(readme)
        self.assertTrue(any("caption has 1 label(s) for 2 image(s)" in item for item in violations))

    def test_gallery_too_many_images_fails(self) -> None:
        readme = _readme(
            """### 功能

说明文字。

<p align="center">
  <img src="images/a.gif" width="200" alt="甲演示">
  <img src="images/a.gif" width="200" alt="乙演示">
  <img src="images/a.gif" width="200" alt="丙演示">
  <img src="images/a.gif" width="200" alt="丁演示">
</p>
<p align="center">
  <sub>甲　｜　乙　｜　丙　｜　丁</sub>
</p>

"""
        )
        violations = self._violations(readme, images=("a.gif",))
        self.assertTrue(any("gallery has 4 images" in item for item in violations))

    def test_gallery_width_limit(self) -> None:
        readme = _readme().replace('width="200"', 'width="400"', 1)
        violations = self._violations(readme)
        self.assertTrue(any("exceeds 320px" in item for item in violations))

    def test_missing_alt_and_width_fails(self) -> None:
        readme = _readme().replace(' width="200" alt="甲演示"', ' alt="甲演示"', 1)
        readme = readme.replace(' alt="甲演示"', "", 1)
        violations = self._violations(readme)
        self.assertTrue(any("missing 'width'" in item for item in violations))
        self.assertTrue(any("missing 'alt'" in item for item in violations))

    def test_stacked_galleries_fail_without_text_between(self) -> None:
        second_gallery = """<p align="center">
  <img src="images/a.gif" width="200" alt="甲演示">
  <img src="images/b.gif" width="200" alt="乙演示">
</p>
<p align="center">
  <sub>甲　｜　乙</sub>
</p>

"""
        readme = _readme(GOOD_GALLERY + second_gallery)
        violations = self._violations(readme)
        self.assertTrue(any("stacked together" in item for item in violations))

    def test_header_icon_is_allowed_single_image(self) -> None:
        readme = _readme().replace(
            "# 项目\n\n当前版本：1.2.3",
            '# 项目\n\n<p align="center">\n  <img src="images/appicon.png" width="128" height="128" alt="图标">\n</p>\n\n当前版本：1.2.3',
        )
        self.assertEqual([], self._violations(readme, images=("appicon.png", "a.gif", "b.gif")))


if __name__ == "__main__":
    unittest.main()
