**English** | [简体中文](README_ZH.md)

# Device Link UI

[DeviceLinkApp](DeviceLinkApp.kt) collects the [session](../../session/README.md) with lifecycle awareness. [Home](DeviceLinkHomeScreen.kt) hosts navigation and device selection. [Presentation](DeviceLinkPresentation.kt) derives labels, tones and available actions from snapshots.

## State and actions

Pages send actions through callbacks. The host handles permissions and system settings. The session owns the connection and per-device history. Keep sheet visibility, focus and transient input local. Clear the password on submission or switching to open security. Never restore credentials from saved state. A missing service shows loading or a binding retry. A failed event stream offers a session retry.

Selecting a candidate requests a single connection. While a device operation is active, Settings allows status and operation queries between exchanges. Wi-Fi links to Settings when manual recovery is needed. An interrupted scan labels prior results as stale.

## Test boundary

DeviceLinkPresentationTest checks mapping. DeviceLinkHomeScreenTest exercises Compose semantics and actions. Review visible layout and accessibility separately using the [design matrix](../../../../../../../../doc/design/README.md).
