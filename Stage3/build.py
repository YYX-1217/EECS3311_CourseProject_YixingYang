"""Run from a full Git checkout with Python 3, Git, Maven and JDK 21 on PATH."""

import argparse
import hashlib
from io import BytesIO
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
from xml.etree import ElementTree
from zipfile import ZipFile


STAGE3 = Path(__file__).resolve().parent
DEPLOYED_FILES = (
    ".dockerignore", "Dockerfile", "evaluate.py", "java_session.py",
    "local_model.py", "preflight.py", "requirement.md",
)


def source_fingerprint():
    """Hash the build, Java sources and deployed configuration with canonical line endings."""
    files = [STAGE3 / "build.py", STAGE3 / "eval/pom.xml",
             *(STAGE3 / "eval/src").rglob("*.java"),
             *(STAGE3 / "course-demo" / name for name in DEPLOYED_FILES)]
    entries = {
        file.relative_to(STAGE3).as_posix():
        hashlib.sha256(file.read_bytes().replace(b"\r\n", b"\n")).hexdigest()
        for file in files
    }
    canonical = json.dumps(entries, sort_keys=True, separators=(",", ":")).encode()
    return hashlib.sha256(canonical).hexdigest()


def test_summary(module):
    reports = sorted((module / "target/surefire-reports").glob("TEST-*.xml"))
    if not reports:
        raise RuntimeError(f"Missing Surefire XML for {module.name}")
    suites = []
    for report in reports:
        suite = ElementTree.parse(report).getroot()
        counts = dict(name=suite.attrib["name"])
        for key in ("tests", "failures", "errors", "skipped"):
            counts[key] = int(suite.attrib[key])
        if counts["tests"] != len(suite.findall("testcase")):
            raise RuntimeError(f"Inconsistent Surefire counts for {suite.attrib['name']}")
        suites.append(counts)
    totals = {key: sum(s[key] for s in suites) for key in ("tests", "failures", "errors", "skipped")}
    totals["passed"] = totals["tests"] - sum(totals[k] for k in ("failures", "errors", "skipped"))
    return dict(**totals, suites=suites)


def publish_jar(expected_revision, fingerprint):
    built = STAGE3 / "eval/target/my-agent.jar"
    destination = STAGE3 / "course-demo/my-agent.jar"
    with ZipFile(built) as jar:
        manifest = jar.read("META-INF/MANIFEST.MF").decode().replace("\r\n ", "").splitlines()
    if (f"Stage2-Revision: {expected_revision}" not in manifest
            or f"Stage3-Source-SHA256: {fingerprint}" not in manifest
            or "Main-Class: EvalMain" not in manifest):
        raise RuntimeError("The newly built JAR manifest does not match the evaluation sources.")
    with tempfile.NamedTemporaryFile(prefix="my-agent-", suffix=".tmp", dir=destination.parent,
                                     delete=False) as handle:
        staged = Path(handle.name)
    try:
        shutil.copyfile(built, staged)
        content = built.read_bytes()
        if content != staged.read_bytes():
            raise RuntimeError("The course-demo JAR copy differs from the build artifact.")
        staged.replace(destination)
        return hashlib.sha256(content).hexdigest()
    finally:
        staged.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verification", type=Path, help="Write source, JAR and Surefire verification as JSON")
    options = parser.parse_args()
    maven = shutil.which("mvn")
    if not maven:
        raise SystemExit("Maven must be on PATH.")
    git = ["git", "-C", str(STAGE3.parent)]
    # Fetch first so an out-of-date clone cannot silently supply the evaluation target.
    subprocess.run([*git, "fetch", "--no-tags", "origin", "refs/heads/main"], check=True)
    stage2_revision = subprocess.check_output(
        [*git, "log", "-1", "--format=%H", "FETCH_HEAD", "--", "Stage2"],
        text=True,
    ).strip()
    if not stage2_revision:
        raise SystemExit("Stage2 is missing from GitHub main. Use a full course repository clone.")
    print(f"Evaluating GitHub Stage2 revision {stage2_revision}", flush=True)
    fingerprint = source_fingerprint()
    print(f"Evaluating Stage3 source SHA-256 {fingerprint}", flush=True)
    archive = subprocess.check_output([
        *git, "archive", "--format=zip", stage2_revision, "Stage2/pom.xml", "Stage2/src",
    ])
    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory)
        with ZipFile(BytesIO(archive)) as sources:
            sources.extractall(work)
        # Isolate the SNAPSHOT from the user's ordinary Stage 2 builds.
        args = [maven, "-B", "-ntp", f"-Dmaven.repo.local={work / 'm2'}"]
        subprocess.run([*args, "clean", "install"], cwd=work / "Stage2", check=True)
        stage2_tests = test_summary(work / "Stage2")
        subprocess.run([*args, f"-Dstage2.revision={stage2_revision}", f"-Dstage3.source.sha256={fingerprint}",
                        "clean", "package"],
                       cwd=STAGE3 / "eval", check=True)
    stage3_tests = test_summary(STAGE3 / "eval")
    if source_fingerprint() != fingerprint:
        raise RuntimeError("Stage 3 sources or configuration changed during the build. Rebuild before evaluation.")
    digest = publish_jar(stage2_revision, fingerprint)
    print(f"Matching eval/target and course-demo JAR SHA-256 {digest}", flush=True)
    if options.verification:
        options.verification.write_text(json.dumps(dict(stage2_revision=stage2_revision,
            stage3_source_sha256=fingerprint, jar_sha256=digest, stage2_tests=stage2_tests,
            stage3_tests=stage3_tests), indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
