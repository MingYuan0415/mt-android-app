# MicroTech Android

Android companion application for MicroTech devices. The active milestone
uses the Device Link v1 contract: one write characteristic, one indicate
characteristic, fixed little-endian packets, one operation slot, and explicit
operation recovery. The v1 client uses Android LE Secure Connections with
Numeric Comparison and a single persistent bond.

The canonical wire contract is pinned as the `contracts/device_link` Git
submodule. The gitlink is authoritative; this revision pins

expectedContractCommit=ec245e4e1bbf85ef73b003132679227d6ef4591b

expectedContractSchemaDigest=2b6a39f2dc2bc9f846ee4ab79dc4fc0f15c0208c43dcfc08117ef1372e4bdda8

with the consumer lock recorded in `device-link-contract.lock`. The lock,
README marker, gitlink, and checkout must agree; `verifyContractPin` enforces
this. Pairing is delegated to Android BLE LE Secure Connections Numeric
Comparison with MITM and a device-controlled physical confirmation window.
The v1 profile keeps one persistent Bond; on-air security and interoperability
remain hardware validation items until the Device build environment is available.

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
