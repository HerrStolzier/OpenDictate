"""Executable repository contracts replacing mechanically enforceable doc prose."""

from __future__ import annotations

import importlib.util
import json
import py_compile
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

SPEC = importlib.util.spec_from_file_location("check_doc_links", ROOT / "scripts/check-doc-links.py")
DOC_LINKS = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(DOC_LINKS)

# Maximum size of local agent instructions (AGENTS.md and CHECKS.md), locked in
# after blinded A/B/C ablation. CLAUDE.md is synced from HerrStolzier/claude-config.
MAX_AGENTS_BYTES = 1_500
MAX_CHECKS_BYTES = 1_500

FORBIDDEN_CORE_IMPORTS = re.compile(
    r"^\s*import\s+(?:AppKit|AVFoundation|AVFAudio|Security|Carbon|Cocoa|WebKit|Network)\b",
    re.MULTILINE,
)
FORBIDDEN_CORE_GLOBALS = (
    "URLSession",
    "UserDefaults.standard",
    "FileManager.default",
    "NSWorkspace",
    "ProcessInfo.processInfo",
    "NotificationCenter.default",
)

ENV_API_KEY_READS = re.compile(
    r"""
    ProcessInfo\.processInfo\.environment\s*\[\s*["']OPENAI_API_KEY["']\s*\]
    | std::env::var(?:_os)?\s*\(\s*"OPENAI_API_KEY"\s*\)
    | env::var(?:_os)?\s*\(\s*"OPENAI_API_KEY"\s*\)
    | Environment\.GetEnvironmentVariable\s*\(\s*"OPENAI_API_KEY"\s*\)
    | os\.(?:environ(?:\.get)?\s*[\[\(]|getenv\s*\()\s*["']OPENAI_API_KEY["']
    | \$\{?OPENAI_API_KEY\}?
    """,
    re.VERBOSE,
)

SECRET_PATTERNS = re.compile(
    r"""
    \bsk-(?:proj|live|ant)-[A-Za-z0-9_-]{20,}
    | \bghp_[A-Za-z0-9]{30,}
    | \bgithub_pat_[A-Za-z0-9_]{30,}
    | \bAKIA[0-9A-Z]{16}\b
    | -----BEGIN\ (?:RSA|EC|OPENSSH|DSA|PGP)?\ ?PRIVATE\ KEY-----
    """,
    re.VERBOSE,
)

CONFLICT_MARKERS = re.compile(r"^(?:<{7} |={7}$|>{7} )", re.MULTILINE)

USER_DOCS_REQUIRING_TLDR = (
    "README.md",
    "PRIVACY.md",
    "SECURITY.md",
    "TRADEMARKS.md",
    "docs/mac-details.md",
    "docs/lokales-modell.md",
    "docs/release-plans/installationsanleitung.md",
    "linux/README.md",
    "linux/README.de.md",
)

TEXT_SUFFIXES = {
    ".md", ".py", ".sh", ".swift", ".rs", ".cs", ".yml", ".yaml",
    ".json", ".js", ".html", ".css", ".toml", ".xml", ".csproj",
}


def tracked_files() -> list[str]:
    out = subprocess.check_output(["git", "ls-files"], cwd=ROOT, text=True)
    return [line for line in out.splitlines() if line]


class RepoContractTests(unittest.TestCase):
    def test_swift_package_targets_swift6_and_macos14(self) -> None:
        text = (ROOT / "Package.swift").read_text(encoding="utf-8")
        first_line = text.splitlines()[0]
        self.assertRegex(first_line, r"^//\s*swift-tools-version:\s*6\.\d+")
        self.assertIn(".macOS(.v14)", text)

    def test_opendictate_core_stays_pure(self) -> None:
        core_dir = ROOT / "Sources/OpenDictateCore"
        swift_files = sorted(core_dir.rglob("*.swift"))
        self.assertTrue(swift_files, "Expected Swift files in Sources/OpenDictateCore")
        violations: list[str] = []
        for path in swift_files:
            rel = path.relative_to(ROOT).as_posix()
            text = path.read_text(encoding="utf-8")
            for match in FORBIDDEN_CORE_IMPORTS.finditer(text):
                violations.append(f"{rel}: forbidden import {match.group(0).strip()!r}")
            for token in FORBIDDEN_CORE_GLOBALS:
                if token in text:
                    violations.append(f"{rel}: forbidden global/networking symbol {token!r}")
        self.assertEqual(violations, [], "\n".join(violations))

    def test_no_api_key_read_from_process_environment(self) -> None:
        roots = (
            "Sources",
            "linux/src",
            "windows/OpenDictate.Core",
            "windows/OpenDictate.App",
            "ios/App",
            "ios/Shared",
            "scripts",
            "script",
        )
        violations: list[str] = []
        for rel in tracked_files():
            if not any(rel.startswith(prefix + "/") for prefix in roots):
                continue
            if rel.startswith("scripts/tests/"):
                continue
            path = ROOT / rel
            if path.suffix not in {".swift", ".rs", ".cs", ".py", ".sh"}:
                continue
            text = path.read_text(encoding="utf-8", errors="ignore")
            for match in ENV_API_KEY_READS.finditer(text):
                line = text.count("\n", 0, match.start()) + 1
                violations.append(f"{rel}:{line}: reads OPENAI_API_KEY from environment")
        self.assertEqual(violations, [], "\n".join(violations))

    def test_no_committed_secrets_or_private_keys(self) -> None:
        violations: list[str] = []
        for rel in tracked_files():
            if rel.startswith(("Tests/", "scripts/tests/", "fixtures/")):
                continue
            path = ROOT / rel
            if path.suffix not in TEXT_SUFFIXES:
                continue
            text = path.read_text(encoding="utf-8", errors="ignore")
            if SECRET_PATTERNS.search(text):
                violations.append(rel)
        self.assertEqual(violations, [], f"Potential secret pattern in: {violations}")

    def test_no_merge_conflict_markers(self) -> None:
        violations: list[str] = []
        for rel in tracked_files():
            path = ROOT / rel
            if path.suffix not in TEXT_SUFFIXES:
                continue
            text = path.read_text(encoding="utf-8", errors="ignore")
            if CONFLICT_MARKERS.search(text):
                violations.append(rel)
        self.assertEqual(violations, [], f"Merge conflict markers found in: {violations}")

    def test_website_remains_dependency_free(self) -> None:
        website = ROOT / "website"
        forbidden = ("package.json", "package-lock.json", "yarn.lock", "pnpm-lock.yaml", "node_modules")
        present = [name for name in forbidden if (website / name).exists()]
        self.assertEqual(present, [], f"Forbidden dependency artifacts in website/: {present}")

    def test_linux_cargo_and_pkgbuild_versions_match(self) -> None:
        cargo = (ROOT / "linux/Cargo.toml").read_text(encoding="utf-8")
        pkgbuild = (ROOT / "linux/packaging/arch/PKGBUILD").read_text(encoding="utf-8")
        cargo_ver = re.search(r'^version\s*=\s*"([^"]+)"', cargo, re.MULTILINE)
        pkg_ver = re.search(r"^pkgver=([^\s]+)", pkgbuild, re.MULTILINE)
        self.assertIsNotNone(cargo_ver)
        self.assertIsNotNone(pkg_ver)
        self.assertEqual(cargo_ver.group(1), pkg_ver.group(1))

    def test_python_scripts_compile_cleanly(self) -> None:
        py_files = [
            ROOT / rel
            for rel in tracked_files()
            if rel.endswith(".py") and rel.startswith((".claude/", ".github/scripts/", "scripts/"))
        ]
        self.assertTrue(py_files)
        with tempfile.TemporaryDirectory() as tmp:
            for index, path in enumerate(py_files):
                py_compile.compile(str(path), cfile=str(Path(tmp) / f"mod_{index}.pyc"), doraise=True)

    def test_shell_scripts_pass_bash_syntax_check(self) -> None:
        sh_files = [ROOT / rel for rel in tracked_files() if rel.endswith(".sh")]
        self.assertTrue(sh_files)
        for path in sh_files:
            result = subprocess.run(["bash", "-n", str(path)], capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, f"bash -n failed for {path.relative_to(ROOT)}: {result.stderr}")

    def test_claude_hooks_and_agents_are_wired_to_existing_scripts(self) -> None:
        settings_path = ROOT / ".claude/settings.json"
        settings = json.loads(settings_path.read_text(encoding="utf-8"))
        self.assertIn("hooks", settings)
        commands: list[str] = []
        for groups in settings["hooks"].values():
            for group in groups:
                for hook in group.get("hooks", []):
                    if "command" in hook:
                        commands.append(hook["command"])
        self.assertTrue(commands, "Expected hook commands in .claude/settings.json")
        for cmd in commands:
            for ref in re.findall(r"\$CLAUDE_PROJECT_DIR/([^\s\"']+)", cmd):
                self.assertTrue((ROOT / ref).is_file(), f"Missing hook target: {ref}")

        agent_dir = ROOT / ".claude/agents"
        agents = sorted(agent_dir.glob("*.md"))
        self.assertTrue(agents, "Expected agent definitions under .claude/agents/")
        for agent in agents:
            text = agent.read_text(encoding="utf-8")
            self.assertTrue(text.startswith("---\n"), f"{agent.name} missing YAML frontmatter")
            end = text.find("\n---\n", 4)
            self.assertGreater(end, 4, f"{agent.name} unterminated YAML frontmatter")
            frontmatter = text[4:end]
            self.assertRegex(frontmatter, re.compile(r"^name:\s*\S+", re.MULTILINE), f"{agent.name} missing name")
            self.assertRegex(frontmatter, re.compile(r"^tools:\s*\S+", re.MULTILINE), f"{agent.name} missing tools")
            for ref in re.findall(r"\$CLAUDE_PROJECT_DIR/([^\s\"'\\]+)", frontmatter):
                self.assertTrue((ROOT / ref).is_file(), f"{agent.name} references missing hook: {ref}")

    def test_github_workflows_pin_actions_and_keep_linux_separate(self) -> None:
        workflows = sorted((ROOT / ".github/workflows").glob("*.yml"))
        self.assertTrue(workflows)
        unpinned: list[str] = []
        for wf in workflows:
            for lineno, line in enumerate(wf.read_text(encoding="utf-8").splitlines(), 1):
                match = re.search(r"\buses:\s*([^\s#]+)", line)
                if not match:
                    continue
                ref = match.group(1)
                if not ref.startswith("./") and not re.search(r"@[0-9a-f]{40}$", ref):
                    unpinned.append(f"{wf.name}:{lineno}: {ref}")
        self.assertEqual(unpinned, [], f"Unpinned external actions: {unpinned}")

        swift_wf = (ROOT / ".github/workflows/checks.yml").read_text(encoding="utf-8")
        self.assertNotIn("check-linux.sh", swift_wf)
        self.assertNotIn("linux/Cargo.toml", swift_wf)

    def test_user_facing_docs_open_with_tldr(self) -> None:
        failures: list[str] = []
        for rel in USER_DOCS_REQUIRING_TLDR:
            lines = (ROOT / rel).read_text(encoding="utf-8").splitlines()
            head = lines[:20]
            tldr_idx = next((i for i, line in enumerate(head) if "TL;DR" in line), None)
            if tldr_idx is None or tldr_idx > 10:
                failures.append(f"{rel}: missing TL;DR within first 10 lines")
                continue
            bullets = [line for line in lines[tldr_idx : tldr_idx + 15] if line.lstrip().startswith("- ")]
            if len(bullets) < 3:
                failures.append(f"{rel}: TL;DR has fewer than 3 bullet points")
        self.assertEqual(failures, [], "\n".join(failures))

    def test_local_markdown_links_are_valid(self) -> None:
        self.assertEqual(DOC_LINKS.check(ROOT), [])

    def test_root_agent_contract_hygiene_and_budget(self) -> None:
        special_names = {"AGENTS.md", "CLAUDE.md", "SKILL.md", "SOUL.md"}
        orphans = [rel for rel in tracked_files() if Path(rel).name in special_names and "/" in rel]
        self.assertEqual(orphans, [], f"Orphan agent-instruction files outside repo root: {orphans}")

        claude_text = (ROOT / "CLAUDE.md").read_text(encoding="utf-8")
        self.assertTrue(claude_text.startswith("@AGENTS.md"), "CLAUDE.md must include @AGENTS.md on line 1")

        agents_text = (ROOT / "AGENTS.md").read_text(encoding="utf-8")
        self.assertIn("hermes/ergebnisse/", agents_text, "AGENTS.md must retain the hermes/ergebnisse/ data guard")

        agents_bytes = (ROOT / "AGENTS.md").stat().st_size
        self.assertLessEqual(
            agents_bytes,
            MAX_AGENTS_BYTES,
            f"AGENTS.md ({agents_bytes} B) exceeds budget ({MAX_AGENTS_BYTES} B)",
        )

        checks_bytes = (ROOT / "CHECKS.md").stat().st_size
        self.assertLessEqual(
            checks_bytes,
            MAX_CHECKS_BYTES,
            f"CHECKS.md ({checks_bytes} B) exceeds budget ({MAX_CHECKS_BYTES} B)",
        )

    def test_report_scripts_never_overwrite_output(self) -> None:
        # Offline measurement/evaluation scripts must use exclusive creation ('x') or atomic link,
        # never truncating 'w' mode on user-supplied --output paths.
        for rel in (
            "scripts/evaluate-transcripts.py",
            "scripts/compare-engines.py",
            "scripts/measure-process.py",
        ):
            text = (ROOT / rel).read_text(encoding="utf-8")
            self.assertNotRegex(
                text,
                r'\.open\(\s*["\']w["\']',
                f"{rel} must not open --output in truncating 'w' mode",
            )
            self.assertTrue(
                bool(re.search(r'\.open\(\s*["\']x["\']', text)) or "os.link(" in text,
                f"{rel} must use exclusive 'x' open or atomic os.link for output safety",
            )

    def test_no_unreferenced_plan_docs(self) -> None:
        tracked = tracked_files()
        md_texts = {
            rel: (ROOT / rel).read_text(encoding="utf-8", errors="ignore")
            for rel in tracked
            if rel.endswith(".md")
        }
        orphans: list[str] = []
        for rel in tracked:
            if not rel.startswith("docs/") or not rel.endswith("-plan.md"):
                continue
            if rel.startswith(("docs/archive/", "docs/release-plans/")):
                continue
            name = Path(rel).name
            if not any(src != rel and name in txt for src, txt in md_texts.items()):
                orphans.append(rel)
        self.assertEqual(orphans, [], f"Unreferenced active plan docs found: {orphans}")


if __name__ == "__main__":
    unittest.main()
