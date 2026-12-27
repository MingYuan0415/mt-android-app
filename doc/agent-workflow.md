# Agent workflow

This guide owns command execution and evidence handling. [Verification](verification.md) selects checks. Start with the [setup steps](../README.md).

## Local loop

1. Start with `git status --short --branch` and `git diff --stat`. Inspect patches by path. Check `git submodule status` when the contract is involved.
2. Combine related JVM filters with repeated `--tests` in one Gradle invocation. Use `./gradlew.bat --version` when the toolchain matters. On Linux use `./gradlew`. Save verbose output with `--console=plain` under the ignored root `build/` directory and preserve the exit code.
3. On failure read the summary, then the first relevant diagnostic in the saved log or test report. If the failure repeats, compare it with the previous run and test a different hypothesis using the smallest reproducer.
4. Summarize scope, results and remaining gaps. Include environment details and evidence paths when needed to reproduce a finding. Redact identifiers and exclude credentials from reports, screenshots and logs.

## Emulator

In Android Studio Device Manager, create a Pixel 5 API 35 x86_64 AVD with the default Android image. Start it, unlock the screen and leave Bluetooth enabled. Check `adb devices` before testing. Use `connectedDebugAndroidTest` with an isolated emulator because Gradle can run the suite on multiple connected devices.

To run emulator tests while a phone is connected, target the emulator directly. With current debug and test APKs installed, replace `SERIAL` with the emulator serial and select a class or `Class#method`.

~~~powershell
adb -s SERIAL shell am instrument -w -r -e class com.microtech.ui.devicelink.FileTransferScreenTest com.microtech.test/com.microtech.SessionTestRunner
~~~

Check the runner's result and executed test count before reporting success.

## Physical devices

Match the [assigned phone](../AGENTS.md#default-working-mode) to its serial using the user's description and `adb devices -l`. Ask which phone to use only if the target remains ambiguous. Use `adb -s SERIAL` for installs, logs and the relevant [hardware scenarios](hardware-validation.md).

## Reports under app/build

| Evidence | Location |
| --- | --- |
| JVM results | `reports/tests/testDebugUnitTest/index.html` and `test-results/testDebugUnitTest/` |
| Lint | `reports/lint-results-debug.html` |
| Device tests | `reports/androidTests/connected/debug/index.html` and `outputs/androidTest-results/connected/` |
| Failure images when the runner provides an output directory | `outputs/connected_android_test_additional_output/` |
| Packages | `outputs/apk/debug/` and `outputs/apk/androidTest/debug/` |

Use XML for counts and the first failing case. Inspect a screenshot together with its test state. Keep raw artifacts out of source control.
