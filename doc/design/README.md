# Android design and review

This topic maps the current Compose design language and visual review scope. [UI ownership](../../app/src/main/java/com/microtech/ui/devicelink/README.md) covers actions and state. [Verification](../verification.md) selects checks.

## Shared design

- [MicroTechTheme](../../app/src/main/java/com/microtech/ui/theme/Theme.kt) selects light or dark Material roles from the system. Use [typography](../../app/src/main/java/com/microtech/ui/theme/Type.kt) for heading and value hierarchy and [shapes](../../app/src/main/java/com/microtech/ui/theme/Shape.kt) for surface corners.
- Use [semantic tones](../../app/src/main/java/com/microtech/ui/theme/StatusColors.kt) for connected, working, attention, fault and idle states. Pair color with a label or action. Check contrast, focus, accessible names and touch area.
- Reuse [shared components](../../app/src/main/java/com/microtech/ui/devicelink/DeviceLinkComponents.kt) for card rhythm, spacing and action hierarchy. Keep settings rows readable at large font sizes and separate destructive confirmation from routine actions.
- [Home](../../app/src/main/java/com/microtech/ui/devicelink/DeviceLinkHomeScreen.kt) owns navigation, the host permission gate and picker. Check compact navigation and the wide rail across its width breakpoint. Review transitions and back behavior with sheets, dialogs, scrolling, system insets and the keyboard visible.

## State matrix

| Surface | Exercise |
| --- | --- |
| Overview | Disconnected, connecting, pairing, connected, failure and recovery |
| Picker | Scanning, empty, multiple candidates, switch confirmation and cancellation |
| Wi-Fi | Disconnected history, scanning, old results after failure, password entry, open security and operation result |
| Settings | Disconnected diagnostics, connected actions, keep-connected and terminal record |
| Host | Permission denied, Bluetooth off, loading, service failure and retry |

Select reachable states affected by the edit. Shared theme and navigation changes expand the review to all consumers. Use synthetic data, inspect both themes and enlarged text, and verify return paths and recreation. Record the viewport, state, action, screenshot and remaining gaps. A semantics test cannot establish clipping, contrast or motion quality.
