# MicroTech Android

Android companion application for MicroTech devices. The current milestone
implements the Device Link v2 binding flow over the handwritten Typed-TLV
Core v2 contract: QR and public-discovery bootstrap, BLE discovery with
service-data correlation, Secure Connections bonding, the frozen Protocomm
Security 2 adapter boundary, local confirmation with the commit-probe token,
durable binding journal, snapshot polling, operation recovery through
`GetOperation`, and authorization recovery through `GetAuthorization`.
The Wi-Fi v1 domain client (`WifiClient`) is implemented and unit-tested at
the library level but is not yet surfaced in the application UI.

The canonical wire contract is pinned as the `contracts/provisioning` Git
submodule. The gitlink is authoritative; this revision pins

expectedContractCommit=b82612f9c7c1e87c2aa2580302318db59207a855

with the consumer lock recorded in `device-link-contract.lock`. The lock,
README marker, gitlink, and checkout must agree; `verifyContractPin` enforces
this. The Security 2 client is a minimal Apache-2.0 fork of Espressif
`esp-idf-provisioning-android` (`Security2`, `srp6a`) with `byte[]`
credentials and best-effort zeroization of retained mutable buffers;
JVM-managed immutable values and library-internal copies cannot be guaranteed
to be physically erased. Upstream copyright notices are preserved in the
vendored sources. Device Link v1, Provisioning v1, and all application
protobuf artifacts are not parsed, advertised, or downgraded.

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
