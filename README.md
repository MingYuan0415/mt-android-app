# MicroTech Android

Android companion application for MicroTech devices. The active milestone
uses the small Device Link v3 contract: one write characteristic, one notify
characteristic, fixed little-endian packets, one outstanding command, and
event-driven Wi-Fi state. The v3 client deliberately keeps the application
layer to authenticated BLE plus fixed command payloads; it has no second
protocol, job journal, or operation recovery protocol.

The canonical wire contract is pinned as the `contracts/device_link` Git
submodule. The gitlink is authoritative; this revision pins

expectedContractCommit=ed621bd7094fbb8dee4d97b509736fb3d8d5e1cc

expectedContractSchemaDigest=144a477cebadaae09e4eb20346a64d34d27fbe31f72c38503e2f3c47e1b0120e

with the consumer lock recorded in `device-link-contract.lock`. The lock,
README marker, gitlink, and checkout must agree; `verifyContractPin` enforces
this. Pairing is delegated to Android BLE LE Secure Connections with MITM and
a short physical confirmation window. The preferred v3 mode does not persist
a Bond; this remains a hardware validation item until the Device build
environment is available.

## Build

Use Android Studio's bundled JDK and an installed Android SDK, then run:

```powershell
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest verifyContractPin
```

Initialize the contracts after cloning with:

```powershell
git submodule update --init --recursive
```

The former v2 contract is archived separately and is not part of this App
checkout. No firmware source is owned or modified by this repository.
Real-device interoperability remains pending; see
[`DEVICE_LINK_HARDWARE_VALIDATION.md`](DEVICE_LINK_HARDWARE_VALIDATION.md).
