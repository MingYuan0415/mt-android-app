# MicroTech Android

Android companion application for MicroTech devices. The current milestone
implements the Device Link v1 binding flow: QR bootstrap, BLE discovery with
discriminator matching, Secure Connections bonding, Protocomm Security 2 with
raw byte credentials, local confirmation, durable binding journal, and
recovery through `GetAuthorization`.

The canonical wire contract is pinned as the `contracts/provisioning` Git
submodule. The gitlink is authoritative; this revision pins
`02827e7db8ff1ba77a5157badca9b312972bf6af`. Generated Java lite protobuf classes are build
output and are never committed. The Security 2 client is a minimal Apache-2.0
fork of Espressif `esp-idf-provisioning-android` (`Security2`, `srp6a`) with
`byte[]` credentials and best-effort zeroization of retained mutable buffers;
JVM-managed immutable values and library-internal copies cannot be guaranteed
to be physically erased. Upstream copyright notices are preserved in the
vendored sources. The Android build generates only Device Link protobufs; the
shared contract keeps provisioning v1 schemas as historical artifacts.

## Build

Use Android Studio's bundled JDK and an installed Android SDK, then run:

```powershell
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest verifyContractPin
```

Initialize the contract after cloning with:

```powershell
git submodule update --init --recursive
```

No firmware source is owned or modified by this repository.
Real-device interoperability remains pending; see
[`DEVICE_LINK_HARDWARE_VALIDATION.md`](DEVICE_LINK_HARDWARE_VALIDATION.md).
