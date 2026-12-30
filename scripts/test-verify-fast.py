"""Exercise selection against a disposable Git history, without Gradle."""
from pathlib import Path
from tempfile import TemporaryDirectory
import shutil
import subprocess

with TemporaryDirectory() as tmp:
    root = Path(tmp)
    (root / "scripts").mkdir()
    shutil.copy(Path(__file__).with_name("verify-fast"), root / "scripts")

    def run(*args):
        return subprocess.check_output(args, cwd=root, text=True).strip()

    def change(source, name):
        path = root / f"core/src/{source}/kotlin/studio/otherstuff/ambulando/core/{name}.kt"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.touch()
        return path

    def commit():
        run("git", "add", ".")
        run("git", "-c", "user.name=fixture", "-c", "user.email=test@example.invalid",
            "commit", "--no-gpg-sign", "-m", "fixture")

    run("git", "init", "-q")
    test = change("test", "docs/DocumentModelTest")
    commit()
    verify = "scripts/verify-fast"
    assert run(verify, "--workload") == "full"
    source = change("main", "docs/DocumentBody")
    assert run(verify, "--workload") == "focused"
    commit()
    change("test", "goals/GoalTests")
    cmd = run(verify, "--base", "HEAD~1", "--dry-run")
    assert "core.docs.*" in cmd and "core.goals.GoalTests" in cmd
    assert run(verify, "--full", "--workload") == "full"
    source.unlink()
    assert run(verify, "--workload") == "full"
    source.touch()
    change("main", "sync/Unknown")
    assert run(verify, "--workload") == "full"
