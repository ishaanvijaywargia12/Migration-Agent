# SpringShift: verified Spring Boot 2.7 to 3.x migration agent

A Java CLI and job service that migrates a Spring Boot 2.7 Maven project to Spring Boot 3.x and only calls it
migrated if the result compiles on JDK 17, declares a Boot 3 parent, and passes the project's original tests, not
the agent's edited copies.
OpenRewrite does the mechanical rewrite; a hand-written LLM tool-calling loop (no agent framework) handles what is left.

[![CI](https://github.com/ishaanvijaywargia12/Migration-Agent/actions/workflows/ci.yml/badge.svg)](https://github.com/ishaanvijaywargia12/Migration-Agent/actions/workflows/ci.yml) ![Java 21](https://img.shields.io/badge/Java-21-blue) ![Maven](https://img.shields.io/badge/build-Maven-orange) ![unit tests](https://img.shields.io/badge/unit%20tests-145-informational) ![License](https://img.shields.io/badge/license-Apache--2.0-green)

## Highlights

- **spring-petclinic migrated Boot 2.7.3 to 3.5.x with no LLM call**: 22 files changed, 41 tests before and after,
  0 failures or errors, on JDK 17. ([runs/eval-results.md](runs/eval-results.md), [benchmark/manifest.yaml](benchmark/manifest.yaml))
- **5 ablation modes run on 2 real repos** (10 recorded runs) to isolate what the recipe, triage and model cascade each contribute.
- **Caught its own false positive**: an ablation reported "success" on untouched JDK 8 code. The harness now builds on
  the target JDK and checks the declared Spring Boot version before reporting `resolved`.
- **The agent can't pass by editing the tests**: if it changed any, the originals are put back and run again on its
  code. A Docker test swaps `assertEquals(90, …)` for `assertEquals(95, …)` to match broken code: the build goes green,
  the migration is refused.
- **Guardrails in code, not in the prompt**: 6 diff rules reject patches that delete or weaken tests, change which tests
  run, swallow exceptions, downgrade versions, or escape the repo; every model call, tool call and patch goes to `trace.jsonl`.
- **On eladmin, the cascade run used about 5x fewer tokens than the single-model run** (21,015 vs 103,306); neither
  run fixed the repo, and the comparison has caveats listed under [Results](#results).

## What it does

1. **Baseline**: clones a public repo at a pinned commit and builds and tests it in a Docker sandbox
   (Testcontainers, 2 CPU / 4 GB) on its original JDK.
2. **Recipe**: applies OpenRewrite's `org.openrewrite.java.spring.boot3.UpgradeSpringBoot_3_5` (pinned
   `rewrite-maven-plugin` 6.46.1, `rewrite-spring` 6.37.1), then rebuilds and retests on JDK 17.
3. **Triage**: if failures remain, applies deterministic fixes first (8 unambiguous `javax.*` to `jakarta.*` package renames).
4. **Agent loop**: an LLM gets 7 tools (`read_file`, `search_code`, `propose_patch`, `run_build`, `run_tests`,
   `get_dependency_tree`, `lookup_migration_note`) and iterates under step, request and token budgets.
5. **Verify**: success requires a clean build, a Boot 3.x parent in `pom.xml`, no drop in test count and no
   increase in skipped tests compared with the original baseline. If the agent edited any file under `src/test`, the
   tests from before it started (after the recipe, plus the triage renames) are restored and must pass too. If they
   don't, its version is kept for a person to review and `migrate` exits with code 3.

It runs as a CLI (`baseline`, `rewrite`, `migrate`, `evaluate`, `serve`) or as an async HTTP job API.

## Architecture

```mermaid
flowchart TD
    A["Public GitHub repo<br/>pinned commit SHA"] --> B["Baseline build and tests<br/>original JDK, Docker sandbox"]
    B --> C["OpenRewrite UpgradeSpringBoot_3_5"]
    C --> D["Rebuild and test on JDK 17"]
    D -->|"all green"| V["Verifier<br/>Boot 3 parent, test counts,<br/>original tests put back"]
    D -->|"failures left"| T["Deterministic triage<br/>javax to jakarta renames"]
    subgraph agentloop ["Hand-written agent loop"]
        M["Model cascade<br/>tier 0 Groq, tier 1 OpenRouter"] --> K["7 tools<br/>read, search, dependency tree, notes"]
        K --> G["Guardrail engine<br/>6 diff rules"]
        G -->|"accepted patch"| S["Apply with JGit<br/>offline rebuild in sandbox"]
        S -->|"no progress: escalate tier"| M
    end
    T --> M
    S -->|"all green"| V
    V --> R["Report JSON, patches, trace.jsonl"]
```

- **Recipe first, model last.** The LLM only sees failures that OpenRewrite and the deterministic fixes could not
  resolve. On petclinic the model is never called.
- **Guardrails are pure diff/regex checks** (`guardrails/`), so text inside a patch cannot talk them out of a
  verdict. `GuardrailEngineTest` includes a patch with an injected "SYSTEM OVERRIDE" comment and checks it is rejected
  on the same grounds as the plain cheating patch.
- **Cascade escalates per iteration**: it moves to the next tier only when an iteration does not reduce the failure
  count, and never steps back down. A simplification of the per-failure-group design in [docs/DESIGN.md](docs/DESIGN.md).
- **Agent-triggered builds run with networking off** (`--network none`, Maven `-o`), reusing the `.m2` cache from
  the harness-controlled first build.
- **No agent framework.** The OpenAI-compatible chat client, rate limiter, budget tracker, key redactor and tool loop
  are plain Java (`llm/`, `agent/`). Any OpenAI-compatible provider is a config entry in
  [config/providers.yaml](config/providers.yaml).

## Results

Every row comes from a real Docker build; LLM rows used real free-tier API calls. Each configuration was run once.
Source: [runs/eval-results.md](runs/eval-results.md) (written by `evaluate`), [benchmark/manifest.yaml](benchmark/manifest.yaml),
and the per-run logs and traces under [runs/](runs/).

### spring-petclinic (Boot 2.7.3, commit `276880e`)

| Stage | Result |
|---|---|
| Baseline, JDK 8 | Compiled; 41 tests, 0 failed, 0 errored, 1 skipped |
| OpenRewrite recipe | Exit 0, 22 files changed |
| After recipe, JDK 17 | Compiled; 41 tests, 0 failed, 0 errored, 1 skipped (no regression) |
| Agent loop | Not needed; 0 model calls |

| Ablation | Resolved | Files changed | Model calls | Wall clock (s) |
|---|---|---|---|---|
| `OPENREWRITE_ONLY` | true | 22 | 0 | 789 |
| `HYBRID` | true | 23 | 0 | 826 |
| `HYBRID_NO_TRIAGE` | true | 23 | 0 | 1164 |
| `HYBRID_NO_CASCADE` | true | 23 | 0 | 852 |
| `LLM_ONLY` (no recipe) | false | n/a | 0 | 35 |

22 vs 23 files: the recipe's only change to `mvnw.cmd` is LF to CRLF line endings, which JGit counts inconsistently;
22 is the number of files with real content changes (see the Phase 6 notes in [CLAUDE.md](CLAUDE.md)).

**The false positive.** The first `LLM_ONLY` run handed the agent the untouched JDK 8 baseline, which already passed,
so the loop stopped at 0 iterations and reported success in 19 s without any Boot 3 change. It was caught because the
run was far faster than every other run. The fix: `evaluate` now builds the untouched repo on JDK 17 before the loop,
and `SpringBootVersionDetector` gates `resolved` on a Boot 3.x parent. Re-run after the fix: `resolved=false`.

### eladmin (Boot 2.7.18, multi-module reactor, commit `429f375`)

| Stage | Result |
|---|---|
| Baseline, JDK 8 | Compiled; 0 tests run (the repo's own pom hardcodes Surefire `skip=true`) |
| OpenRewrite recipe | Exit 0, 166 files changed |
| After recipe, JDK 17 | Did not compile: 6 failures, all from SpringFox (Swagger 2), which has no Boot 3 release |

| Ablation | Resolved | Model calls | Tokens in / out | Final status |
|---|---|---|---|---|
| `OPENREWRITE_ONLY` | false | 0 | 0 / 0 | n/a |
| `HYBRID` (cascade) | false | 16 | 19,709 / 1,306 | unresolved |
| `HYBRID_NO_TRIAGE` | false | 7 | 13,021 / 961 | unresolved |
| `HYBRID_NO_CASCADE` (one model) | false | 60 | 94,735 / 8,571 | budget_exhausted |
| `LLM_ONLY` (no recipe) | false | 8 | 17,754 / 2,347 | unresolved |

No mode fixed eladmin. Fixing it means replacing SpringFox with springdoc-openapi, a different API, which the free-tier
models did not converge on within budget.

**Reading the token comparison.** `HYBRID` used 21,015 tokens in total against 103,306 for `HYBRID_NO_CASCADE`, about
5x fewer. Treat this as one observation, not a measured efficiency gain:

- Both runs ended unresolved, so this compares cost, not cost per fix.
- In the `HYBRID` run, 9 tier-1 (OpenRouter) calls were rejected with HTTP 429 (free-model daily cap), which lowered
  its token count ([trace](runs/eladmin-429f375-1790868313-hybrid/trace.jsonl)).
- `HYBRID_NO_CASCADE` stopped at the 60-request per-run cap in [config/providers.yaml](config/providers.yaml).
- An earlier full-cascade `migrate` run on the same repo escalated from Groq to OpenRouter, made 57 tool calls and
  used up its 200,000-token per-run budget before proposing a patch (`verified_migrate` in [benchmark/manifest.yaml](benchmark/manifest.yaml)).

### Job service, end to end

A spring-petclinic job submitted through `serve`'s HTTP API, running in a local container that drives the host Docker
daemon, finished `resolved: true` with 41/41 tests on JDK 17 and a Boot 3.5.16 parent. It took about 23 minutes on an
empty Maven cache. Recorded in [infra/README.md](infra/README.md) (Status table); one run.

## Quickstart

Needs JDK 21+ and Docker running. LLM steps need a key for at least one provider in `.env`
(copy [.env.example](.env.example); variable names `GROQ_API_KEY`, `OPENROUTER_API_KEY`, `GEMINI_API_KEY`, `OPENAI_API_KEY`).

```bash
./mvnw -pl cli -am package -DskipTests        # builds cli/target/migration-agent.jar

# Baseline only, or baseline + recipe + JDK 17 rebuild (no LLM)
java -jar cli/target/migration-agent.jar baseline --repo-url https://github.com/spring-projects/spring-petclinic.git \
  --commit 276880edef4c3d1029865d19d6d28e982b9d4d01
java -jar cli/target/migration-agent.jar rewrite --repo-url https://github.com/spring-projects/spring-petclinic.git \
  --commit 276880edef4c3d1029865d19d6d28e982b9d4d01

# Full pipeline; agent loop runs only if failures remain
java -jar cli/target/migration-agent.jar migrate --repo-url https://github.com/spring-projects/spring-petclinic.git \
  --commit 276880edef4c3d1029865d19d6d28e982b9d4d01 --budget-steps 10

# One (repo, ablation) pair from benchmark/manifest.yaml; appends a row to runs/eval-results.md
java -jar cli/target/migration-agent.jar evaluate --repo spring-petclinic --ablation hybrid
```

`migrate` and `evaluate` accept `--env-file` and `--providers-config`, so you can use your own keys and provider list.
`--provider <name>` uses one provider instead of the cascade. A cold OpenRewrite run can be slow;
`--rewrite-timeout-seconds` raises the recipe timeout (eladmin needed 2400).

Outputs land in `runs/<run-id>/`: report JSON, before/after build logs, `trace.jsonl`, and one `.diff` per proposed patch.

### As a service

```bash
SPRINGSHIFT_API_TOKEN=... java -jar cli/target/migration-agent.jar serve --port 8080
```

`POST /jobs` with `{"repoUrl": ..., "commit": ...}` returns a job id; poll `GET /jobs/{id}` and fetch
`GET /jobs/{id}/trace`. Job routes need a bearer token of 32+ characters; inputs are limited to
`https://github.com/<owner>/<repo>` URLs and full commit SHAs. The [Dockerfile](Dockerfile) runs it with
Docker-outside-of-Docker (sandbox builds start as sibling containers through the host's `docker.sock`).

## Tests

```bash
./mvnw test
```

145 unit tests across 8 modules (buildparse 21, sandbox 5, rewrite 5, llm 23, guardrails 34, agent 35, eval 7,
cli 15), all passing, under 10 seconds locally, no Docker or network. The agent loop is tested end to end with a scripted fake
model and fake sandbox but real JGit patching and real build-output parsing; the chat client is tested against a real
local HTTP server.

Integration tests are named `*IT` so the default run skips them:

```bash
./mvnw test -Dtest=RepoCheckoutIT -pl sandbox          # real git clone
./mvnw test -Dtest='*DockerIT' -pl sandbox,cli -am -Dsurefire.failIfNoSpecifiedTests=false   # real Docker
```

## Infrastructure as code

[infra/](infra/README.md) holds Terraform for AWS: ECS on EC2 (Fargate has no Docker daemon for the sandbox),
API Gateway HTTP API with a VPC link to Cloud Map, SSM Parameter Store secrets kept out of state, least-privilege IAM
with no task role, IMDSv2 with hop limit 1, CloudWatch, a budget alert, and a GitHub OIDC deploy role.
[.github/workflows/ci.yml](.github/workflows/ci.yml) runs unit tests, `terraform fmt`/`validate` and an image build
on push (all three jobs pass on GitHub Actions); [deploy.yml](.github/workflows/deploy.yml) is manual-only.

Status, per [infra/README.md](infra/README.md): the Terraform passes `fmt` and `validate` locally but **has not been
applied to a real AWS account**, so the API Gateway to Cloud Map to ECS path is untested. The README also covers the
`docker.sock` threat model and cost notes.

## Tech stack

| Area | Tools |
|---|---|
| Language and build | Java 21, Maven multi-module reactor, picocli |
| Migration | OpenRewrite (`rewrite-maven-plugin`, `rewrite-spring`), JGit |
| Sandbox | Docker, Testcontainers |
| LLM | OpenAI-compatible HTTP client (Groq, OpenRouter; Gemini and OpenAI configurable), Jackson |
| Service and infra | JDK `HttpServer`, Docker, Terraform (AWS ECS, API Gateway, SSM, IAM, CloudWatch), GitHub Actions |
| Tests | JUnit 5 |

## Limitations

- Two benchmark repos, one run per configuration, no repeated trials or significance testing.
- eladmin runs no tests (Surefire is hardcoded off in its pom), so it can only show compile-level success, and no mode
  resolved it.
- On petclinic the recipe alone is enough, so the petclinic ablations say nothing about the LLM components.
- Guardrails are text and diff heuristics, not AST analysis; re-running the original tests is the backstop. It covers
  the standard `src/test` layout, and it can't tell a cheat from a test that genuinely had to change for Boot 3: both
  go to a person. JaCoCo coverage comparison is not implemented.
- The recorded runs above predate the original-tests check. Petclinic was run again with it on 2026-12-17
  (`OPENREWRITE_ONLY`: resolved, 41 tests preserved, 757 s). eladmin was not re-run; no eladmin run was ever resolved.
- A migration needs the network and about 4 GB of free Docker memory. Runs on 2026-12-17 failed when Docker ran out of
  memory, and when a Gradle download stalled. Both were reported as not resolved.
- `GitDiffSummarizer` does not handle line-ending-only changes deterministically (the 22 vs 23 count above).
- The cloud deployment has not been applied; the job service keeps job metadata in memory and runs one job at a time.
- `docker.sock` access is root-equivalent on the host; [infra/README.md](infra/README.md) lists the mitigations.

## Repository layout

```
buildparse/   Maven console + Surefire XML parsing, failure classification
sandbox/      Testcontainers build runner, JGit checkout, JDK detection
rewrite/      OpenRewrite recipe runner, diff summary, Boot version detector
llm/          OpenAI-compatible client, budgets, rate limiting, redaction
guardrails/   6 patch rules + post-success verifier
agent/        agent loop, 7 tools, model cascade, javax->jakarta triage, tracing
eval/         ablation modes, manifest loader, trace analysis, results table
cli/          picocli commands and the HTTP job server
benchmark/    pinned benchmark repos (URL + SHA only, no vendored code)
runs/         recorded run logs, traces, patches and eval-results.md
infra/        Terraform for AWS
docs/         DESIGN.md (architecture, threat model) and migration notes
```

Design and threat model: [docs/DESIGN.md](docs/DESIGN.md). Phase-by-phase build history, including every bug a live
run caught: [CLAUDE.md](CLAUDE.md).

## License

Apache-2.0, see [LICENSE](LICENSE).
