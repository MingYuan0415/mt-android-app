# Android design and review

The [device home](../../app/src/main/java/com/microtech/ui/devicelink/DeviceLinkHomeScreen.kt) is the root of a single navigation stack. The [UI contract](../../app/src/main/java/com/microtech/ui/devicelink/README.md) describes state ownership and [session](../../app/src/main/java/com/microtech/session/README.md) describes operation recovery.

## Visual language

- Use [MicroTechTheme](../../app/src/main/java/com/microtech/ui/theme/Theme.kt) with a warm neutral canvas, raised neutral surfaces, teal actions and mint and apricot illustrations. Follow system light and dark mode. Combine [status tones](../../app/src/main/java/com/microtech/ui/theme/StatusColors.kt) with text. Reserve red for faults and destructive actions.
- [Typography](../../app/src/main/java/com/microtech/ui/theme/Type.kt) uses 28 sp headings, 24 sp device names, 18 sp group headings, 16 sp list text and 14 sp explanations. Keep names and actions readable at enlarged sizes. Use at least 48 dp touch targets. Check text contrast, switch names, reading order and keyboard focus.
- [Shared components](../../app/src/main/java/com/microtech/ui/devicelink/DeviceLinkComponents.kt) use 24 dp page gutters (16 dp below 360 dp), 24 dp panel corners and primary actions at least 56 dp high. Prefer one primary action per task. Show destructive actions separately and confirm their full scope.
- [Artwork](../../app/src/main/java/com/microtech/ui/devicelink/DeviceArtwork.kt) is decorative. Keep instructions available as text. Use Compose motion for discovery, transitions and completion. Avoid percentages for operations with unknown duration.
- Single columns cap at 560 dp. At 840 dp illustrated pages put guidance and actions side by side. Both panes can scroll. Forms stay focused on input. Check back gestures, dialog dismissal, IME insets, system bars, large text and changing widths.

## Review matrix

| Surface | Exercise |
| --- | --- |
| Welcome and discovery | First launch without permission prompt, add, deny, settings return, Bluetooth off, scan once, empty, old results, multiple devices, cancel switch |
| Home | Connecting, phone and device confirmation, stale bond, connected, saved profile, disconnected history, background retention, session failure and retry |
| Wi-Fi | First automatic scan, manual refresh, interrupted scan, open and personal networks, manual SSID, validation, password clearing and recreation |
| Provisioning | Save, switch, connect, target verified, fallback, failed save, recovery in place, return home while working, no repeat submission |
| Settings | Weather consent, sync, failed fix, offline clear, disconnected diagnostics, keep-connected, partial operations, terminal confirmation, bond replacement, clear all networks |

Use synthetic data on a dedicated emulator. Review 320, 390, 600 and 840 dp windows across both themes and font scales 1.0, 1.4 and 2.0. Record the viewport, state, action, screenshot and remaining gaps. Semantics assertions alone cannot establish clipping, contrast or motion quality.
