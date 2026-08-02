# MicroTech Android

Android companion application for MicroTech devices. The current milestone
implements the provisioning foundation: QR bootstrap, BLE transport,
Protocomm Security 2, encrypted status notifications, Wi-Fi operations, and
state models for a later Compose user interface.

The canonical wire contract is pinned as the `contracts/provisioning` Git
submodule. Generated Java lite protobuf classes are build output and are never
committed.

## Build

Use Android Studio's bundled JDK and an installed Android SDK, then run:

```powershell
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug
```

Initialize the contract after cloning with:

```powershell
git submodule update --init --recursive
```

No firmware source is owned or modified by this repository.
