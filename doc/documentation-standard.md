# Documentation standard

This standard owns structure and maintenance. [Verification](verification.md) selects checks and [Architecture](architecture.md) maps code ownership.

| Document | Scope |
| --- | --- |
| AGENTS | Repository map, routing, working principles and commit authorization |
| Root README | Product, prerequisites, initialization and first build |
| Topic under doc | One current subject, adjacent owners and verification entry point |
| Module README | Interface, dependencies, state and concurrency, invariants and test boundary where applicable |
| Project skill | One recurring task with a trigger, inputs, procedure, limits and handoff |
| Run report | Subject, scope, evidence paths, findings, limitations and unverified cases |

## Writing and review

- **MUST** describes a condition checkable by review or a named test. **MUST NOT** identifies a prohibited outcome. **SHOULD** is a preference with room for justified exceptions.
- Agent guidance, topics, skills and tooling notes MUST use English. Preserve quoted product strings in their shipped language.
- Root and module READMEs MUST have English and Simplified Chinese twins updated together. Copy the first-line switchers from the [root README](../README.md) and [Chinese README](../README_ZH.md). The design index is a topic.
- State the boundary first. Link to the owner of a fact and its executable evidence. Update behavior and documentation together. Every topic MUST be reachable from [AGENTS](../AGENTS.md) through relative links.
- Reference text MUST NOT present plans or unverified behavior as supported. Keep history, logs and temporary checklists out of references. Distinguish compilation, observed behavior and hardware evidence.
- Skills SHOULD describe the trigger in frontmatter, link any supporting references, and state whether a helper is advisory or pass/fail.

Run the local checks in [Verification](verification.md). Review translations, claims and commands manually. Link resolution cannot establish semantic accuracy.
