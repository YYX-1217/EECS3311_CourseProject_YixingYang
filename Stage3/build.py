"""Run from a full Git checkout with Python 3, Git, Maven and JDK 21 on PATH."""

from io import BytesIO
from pathlib import Path
import shutil
import subprocess
import tempfile
from zipfile import ZipFile


# Later Stage 2 commits use the same Maven coordinates but change demo's output.
STAGE2_REVISION = "a0af1b8a2c145648980e2595cedd08ea8b6e474f"
STAGE3 = Path(__file__).resolve().parent


def main():
    maven = shutil.which("mvn")
    if not maven:
        raise SystemExit("Maven must be on PATH.")
    archive = subprocess.check_output([
        "git", "-C", str(STAGE3.parent), "archive", "--format=zip",
        STAGE2_REVISION, "Stage2/pom.xml", "Stage2/src",
    ])
    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory)
        with ZipFile(BytesIO(archive)) as sources:
            sources.extractall(work)
        # Isolate the baseline SNAPSHOT from the user's ordinary Stage 2 builds.
        args = [maven, "-B", "-ntp", f"-Dmaven.repo.local={work / 'm2'}"]
        subprocess.run([*args, "clean", "install"], cwd=work / "Stage2", check=True)
        subprocess.run([*args, "clean", "package"], cwd=STAGE3 / "eval", check=True)
    shutil.copyfile(STAGE3 / "eval/target/my-agent.jar", STAGE3 / "course-demo/my-agent.jar")


if __name__ == "__main__":
    main()
