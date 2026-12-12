---
name: ui-review
description: Review MicroTech Android UI changes for visible state, layout, interaction, accessibility and recovery. Use for visual or usability review and acceptance of Compose changes.
---

# UI review

Use the [design matrix](../../../doc/design/README.md) to choose affected surfaces. [Verification](../../../doc/verification.md) defines the Android test entry points.

1. For a copy edit inspect the changed states. For a behavior change reproduce the transition, failure and return path. For theme, navigation or shared layout changes include every actual consumer.
2. Seed synthetic data and run relevant tests on a dedicated emulator. Inspect single-column and split layouts when affected, both themes, larger text, toolbar and bottom insets. Check focus, input, scrolling, back and cancellation with the IME or dialog open.
3. Inspect screenshots and user actions alongside semantics. A passing node assertion cannot rule out clipping. If evidence is absent, give a source review and identify the missing visual checks.
4. Report device/API, viewport, theme, state, action, evidence path and limitations. For each issue give location, observed impact and concrete fix. Reserve blocker for an unusable critical path, major for impaired completion and minor for polish.

Route implementation changes to [Compose development](../compose-development/SKILL.md). Avoid real credentials in captures.
