#!/usr/bin/env python3
"""
StarFlow verification harness CLI.

Lifecycle:
  python .agents/skills/verify-starflow/scripts/control_starflow.py launch [--run-id <id>]
  python .agents/skills/verify-starflow/scripts/control_starflow.py doctor [--run-id <id>] [--target robo|adb] [--serial <id>]
  python .agents/skills/verify-starflow/scripts/control_starflow.py drive <journey|all> [--run-id <id>]
  python .agents/skills/verify-starflow/scripts/control_starflow.py evidence [--run-id <id>]
  python .agents/skills/verify-starflow/scripts/control_starflow.py cleanup --run-id <id>

All transient scratch state lives under out/verify-starflow/runs/<run-id>/.
All proof artifacts live under out/verify-starflow/evidence/<run-id>/ and survive cleanup.
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import pathlib
import shutil
import subprocess
import sys
import uuid

JOURNEYS = (
    "navigation-shell",
    "text-translate-history",
    "manga-import-reader",
    "novel-import-reader",
    "settings-personalization",
)


def repo_root() -> pathlib.Path:
    # .agents/skills/verify-starflow/scripts/control_starflow.py -> repo root is 4 parents up
    here = pathlib.Path(__file__).resolve()
    root = here.parents[4]
    if not (root / "settings.gradle").is_file():
        raise SystemExit(f"ERROR: Could not locate StarFlow repo root from {here}")
    return root


def gradlew_cmd(root: pathlib.Path) -> list[str]:
    if os.name == "nt":
        return [str(root / "gradlew.bat")]
    return [str(root / "gradlew")]


def git_head(root: pathlib.Path) -> str:
    res = subprocess.run(
        ["git", "rev-parse", "--short", "HEAD"],
        cwd=root,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    return res.stdout.strip() if res.returncode == 0 else "unknown"


def runs_dir(root: pathlib.Path) -> pathlib.Path:
    return root / "out" / "verify-starflow" / "runs"


def evidence_base(root: pathlib.Path) -> pathlib.Path:
    return root / "out" / "verify-starflow" / "evidence"


def resolve_run_id(root: pathlib.Path, explicit: str | None) -> str:
    if explicit:
        return explicit
    base = runs_dir(root)
    if not base.is_dir():
        raise SystemExit("ERROR: No active verification run. Run `launch` first.")
    active = sorted(
        [p.name for p in base.iterdir() if p.is_dir() and (p / "session.json").is_file()]
    )
    if len(active) == 1:
        return active[0]
    if not active:
        raise SystemExit("ERROR: No active verification run found under out/verify-starflow/runs/. Run `launch` first.")
    raise SystemExit(
        f"ERROR: Multiple active verification runs exist ({', '.join(active)}). Pass --run-id <id> explicitly."
    )


def load_session(root: pathlib.Path, run_id: str) -> dict:
    session_file = runs_dir(root) / run_id / "session.json"
    if not session_file.is_file():
        raise SystemExit(f"ERROR: Verification run '{run_id}' does not exist ({session_file}). Run `launch` first.")
    return json.loads(session_file.read_text(encoding="utf-8"))


def cmd_launch(args: argparse.Namespace) -> int:
    root = repo_root()
    run_id = args.run_id or f"run-{dt.datetime.now().strftime('%Y%m%d-%H%M%S')}-{uuid.uuid4().hex[:6]}"
    run_dir = runs_dir(root) / run_id
    scratch_dir = run_dir / "scratch"
    ev_dir = evidence_base(root) / run_id

    if run_dir.exists():
        raise SystemExit(f"ERROR: Run '{run_id}' already exists at {run_dir}. Choose a new --run-id or clean it up first.")

    scratch_dir.mkdir(parents=True, exist_ok=True)
    ev_dir.mkdir(parents=True, exist_ok=True)

    head = git_head(root)
    session = {
        "run_id": run_id,
        "target": "robo",
        "git_head": head,
        "created_at": dt.datetime.now(dt.timezone.utc).isoformat(),
        "run_dir": str(run_dir),
        "scratch_dir": str(scratch_dir),
        "evidence_dir": str(ev_dir),
        "compiled": False,
    }
    session_file = run_dir / "session.json"
    session_file.write_text(json.dumps(session, indent=2) + "\n", encoding="utf-8")

    if not args.skip_compile:
        cmd = gradlew_cmd(root) + [":app:compileVerifyStarFlow", "--console=plain"]
        print(f"[launch] Compiling StarFlow verification driver (run_id={run_id})...")
        proc = subprocess.run(cmd, cwd=root)
        if proc.returncode != 0:
            print(f"[launch] Compilation failed (exit={proc.returncode}). Cleaning up incomplete run '{run_id}'...")
            shutil.rmtree(run_dir, ignore_errors=True)
            return proc.returncode
        session["compiled"] = True
        session_file.write_text(json.dumps(session, indent=2) + "\n", encoding="utf-8")

    print(json.dumps({
        "status": "ready",
        "run_id": run_id,
        "git_head": head,
        "scratch_dir": str(scratch_dir),
        "evidence_dir": str(ev_dir),
        "compiled": session["compiled"],
    }, indent=2))
    return 0


def read_sdk_dir(root: pathlib.Path) -> str | None:
    lp = root / "local.properties"
    if not lp.is_file():
        return None
    for line in lp.read_text(encoding="utf-8", errors="ignore").splitlines():
        if line.strip().startswith("sdk.dir="):
            return line.split("=", 1)[1].strip().replace("\\:", ":").replace("\\\\", "\\")
    return None


def cmd_doctor(args: argparse.Namespace) -> int:
    root = repo_root()
    checks: list[dict] = []
    ok = True

    def add_check(name: str, passed: bool, detail: str) -> None:
        nonlocal ok
        if not passed:
            ok = False
        checks.append({"check": name, "passed": passed, "detail": detail})

    head = git_head(root)
    add_check("repo_root", (root / "app" / "build.gradle").is_file(), f"{root} (HEAD={head})")

    sdk = read_sdk_dir(root)
    add_check("android_sdk", bool(sdk and pathlib.Path(sdk).is_dir()), sdk or "missing sdk.dir in local.properties")

    driver_src = root / "app" / "src" / "test" / "java" / "com" / "moe" / "starflow" / "verify" / "StarFlowJourneyDriverTest.kt"
    add_check("driver_source", driver_src.is_file(), str(driver_src))

    if args.target == "robo":
        try:
            run_id = resolve_run_id(root, args.run_id)
            session = load_session(root, run_id)
            head_match = session.get("git_head") == head
            add_check("active_session", True, f"run_id={run_id}, created_at={session.get('created_at')}")
            add_check("build_revision_match", head_match, f"session={session.get('git_head')} vs HEAD={head}")
            scratch_ok = pathlib.Path(session["scratch_dir"]).is_dir()
            ev_ok = pathlib.Path(session["evidence_dir"]).is_dir()
            add_check("isolated_dirs", scratch_ok and ev_ok, f"scratch={scratch_ok}, evidence={ev_ok}")
            compiled_class = (
                root / "app" / "build" / "tmp" / "kotlin-classes" / "debugUnitTest"
                / "com" / "moe" / "starflow" / "verify" / "StarFlowJourneyDriverTest.class"
            )
            add_check("driver_compiled", compiled_class.is_file(), str(compiled_class))
        except SystemExit as exc:
            add_check("active_session", False, str(exc))
    else:
        # Read-only ADB inspection; strictly obeys AGENTS.md & guard/ safety boundaries
        adb = shutil.which("adb")
        if not adb and sdk:
            candidate = pathlib.Path(sdk) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")
            if candidate.is_file():
                adb = str(candidate)
        add_check("adb_binary", bool(adb), adb or "adb not found")
        if adb:
            res = subprocess.run([adb, "devices", "-l"], capture_output=True, text=True, encoding="utf-8", errors="replace")
            lines = [ln.strip() for ln in res.stdout.splitlines()[1:] if ln.strip() and "\tdevice" in ln or " device " in ln]
            add_check("adb_devices_online", len(lines) > 0, "; ".join(lines) if lines else "no device attached")
            if args.serial:
                serial_found = any(ln.startswith(args.serial) for ln in lines)
                add_check("adb_serial_match", serial_found, f"requested serial={args.serial}")
            else:
                add_check(
                    "adb_explicit_serial_required",
                    False,
                    "Pass --serial <id> for an explicitly authorized test device or disposable emulator; never auto-drive a user's phone.",
                )

    report = {
        "status": "healthy" if ok else "unhealthy",
        "target": args.target,
        "git_head": head,
        "checks": checks,
        "stand_in_gaps": [
            "arm64-v8a JNI/Vulkan/ONNX/llama.cpp native inference (not executed on JVM)",
            "Live MediaProjection / AccessibilityService screen capture and SYSTEM_ALERT_WINDOW overlay z-order",
            "GPU pixel rendering and real Android system gesture insets",
        ] if args.target == "robo" else [],
    }
    print(json.dumps(report, indent=2))
    return 0 if ok else 1


def verify_feature_evidence(ev_dir: pathlib.Path, feature: str) -> tuple[bool, dict]:
    feat_dir = ev_dir / feature
    summary_file = feat_dir / "summary.json"
    if not summary_file.is_file():
        return False, {"feature": feature, "error": f"Missing {summary_file}"}
    summary = json.loads(summary_file.read_text(encoding="utf-8"))
    timeline_md = feat_dir / "timeline.md"
    timeline_json = feat_dir / "timeline.json"
    view_trees = sorted(p.name for p in feat_dir.glob("view-tree-*.txt"))
    states = sorted(p.name for p in feat_dir.glob("state-*.json"))
    passed = (
        bool(summary.get("passed"))
        and timeline_md.is_file()
        and timeline_json.is_file()
        and len(view_trees) >= 1
        and len(states) >= 1
    )
    return passed, {
        "feature": feature,
        "passed": passed,
        "step_count": summary.get("step_count", 0),
        "view_trees": view_trees,
        "states": states,
        "summary_path": str(summary_file),
    }


def cmd_drive(args: argparse.Namespace) -> int:
    root = repo_root()
    journey = args.journey
    if journey != "all" and journey not in JOURNEYS:
        raise SystemExit(f"ERROR: Unknown journey '{journey}'. Valid: {', '.join(JOURNEYS)}, all")

    run_id = resolve_run_id(root, args.run_id)
    session = load_session(root, run_id)
    scratch_dir = pathlib.Path(session["scratch_dir"]).resolve()
    ev_dir = pathlib.Path(session["evidence_dir"]).resolve()

    cmd = gradlew_cmd(root) + [
        ":app:verifyStarFlow",
        f"-PverifyJourney={journey}",
        f"-PverifyRunId={run_id}",
        f"-PverifyScratchDir={scratch_dir}",
        f"-PverifyEvidenceDir={ev_dir}",
        "--console=plain",
    ]
    print(f"[drive] Running journey '{journey}' (run_id={run_id})...")
    proc = subprocess.run(cmd, cwd=root)

    expected_features = list(JOURNEYS) if journey == "all" else [journey]
    results = []
    all_ok = proc.returncode == 0
    for feat in expected_features:
        ok, info = verify_feature_evidence(ev_dir, feat)
        if not ok:
            all_ok = False
        results.append(info)

    print(json.dumps({
        "status": "passed" if all_ok else "failed",
        "run_id": run_id,
        "journey": journey,
        "gradle_exit_code": proc.returncode,
        "evidence_dir": str(ev_dir),
        "results": results,
    }, indent=2))
    return 0 if all_ok else 1


def cmd_evidence(args: argparse.Namespace) -> int:
    root = repo_root()
    base = evidence_base(root)
    if args.run_id:
        ev_dir = base / args.run_id
    else:
        if not base.is_dir():
            raise SystemExit("ERROR: No evidence directory exists yet.")
        candidates = sorted([p for p in base.iterdir() if p.is_dir()], key=lambda p: p.stat().st_mtime, reverse=True)
        if not candidates:
            raise SystemExit("ERROR: No evidence runs found under out/verify-starflow/evidence/.")
        ev_dir = candidates[0]

    if not ev_dir.is_dir():
        raise SystemExit(f"ERROR: Evidence directory not found: {ev_dir}")

    features = sorted([p.name for p in ev_dir.iterdir() if p.is_dir()])
    entries = [verify_feature_evidence(ev_dir, f)[1] for f in features]
    print(json.dumps({
        "run_id": ev_dir.name,
        "evidence_dir": str(ev_dir),
        "features": entries,
    }, indent=2))
    return 0


def cmd_cleanup(args: argparse.Namespace) -> int:
    root = repo_root()
    rdir = runs_dir(root)
    removed: list[str] = []

    if args.all_runs:
        if rdir.is_dir():
            for child in sorted(rdir.iterdir()):
                if child.is_dir():
                    shutil.rmtree(child)
                    removed.append(child.name)
    else:
        run_id = resolve_run_id(root, args.run_id)
        target = rdir / run_id
        if target.is_dir():
            shutil.rmtree(target)
            removed.append(run_id)
        else:
            print(f"[cleanup] Run directory already absent: {target}")

    # Verify proof artifacts survived cleanup
    preserved: dict[str, int] = {}
    for rid in removed:
        ev_dir = evidence_base(root) / rid
        if ev_dir.is_dir():
            preserved[rid] = sum(1 for p in ev_dir.rglob("*") if p.is_file())

    print(json.dumps({
        "status": "cleaned",
        "removed_runs": removed,
        "preserved_evidence_file_counts": preserved,
        "evidence_base": str(evidence_base(root)),
    }, indent=2))
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="StarFlow verification harness CLI")
    sub = parser.add_subparsers(dest="command", required=True)

    p_launch = sub.add_parser("launch", help="Create isolated verification run workspace and compile driver")
    p_launch.add_argument("--run-id", help="Explicit run identifier (defaults to timestamp + random suffix)")
    p_launch.add_argument("--skip-compile", action="store_true", help="Skip pre-compiling the verification driver")
    p_launch.set_defaults(func=cmd_launch)

    p_doctor = sub.add_parser("doctor", help="Read-only health check for the verification target")
    p_doctor.add_argument("--run-id", help="Run identifier to inspect")
    p_doctor.add_argument("--target", choices=["robo", "adb"], default="robo", help="Target runtime (default: robo)")
    p_doctor.add_argument("--serial", help="Explicit ADB device serial (required when --target adb)")
    p_doctor.set_defaults(func=cmd_doctor)

    p_drive = sub.add_parser("drive", help="Drive a mapped user journey and capture proof artifacts")
    p_drive.add_argument("journey", help=f"Journey ID ({', '.join(JOURNEYS)}, or all)")
    p_drive.add_argument("--run-id", help="Run identifier from launch")
    p_drive.set_defaults(func=cmd_drive)

    p_ev = sub.add_parser("evidence", help="List and verify captured proof artifacts")
    p_ev.add_argument("--run-id", help="Run identifier (defaults to most recent evidence run)")
    p_ev.set_defaults(func=cmd_evidence)

    p_clean = sub.add_parser("cleanup", help="Remove run scratch workspace while preserving evidence")
    p_clean.add_argument("--run-id", help="Run identifier to clean up")
    p_clean.add_argument("--all-runs", action="store_true", help="Clean up all run scratch directories")
    p_clean.set_defaults(func=cmd_cleanup)

    return parser


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
