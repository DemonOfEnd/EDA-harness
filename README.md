# Engineering Harness

A local MCP server for engineering projects in Codex and other clients. The client specifies requirements and selects actions. The server builds circuits, runs checks, and publishes revisions only after obtaining the required verification evidence. No model API key, cloud service, or separate paid LLM API is required.

The primary workflow creates combinational CMOS circuits in Electric VLSI. It supports 11 built-in functions and [complete truth tables](docs/verification/tables.md) with 1–4 inputs and 1–3 outputs. Features include transistor editing, hierarchy, JELIB, layout generation, GDSII, SPICE, and delay, power, and area estimation. A separate module provides two solvers for [thermal networks](docs/specifications/thermal.md). [VLSI-Bench](docs/benchmarks/vlsi.md) verifies built-in RTL projects ranging from logic gates to an educational SoC.

## Getting started

Requirements: JDK 17 with `JAVA_HOME` configured, Python 3.11+ with `tarfile.data_filter`, Git, and curl. The commands assume a POSIX environment and must be run from the project root, with no spaces in its path. The digital tools script supports macOS and Linux on x86_64 and arm64. Allow at least 7 GiB for extracting the tool bundle, plus additional space for Gradle and results.

The following commands download external files and verify them against pinned SHA-256 checksums. The Electric archive is stored in `vendor/electric`; other dependencies and caches remain in the working directory. System-wide installation is not required.

```sh
export GRADLE_USER_HOME="$PWD/.work/gradle"
export PYTHONDONTWRITEBYTECODE=1
python3 scripts/fetch.py electric
python3 scripts/digital_tools.py
export EH_TEST_TOOL_DIRS="$PWD/.work/digital/bin"
export PATH="$EH_TEST_TOOL_DIRS:$PATH"
./gradlew --max-workers=2 :harness:installDist
python3 scripts/distribution_test.py
```

Verify the server without connecting a model. Use a separate, empty workspace for each run.

```sh
RUN=$(mktemp -d "$PWD/.work/first-XXXXXXXX")
python3 scripts/protocol_test.py --workspace "$RUN"
python3 scripts/verify_store.py "$RUN" --minimum STANDARD
```

The first scenario opens `inverter`, creates an INV gate, saves JELIB, and reads it in another JVM. Icarus and Yosys then verify the circuit. The scenario changes the pMOS width, checks for a conflict, restores a checkpoint, and imports the original file into `mirror`. The files `design.jelib`, `design.spi`, and `switches.v` remain in `$RUN/exports`. The final audit must confirm three publications in `inverter` and one in `mirror`.

## Connecting to Codex

```sh
python3 scripts/codex_config.py --workspace "$PWD/.work/designs"
python3 scripts/codex_probe.py
```

The first command prints TOML for operator review. The second uses the installed Codex CLI and a temporary configuration to make an actual MCP call without running a model. The user's configuration is not modified. The [connection guide](docs/operations/codex.md) describes startup parameters and availability checks.

For your first project, call `engine_capabilities`, then `project_open` with the argument `{"project":"demo"}`. In the empty project, call `design_create` with the following arguments.

```json
{"project":"demo","name":"inv","gate":"INV","idempotencyKey":"initial","mode":"STANDARD"}
```

Check `verification.accepted`. Save `publication.revision` for the next modification and `publication.proof` for `evidence_read` or `project_context`. Repeating the same request with the same key returns the original result. A different modification requires a new key and the current `base`. The [MCP reference](docs/protocols/mcp.md) documents operation schemas, the queue, and error codes.

## Full verification

Analog simulation and static timing analysis require ngspice and OpenSTA. Compiler requirements and standalone installation are described in the [engine guide](docs/operations/engines.md).

```sh
python3 scripts/build_engines.py ngspice sta
export EH_TEST_TOOL_DIRS="$PWD/.work/digital/bin:$PWD/.work/eda/bin"
export PATH="$EH_TEST_TOOL_DIRS:$PATH"
./gradlew --max-workers=2 clean test :harness:installDist :bench:installDist
python3 scripts/distribution_test.py --test-results
python3 scripts/tables_test.py
python3 scripts/rail_faults_test.py
python3 scripts/evidence_test.py
python3 scripts/evidence_test.py --all-presets
python3 scripts/bench_test.py T1 T2 T3 T4 T5 T6 T7
```

Running `python3 scripts/bench_test.py PHYSICAL` also requires OpenROAD. The [CI workflow](.github/workflows/verification.yml) lists the remaining checks. The [performance methodology](docs/benchmarks/performance.md) describes graph testing, JMH, and sustained workload testing. The ten-hour endurance test is run separately.

## Scope and limitations

- `QUICK` checks structure and static logic. `STANDARD` adds switch-level simulation and SAT. `RESEARCH` also requires transient analysis and three model points. `SIGN_OFF` verifies an immutable published circuit with layout, including DRC, NCC, GDSII, STA, EQY, and SBY. The [method limitations](docs/verification/cmos.md) and [evidence format](docs/verification/evidence.md) define what constitutes a successful result.
- Educational models are used. Industrial PDKs, manufacturing certification, and universal import of arbitrary HDL or Electric libraries are outside the scope of this profile.
- Each workspace belongs to a single server. Process and resource limits are cooperative. Processing untrusted projects requires OS-level isolation. See [security](docs/operations/security.md), [resource limits](docs/operations/resources.md), and [recovery](docs/operations/recovery.md).

## Project documentation

[Architecture](ARCHITECTURE.md) · [Roadmap](MASTER_PLAN.md) · [Verification results](DEVELOPMENT_STATUS.md) · [Changelog](CHANGELOG.md) · [Source control scope](docs/operations/source-control.md) · [License](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES.md)
