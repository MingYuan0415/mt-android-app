**English** | [简体中文](README_ZH.md)

# MicroTech Android

Choose a nearby MicroTech device, pair through Android and configure its Wi-Fi connection with Device Link v1. Android handles Numeric Comparison and the device requires local confirmation. See [Session](app/src/main/java/com/microtech/session/README.md) for connection lifetime and background behavior.

Tap **添加设备** to request nearby-device access. Choose the device and confirm the same digits on both screens. Select Wi-Fi and submit once. Keep the app in the foreground until the result appears. The app remembers the last synchronized device and reconnects on foreground entry when Bluetooth is ready. To switch networks later, open the device Wi-Fi row on the home screen.

Choose **同步手机位置** on first connection to share your approximate location with that device. The app requests one fix per foreground connection over Bluetooth. The device stores the coordinates across restarts and uses them for weather requests. Turn sharing off in Settings to clear the saved location. An offline device receives the clear command on its next connection.

## Quick start

Install JDK 25, the Android SDK packages in [CI](.github/workflows/verify.yml) and Python with pip. Configure Android Studio's SDK path or ANDROID_HOME. Android Studio's bundled JDK can launch the wrapper. The [Gradle daemon](gradle/gradle-daemon-jvm.properties) requires Java 25. If Gradle cannot find it locally, automatic provisioning needs network access. Check both JVMs with ./gradlew.bat --version.

Run from the repository root in PowerShell.

~~~powershell
git submodule update --init --recursive
python -m pip install -r contracts/device_link/requirements.txt
./gradlew.bat assembleDebug
~~~

On Linux use ./gradlew. The debug APK is in app/build/outputs/apk/debug/.

## Engineering

- [Architecture](doc/architecture.md) and [contributor guide](AGENTS.md)
- [Contract and dependency ownership](doc/configuration-governance.md)
- [Verification](doc/verification.md) and [hardware acceptance](doc/hardware-validation.md)

Interoperability with firmware remains pending. The App consumes the shared contract and owns no firmware sources.
