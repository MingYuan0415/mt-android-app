---
name: compose-development
description: Build or change MicroTech Compose screens, navigation, form state and interactions. Use for implementation work on the Android UI.
---

# Compose development

Start with the [UI contract](../../../app/src/main/java/com/microtech/ui/devicelink/README.md) and the [design matrix](../../../doc/design/README.md). Keep Bluetooth work in the session.

1. Identify the screen entry, the state producer and the action callback. For a new state, trace it from the repository through presentation to all affected surfaces.
2. Reuse the theme and shared components. Put display mapping in presentation and permissions or system settings in the host. Keep credentials transient. Check device switches, restoration and keyboard dismissal for forms. Trace provisioning across home, progress, fallback and manual recovery.
3. Exercise the reachable success, busy and recovery states. For example, a failed scan can retain earlier results. Keep those results distinguishable from a fresh scan.
4. Add a focused mapping or Compose test. Check editable values separately from visible field labels. Follow [verification](../../../doc/verification.md) and hand visible changes to [UI review](../ui-review/SKILL.md).

Report the affected states, action paths, evidence and anything requiring an Android run.
