"""Local checks for App-owned Markdown and project skill entry points."""

import re
import subprocess
import unittest
from pathlib import Path
from urllib.parse import unquote, urlsplit

import yaml

ROOT = Path(__file__).resolve().parents[2]
SKILLS = ROOT / ".agents/skills"


def relative_links(path, source):
    fence = None
    for line in source.splitlines():
        marker = line.lstrip()[:3]
        if marker in ("```", "~~~"):
            if not fence:
                fence = marker
            elif marker == fence:
                fence = None
            continue
        if fence:
            continue
        for target in re.findall(r"\]\(([^)]+)\)", line):
            url = urlsplit(target.split(' "', 1)[0].strip("<>"))
            if url.path and not url.scheme and not url.netloc and not url.path.startswith("/"):
                yield (path.parent / unquote(url.path)).resolve()


class DocumentationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        files = subprocess.check_output(
            ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard", "--", "*.md"],
            cwd=ROOT,
        ).decode("utf-8").split("\0")
        cls.docs = {
            ROOT / name: (ROOT / name).read_text(encoding="utf-8")
            for name in files if name and (ROOT / name).is_file()
        }
        cls.links = {path: set(relative_links(path, text)) for path, text in cls.docs.items()}

    def test_relative_links(self):
        errors = [f"{path.relative_to(ROOT)} -> {target}"
                  for path, targets in self.links.items() for target in targets if not target.exists()]
        self.assertFalse(errors, "\n".join(errors))

    def test_readme_pairs(self):
        switches = {
            "README.md": "**English** | [简体中文](README_ZH.md)",
            "README_ZH.md": "[English](README.md) | **简体中文**",
        }
        modules = {ROOT} | {p.parent for p in self.docs if p.name in switches and p.is_relative_to(ROOT / "app")}
        for directory in modules:
            for name, switch in switches.items():
                with self.subTest(directory=directory, name=name):
                    self.assertEqual(self.docs[directory / name].partition("\n")[0], switch)

    def test_agent_routes(self):
        seen = set()
        pending = [ROOT / "AGENTS.md"]
        while pending:
            current = pending.pop()
            if current in seen:
                continue
            seen.add(current)
            pending.extend(self.links[current].intersection(self.docs))
        missing = [
            str(p.relative_to(ROOT)) for p in self.docs.keys() - seen
            if p.is_relative_to(ROOT / "doc") or p.name == "SKILL.md"
        ]
        self.assertFalse(missing, f"Unreachable from AGENTS.md: {missing}")

    def test_skill_packages(self):
        for directory in SKILLS.iterdir():
            if not directory.is_dir():
                continue
            with self.subTest(skill=directory.name):
                entry = directory / "SKILL.md"
                match = re.match(r"^---\n(.+?)\n---\n", self.docs[entry], re.DOTALL)
                self.assertIsNotNone(match)
                header = yaml.safe_load(match[1])
                self.assertEqual(header["name"], directory.name)
                self.assertIsInstance(header["description"], str)
                self.assertTrue(header["description"].strip())
                for folder in ("references", "assets"):
                    for resource in (directory / folder).rglob("*.md"):
                        self.assertIn(resource, self.links[entry])
