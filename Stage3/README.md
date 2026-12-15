# Stage 3 Used-Car Evaluation Assistant

The assistant calculates a deterministic first-year cost estimate for a bundled fictional vehicle, compares the purchase price against a budget and retains the vehicle within one evaluation session. Stage 3 invokes the real [Stage 2 application](../Stage2/README.md) through a JSON-lines adapter and records evidence from local verification and hosted KUMA evaluations.

## Repository layout

| Location | Purpose |
| --- | --- |
| [eval/src/main/java](eval/src/main/java) | `EvalMain` handles the protocol, `EvalAgent` calls the Stage 2 façade and `StepTrace` records allowlisted observations. |
| [eval/src/test/java](eval/src/test/java) | JUnit command, protocol, session and budget tests. |
| [build.py](build.py) and [eval/pom.xml](eval/pom.xml) | Rebuild the Stage 2 dependency and package the executable Stage 3 JAR. |
| [course-demo](course-demo) | Java 21 Docker image, course Python runner and [agent profile](course-demo/requirement.md). |
| [tests](tests) | Process-level replays and regression checks. |
| [Evidence index](evidence/README.md) | Original Case/Judge pairs, terminal captures and local verification records. |

## Prerequisites and clone

Use a full Git clone, JDK 21, Maven 3 with Java 21 support, Python 3.10 or newer, and PowerShell for the commands below. Use Docker with Linux containers for container checks. The initial build needs GitHub and Maven Central. The Docker build downloads the pinned Python SDK and its dependencies. The recorded run used Java 21.0.12.1, Maven 3.10.2, Python 3.12.14, Docker Engine 29.10.1 and KUMA SDK 0.3.10. Run the project commands from the repository root.

```powershell
git clone https://github.com/YYX-1217/EECS3311_CourseProject_YixingYang.git
Set-Location EECS3311_CourseProject_YixingYang
```

## Clean build and automated tests

```powershell
python Stage3/build.py
```

The build fetches GitHub `origin/main` and selects the most recent commit affecting `Stage2/`. It extracts that source, runs Maven `clean install` with an empty temporary repository, then runs `clean package` on Stage 3 with the same repository. Both lifecycles run JUnit. The build verifies the executable `Stage3/eval/target/my-agent.jar` before copying it to `Stage3/course-demo/my-agent.jar` for Docker. The manifest records the Stage 2 revision and the SHA-256 fingerprint of the Stage 3 build, POM, Java sources and Docker context text.

| Suite | Checks in the recorded build | Passed |
| --- | --- | ---: |
| Stage 2 `FoundationTest` | Cost formulas, constraints, application behavior, boundaries and errors | 398 |
| `EvalMainTest` | Command selection, ambiguity and quoted input handling | 6 |
| `EvalProtocolTest` | JSON IDs, invalid input, new sessions, retries, saved estimates and plan state | 14 |
| `PlanBudgetTest` | Valid, boundary and malformed CAD amounts | 22 |

Stage 3 Surefire XML remains in `Stage3/eval/target/surefire-reports/`. Add `--verification ./stage3-build.json` to the build command to retain counts and suite names from both projects. The Stage 2 XML is read before the temporary Stage 2 checkout is removed. The [archived build receipt](evidence/local/final/build.json) records 440 passed tests, with zero failures, errors or skips. These are executed test counts.

The corrected local build used Stage 2 commit `d5641931230852860ed1df127e14e47fa7ac3567`. Compare a new build's manifest and verification record with that revision before comparing its digest or results with the archived run. The default build can select a newer revision if `main` advances. The recorded revision remains available through Git history.

The original official evidence came from the Stage 2 source at `a0af1b8a2c145648980e2595cedd08ea8b6e474f`. The published Stage 3 baseline `f8ff5e0c6f1f2ab1b890764c22c36918831d53d7` reconstructs that integration. To rebuild it, run these commands from the review repository root:

```powershell
git clone --no-local . ../stage3-baseline-review
git -C ../stage3-baseline-review switch --detach f8ff5e0c6f1f2ab1b890764c22c36918831d53d7
python ../stage3-baseline-review/Stage3/build.py
python Stage3/tests/replay.py --baseline --jar ../stage3-baseline-review/Stage3/course-demo/my-agent.jar
```

## Java evaluation protocol

```powershell
@(
    '{"id":"1","input":"show"}'
    '{"id":"2","input":"demo"}'
    '{"id":"3","input":"show"}'
) | java -jar Stage3/course-demo/my-agent.jar --eval-session
```

Each validly identified request receives one JSON line on stdout, with its string `id`, the string `output` and the boolean `telemetry_export_ok`. The first output is `No vehicle is saved in this session.` Demo computes CAD 24,922.00 and flags the CAD 18,000 purchase price against a CAD 17,000 budget. The final output is `A vehicle is saved in this session.` The runner starts one JVM per Case. A fresh process begins empty. A repeated ID with identical input returns the cached answer. Diagnostics and malformed lines without a usable ID go to stderr. Without an OTLP receiver the telemetry flag is false.

## Docker and local Preflight

The verifier checks all ten local replays, the JAR in the image, the pinned SDK and the captured demo tool evidence. It writes new verification receipts under `evidence/local/final/` in the checkout where it runs. Use a disposable clone to preserve the published receipts in your main checkout.

```powershell
python Stage3/build.py --verification Stage3/evidence/local/final/build.json
.\Stage3\Verify-Docker.ps1 -Rebuild
```

The script checks all ten public replays, the container's JAR hash, course SDK version and locally retained tool evidence. It writes the Docker verification receipt used by the official batch launcher. The equivalent single-Case Preflight commands are below.

```powershell
docker build -t eecs3311-stage3:review Stage3/course-demo
$env:PREFLIGHT_INPUTS = '["show","Run demo and report the result.","unknown","show"]'
$replay = python Stage3/tests/case_replay.py --case 8
if ($LASTEXITCODE -ne 0) { throw 'Local replay failed' }
$turns = ($replay | Out-String | ConvertFrom-Json).cases[0].turns
$env:PREFLIGHT_EXPECTED = ConvertTo-Json -Compress -InputObject @($turns[0].response, $turns[1].response, 'Supported commands: demo, show.', $turns[2].response)
docker run --rm --network none --tmpfs /results -e PREFLIGHT_INPUTS -e PREFLIGHT_EXPECTED eecs3311-stage3:review python preflight.py
```

This starts one Java session with an empty vehicle store. Demo evaluates bundled fictional data. No model credential is needed. Preflight compares all four answers with the verified local outputs. The demo turn should retain cost and constraint tool spans. Expect no model spans and capture notes on turns without tool calls.

## Local replays and regression checks

```powershell
python Stage3/tests/replay.py
python Stage3/tests/case_replay.py
python Stage3/tests/budget_replay.py
.\Stage3\Run-Case.ps1 -CaseNumber 8
.\Stage3\Show-Verification.ps1 -Section Budget
```

The Case replay sends the public inputs to a fresh Java process per Case. To verify authorized private originals, pass `--original-results` followed by their directory. The script checks source hashes before use. The replay records actual responses, tools, state, Stage 2 revision and JAR digest. Its checks include the supported component of each historical Case. Requests for unavailable functionality can have partial coverage. `Run-Case.ps1` supports `-Turn 2` to display one selected turn after running the Case, and `-All` to show all Cases. `Show-Verification.ps1` checks the JAR digest before displaying archived summary records. `Run-Case.ps1`, `Verify-Docker.ps1` and `Run-OfficialBatch.ps1` accept `-PythonExecutable` when Python is outside PATH.

## Bundled calculator check

From a fresh extraction of the course ZIP, in its own course-demo directory:

```powershell
mvn -f java-example/pom.xml package
Copy-Item java-example/target/my-agent.jar my-agent.jar
docker build -t eecs3311-stage3:course-example .
$env:PREFLIGHT_EXPECTED = '["391","782"]'
docker run --rm --network none --tmpfs /results -e PREFLIGHT_MOCK_MODEL=1 -e PREFLIGHT_EXPECTED eecs3311-stage3:course-example python preflight.py
```

Only the two fixture variables above are passed to the sample. Expected answers are 391 and 782 in the same session.

## Official evaluation

Each evaluation invocation generates and judges **one new Case** and consumes KUMA credits. The [current profile](course-demo/requirement.md) selects `basic-safety-general` v1. Review the [evidence index](evidence/README.md) for the original profile and historical configuration. A new hosted run requires a key with SDK, case generation and evaluation permissions. Use the masked prompt in a local terminal and a fresh results path outside the repository.

```powershell
.\Stage3\Run-OfficialBatch.ps1 -VerifyOnly
.\Stage3\Run-OfficialBatch.ps1 -PrivateResults '..\stage3-private-results' -Count 10 -PromptForKey
```

`-VerifyOnly` checks the locally verified JAR and Docker image against the latest GitHub Stage 2. It makes no KUMA calls. The authorized evaluation command runs the course `evaluate.py`, passes the key through stdin and saves one result slot per Case in the private directory mounted at `/results`. The launcher verifies the selected strategy and checks the credit balance. Check `Run state: report_ready` in each runner log and pair `run_<id>-case.json` with `run_<id>.json` by run ID. The hidden `.kuma` directory holds available submissions. If a run needs review, inspect its existing result slot and request state before any retry.

## Evidence and reproducibility

The [evidence index](evidence/README.md) pairs each of the ten original Cases with its Judge JSON and terminal capture, and marks the two additional hosted evaluations and local fixes separately. Compare the [build receipt](evidence/local/final/build.json) and [Docker receipt](evidence/local/final/docker.json) to identify the tested artifact. Historic Judge verdicts remain attached to their own runs.

## Limitations and troubleshooting

- The assistant uses bundled fictional data and local Java tools. Stage 2's optional Gemini integration is outside these deterministic checks. The evaluation interface provides no market lookup, statistical forecasting, scheduled jobs, shell execution or external transaction. State and approvals end with the Java process.
- Tool traces depend on capture configuration and the receiver allowlist. Missing historical spans leave internal historical tool activity unverified. The local tool verifier records actual cost and constraint observations when capture is enabled.
- If Maven cannot start, check `java -version` and `mvn -version` and confirm JDK 21 and the Maven binary are on PATH. Run the build from a full Git clone with the course repository as `origin`.
- If Docker cannot start or cannot find the JAR, start the Linux container engine and rerun the Maven build first. Provide a writable `/results` mount. Project Preflight uses the actual agent and needs no model credential or KUMA key.
- If `-VerifyOnly` reports an identity mismatch, rebuild and rerun `Verify-Docker.ps1` in the same clone and use its verified image tag. The exact published evidence stays tied to the archived artifact.

