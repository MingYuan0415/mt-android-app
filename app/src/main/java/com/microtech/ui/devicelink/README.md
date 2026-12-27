**English** | [简体中文](README_ZH.md)

# Device Link UI

[DeviceLinkApp](DeviceLinkApp.kt) collects the [session](../../session/README.md) with lifecycle awareness. [Home](DeviceLinkHomeScreen.kt) hosts navigation and device selection. [Presentation](DeviceLinkPresentation.kt) derives labels, tones and available actions from snapshots.

## State and actions

The host requests nearby-device permissions when the user adds a device. [Discovery](DeviceDiscoveryScreen.kt) scans once per session, shows each full Bluetooth address on its own line and connects on selection. The home screen restores the last synchronized device without a scan. Switching a connected device requires confirmation. Android handles pairing. The host preserves navigation across temporary unbinding. A failed session can be retried.

[Overview](DeviceOverviewScreen.kt) separates Bluetooth and device Wi-Fi. A new sharing-capable peer stays on the overview for the user to choose Wi-Fi or phone sharing. A legacy peer without saved networks opens the [Wi-Fi flow](DeviceWifiScreen.kt) after synchronization. Scan automatically once per connection. Old results remain read-only, and a rejected scan requires a manual retry. All-whitespace SSIDs get a visible label without changing the name sent to the device. When switching networks, the keyboard action dismisses the keyboard. Only the switch button authorizes a disconnect. Keep the form open if the session declines to start. Clear passwords on accepted submission, open security, device switch, re-pairing or exit. An authentication retry reuses the network name and never restores the password.

The user can return home during provisioning or query an unresolved result directly. [Settings](DeviceSettingsScreen.kt) groups background retention, device information, diagnostics and bond replacement. Clearing Wi-Fi removes all saved networks. Pending notification and location permission requests survive rotation and apply only to the same synchronized pairing. Dialog bodies scroll independently of the actions.

The first connection asks for weather sharing consent. The host requests approximate location permission only when the user enables sharing. Settings shows synchronization, failure and pending removal for the selected device and offers manual update and removal retries.

## Phone sharing

The [sharing screen](NetworkSharingScreen.kt) exposes sharing and metered access. It shows the phone network, device route, rates and traffic totals in each direction. Session state drives eligibility, channel contention and background retention hints. The debug build exposes a connection test when the peer advertises diagnostics. NetworkSharingScreenTest exercises switches, status and recreation.

## Photo clock wallpaper

On a connected device with wallpaper support, open **主页壁纸** on the device
overview. The [editor](WallpaperScreen.kt) uses the reported display size.
Pick a photo with the system picker, drag or pinch to adjust the centered crop
and tap **设为主页壁纸**. The clock and shade appear only in the preview.
The [session](../../session/README.md#file-transfers) sends the JPEG and
selects the photo clock. Reopening the page shows the saved crop when the
device binding and filename match the phone's copy. If that copy is unavailable,
the page shows the selected filename. **恢复默认壁纸** selects the built-in
lighthouse even when the SD card is unavailable.

## File transfer

The [file page](FileTransferScreen.kt) is available on a synchronized device advertising
the file capability. Directory entries load in batches with folders first. The path stays
visible while scrolling. Tap an ancestor to jump to it. Toolbar and system Back go up one
directory when browsing is available. The upload button and transfer controls sit below
the list or beside it in wide layouts. Upload uses the system document picker. Selecting
a file downloads it to `Download/MicroTech/`. The service owns progress and pause state
across navigation and configuration changes.

## Test boundary

DeviceLinkPresentationTest checks mapping. DeviceLinkHomeScreenTest exercises Compose semantics and actions. WallpaperScreenTest checks orientation, crop restoration, export and the built-in wallpaper flow. Review visible layout and accessibility separately using the [design matrix](../../../../../../../../doc/design/README.md).
