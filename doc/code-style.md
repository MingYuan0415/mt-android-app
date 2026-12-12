# Kotlin and Compose style

This guide covers code organization and implementation choices. [Architecture](architecture.md) owns dependency direction and [Design](design/README.md) owns presentation.

## Boundaries

Follow official Kotlin conventions and name types by responsibility. Prefer private declarations, then internal for module implementation. Keep platform dependencies at the edge. Prefer existing factories and small interfaces to generic bases or additional frameworks.

Around 1,000 lines is a prompt for review. Split when ownership, dependencies or independent tests improve. Keep related state transitions, lock invariants and cleanup together. There is no file length gate.

## State and failure

- Name the owner of every long-running job. Propagate cancellation and release resources when the owner closes.
- Keep lock scopes narrow. Document ordering when locks interact. Qualify asynchronous BLE events with connection identity before applying effects.
- Preserve transport, protocol and product error distinctions. Explain retry, timeout and partial completion behavior at the owning boundary.
- Redact addresses in diagnostics. Never log passwords, credential-bearing packets or full unfiltered traces. Keep Wi-Fi passwords out of saved state and backups.
- Comments should explain reasons, ownership, concurrency or constraints. Prefer behavior tests over assertions about source spelling.

## Compose

Collect state with lifecycle awareness at the screen entry. Pass immutable inputs and callbacks down to content. Hoist shared state and keep transient input local. Key effects to the values that determine their lifetime. Keep connection work out of composition. Reuse theme roles and components. Cover interaction and failure paths as described in [Verification](verification.md).
