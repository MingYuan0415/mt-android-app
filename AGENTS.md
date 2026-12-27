# Repository Guide

## Map

- `app/` is the single Android application module. [Architecture](doc/architecture.md) maps packages and lifecycle owners.
- `contracts/device_link/` is the shared protocol submodule. Firmware and contract development live in their own repositories.
- `app/src/test/` holds JVM tests, `app/src/androidTest/` holds device tests and `tests/docs/` checks documentation.
- `.github/workflows/` owns CI. Use the checked-in Gradle wrapper.

## Start Here

Load only the entries relevant to the task. Follow links to the affected module when needed.

| Task | Read |
| --- | --- |
| Set up or build | [README](README.md) |
| Change boundaries or lifecycle | [Architecture](doc/architecture.md) and the owning module README |
| Write Kotlin or Compose | [Code style](doc/code-style.md) |
| Select checks or assess coverage | [Verification](doc/verification.md) |
| Run commands or inspect reports | [Agent workflow](doc/agent-workflow.md) |
| Change SDK, dependencies or protocol consumption | [Configuration governance](doc/configuration-governance.md) |
| Change appearance or interaction | [Design](doc/design/README.md) |
| Test interoperability | [Hardware validation](doc/hardware-validation.md) |
| Write documentation or skills | [Documentation standard](doc/documentation-standard.md) |

## Default Working Mode

- Keep analysis read-only. Change only the requested scope and preserve unrelated edits.
- Prefer simple solutions. Avoid redundant checks, abstractions and new build gates.
- Run the smallest set of [checks](doc/verification.md) that covers the change and its actual consumers. Reuse passing results across edits and commits while the relevant inputs stay unchanged.
- Start with summaries. Read only the relevant patches, failure logs and screenshots. Report results and gaps in the conversation.
- Use a dedicated emulator for routine Android regression tests.
- When the user assigns a phone for development or debugging, install or update the project's debug APKs, restart the app, interact with its UI, capture logs and test BLE on that phone as needed for the current task. This authorization covers retries without per-step approval.
- An explicit request is required to clear user data.

## Coding and Documentation Style

Follow the linked standards. Write agent guidance in English and update both languages of a module README together. Keep each fact with its owner.

## Commits

Commit or push only when explicitly instructed. For requested commits use `<type>(<scope>): <subject>`, describe motivation and impact, and report verification and limitations. Include only relevant changes.

## Skills

| Trigger | Workflow |
| --- | --- |
| Build or change a Compose screen | [compose-development](.agents/skills/compose-development/SKILL.md) |
| Evaluate visible states, layout or interactions | [ui-review](.agents/skills/ui-review/SKILL.md) |
| Diagnose BLE, pairing or operation recovery | [device-link-debug](.agents/skills/device-link-debug/SKILL.md) |

## Priority

Use this guide for workflow, the contract for wire semantics and current source, configuration, tests and runtime observations for implemented behavior. Report discrepancies and correct stale guidance within scope.
