#!/usr/bin/env python3
"""README release gate for StarFlow.

Checks that README.md reflects the current app version and that every demo
image is placed in a complete, labelled, centred gallery inside its section.

Run from the repository root:
    python gradle/check_readme.py

Exit code 0 means the README passed; 1 lists every violation with line info.
"""

from __future__ import annotations

import argparse
import re
import sys
from dataclasses import dataclass
from pathlib import Path

MAX_GALLERY_WIDTH = 320
MAX_GALLERY_IMAGES = 3
VERSION_LINE_RE = re.compile(r"当前版本[：:]\s*([0-9]+\.[0-9]+\.[0-9]+)")
VERSION_NAME_RE = re.compile(r'versionName\s+["\']([^"\']+)["\']')
HEADING_RE = re.compile(r"^(#{1,6})\s+\S")
CENTER_P_RE = re.compile(r'<p\s+align=["\']center["\']\s*>(.*?)</p>', re.I | re.S)
IMG_TAG_RE = re.compile(r"<img\b[^>]*>", re.I | re.S)
ATTR_RE = re.compile(r'([a-zA-Z-]+)\s*=\s*"([^"]*)"')
SUB_RE = re.compile(r"<sub>(.*?)</sub>", re.I | re.S)
CAPTION_AFTER_RE = re.compile(
    r'\s*<p\s+align=["\']center["\']\s*>\s*<sub>(.*?)</sub>\s*</p>', re.I | re.S
)
MD_IMAGE_RE = re.compile(r"!\[([^\]]*)\]\(([^)\s]+)(?:\s+\"[^\"]*\")?\)")
TAG_RE = re.compile(r"<[^>]+>")


@dataclass
class Gallery:
    start: int
    end: int
    caption_end: int
    line: int
    images: list[dict[str, str]]


def _line_of(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def _headings(text: str) -> list[tuple[int, int, str]]:
    headings: list[tuple[int, int, str]] = []
    offset = 0
    in_fence = False
    for raw_line in text.splitlines(keepends=True):
        stripped = raw_line.strip()
        if stripped.startswith("```"):
            in_fence = not in_fence
        elif not in_fence:
            match = HEADING_RE.match(stripped)
            if match:
                headings.append((offset, len(match.group(1)), stripped))
        offset += len(raw_line)
    return headings


def _attrs(tag: str) -> dict[str, str]:
    return {m.group(1).lower(): m.group(2) for m in ATTR_RE.finditer(tag)}


def _check_gallery(
    text: str,
    block: re.Match[str],
    first_h2: int,
    headings: list[tuple[int, int, str]],
    violations: list[str],
) -> Gallery | None:
    inner_start = block.start(1)
    imgs = list(IMG_TAG_RE.finditer(block.group(1)))
    if not imgs:
        return None

    line = _line_of(text, block.start())
    parsed: list[dict[str, str]] = []
    for img in imgs:
        attrs = _attrs(img.group(0))
        parsed.append(attrs)
        img_line = _line_of(text, inner_start + img.start())
        for required in ("src", "alt", "width"):
            if not attrs.get(required):
                violations.append(
                    f"README.md:{img_line}: <img> missing {required!r} — demos need src, alt and width."
                )
        width = attrs.get("width", "")
        if width and not width.isdigit():
            violations.append(f"README.md:{img_line}: image width {width!r} is not numeric.")
        elif width and int(width) > MAX_GALLERY_WIDTH:
            violations.append(
                f"README.md:{img_line}: image width {width} exceeds {MAX_GALLERY_WIDTH}px."
            )

    header_icon = (
        block.start() < first_h2
        and len(parsed) == 1
        and parsed[0].get("src") == "images/appicon.png"
    )
    if header_icon:
        return None

    section_level = None
    for heading_offset, level, _ in headings:
        if heading_offset <= block.start():
            section_level = level
    if section_level != 3:
        violations.append(
            f"README.md:{line}: image gallery must be inside a ### feature section, not the section intro."
        )

    if len(parsed) < 2:
        violations.append(
            f"README.md:{line}: one-image gallery — place at least two related images in the same centred row."
        )
    elif len(parsed) > MAX_GALLERY_IMAGES:
        violations.append(
            f"README.md:{line}: gallery has {len(parsed)} images (max {MAX_GALLERY_IMAGES}) — split into focused rows of 2–3."
        )

    caption_match = CAPTION_AFTER_RE.match(text, block.end())
    caption_end = block.end()
    if not caption_match:
        violations.append(
            f"README.md:{line}: image gallery has no visible <sub> caption directly below it."
        )
    else:
        caption_end = caption_match.end()
        raw_caption = TAG_RE.sub("", caption_match.group(1)).strip()
        labels = [part.strip() for part in re.split(r"[｜|→]", raw_caption) if part.strip()]
        if not labels:
            violations.append(f"README.md:{line}: image caption is empty.")
        elif len(labels) != len(parsed):
            violations.append(
                f"README.md:{line}: caption has {len(labels)} label(s) for {len(parsed)} image(s) — one label per image."
            )

    return Gallery(block.start(), block.end(), caption_end, line, parsed)


def check_repo(root: Path) -> list[str]:
    root = root.resolve()
    violations: list[str] = []
    readme_path = root / "README.md"
    if not readme_path.is_file():
        return ["README.md: file is missing."]
    text = readme_path.read_text(encoding="utf-8")

    # Version marker must match app/build.gradle.
    build_gradle = root / "app" / "build.gradle"
    version_match = None
    if build_gradle.is_file():
        m = VERSION_NAME_RE.search(build_gradle.read_text(encoding="utf-8"))
        if m:
            version_match = m.group(1)
    if not version_match:
        violations.append("app/build.gradle: cannot find versionName to compare with README.")
    readme_versions = VERSION_LINE_RE.findall(text)
    if not readme_versions:
        violations.append("README.md: missing '当前版本：X.Y.Z' line — update README for every release.")
    else:
        for readme_version in readme_versions:
            if version_match and readme_version != version_match:
                violations.append(
                    f"README.md: '当前版本：{readme_version}' does not match app versionName '{version_match}'."
                )

    headings = _headings(text)
    h2_positions = [offset for offset, level, _ in headings if level == 2]
    first_h2 = h2_positions[0] if h2_positions else len(text)

    galleries: list[Gallery] = []
    centered_spans: list[tuple[int, int]] = []
    for block in CENTER_P_RE.finditer(text):
        inner_start = block.start(1)
        imgs = list(IMG_TAG_RE.finditer(block.group(1)))
        centered_spans.append((block.start(), block.end()))
        if not imgs:
            continue
        gallery = _check_gallery(text, block, first_h2, headings, violations)
        if gallery is not None:
            galleries.append(gallery)
            # line position of each image inside block for diagnostics later
    # Every HTML <img> must live inside a centred <p>.
    for img in IMG_TAG_RE.finditer(text):
        if not any(start <= img.start() < end for start, end in centered_spans):
            violations.append(
                f"README.md:{_line_of(text, img.start())}: <img> must be inside a centred <p align=\"center\"> gallery."
            )

    # Consecutive galleries need real explanatory text between them.
    galleries.sort(key=lambda g: g.start)
    for previous, current in zip(galleries, galleries[1:]):
        between = text[previous.caption_end:current.start]
        if not between.strip():
            violations.append(
                f"README.md:{current.line}: image galleries are stacked together — keep explanatory text between galleries and place each group in its own feature section."
            )

    # Collect every referenced local image (HTML + Markdown).
    refs: list[tuple[str, int]] = []
    for img in IMG_TAG_RE.finditer(text):
        src = _attrs(img.group(0)).get("src", "").strip()
        if src and not re.match(r"https?://", src, re.I):
            refs.append((src, _line_of(text, img.start())))
    for md in MD_IMAGE_RE.finditer(text):
        alt = md.group(1).strip()
        target = md.group(2).strip()
        if re.match(r"https?://", target, re.I):
            continue
        if not alt:
            violations.append(
                f"README.md:{_line_of(text, md.start())}: Markdown image is missing alt text."
            )
        refs.append((target, _line_of(text, md.start())))
    for target, line in refs:
        candidate = (root / target).resolve()
        if not candidate.exists():
            violations.append(f"README.md:{line}: referenced image '{target}' does not exist.")

    referenced = {target.replace("\\", "/") for target, _ in refs}
    images_dir = root / "images"
    if images_dir.is_dir():
        for asset in sorted(images_dir.rglob("*")):
            if not asset.is_file():
                continue
            rel = asset.relative_to(root).as_posix()
            if rel not in referenced:
                violations.append(
                    f"{rel}: image asset is never placed in README — add it to the matching feature section or remove it."
                )

    return violations


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Check StarFlow README version and demo-image layout.")
    parser.add_argument(
        "--root",
        type=Path,
        default=Path(__file__).resolve().parent.parent,
        help="Repository root (defaults to the parent of gradle/).",
    )
    args = parser.parse_args(argv)
    violations = check_repo(args.root)
    if violations:
        print(f"README gate failed ({len(violations)} violation(s)):")
        for violation in violations:
            print(f"  - {violation}")
        return 1
    print("README gate passed: version marker matches app/build.gradle; all images are placed and labelled.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
