# MicroTech Android

Android companion application for MicroTech devices. The active milestone
uses the Device Link v1 contract: one write characteristic, one indicate
characteristic, fixed little-endian packets, one operation slot, and explicit
operation recovery. The v1 client uses Android LE Secure Connections with
Numeric Comparison and a single persistent bond.

The canonical wire contract is pinned as the `contracts/device_link` Git
submodule. The gitlink is authoritative; this revision pins

expectedContractCommit=0bbb552fe8781f4a973d1ef6e0fd88c09159b742

expectedContractSchemaDigest=465bdc3dd09cb8b053a63d778d3e80d2f06fe3957a5e466f564fedc24353e5ed

with the consumer lock recorded in `device-link-contract.lock`. The lock,
README marker, gitlink, and checkout must agree; `verifyContractPin` enforces
this. Pairing is delegated to Android BLE LE Secure Connections Numeric
Comparison with MITM and a device-controlled physical confirmation window.
When the device requests bonding, the app may start Android's public
`createBond()` flow once per connection. MIUI may present the Numeric
Comparison request as a notification instead of a foreground dialog; a normal
third-party app cannot force that system UI or confirm pairing on the user's
behalf.
While system confirmation is pending, the App keeps the GATT session alive
when Android backgrounds the Activity. This is the only background exception
and remains bounded by the 120-second pairing deadline.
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
