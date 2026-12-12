# Agent workflow

This guide owns command execution and evidence handling. [Verification](verification.md) selects checks. Start with the [setup steps](../README.md).

## Local loop

1. Inspect `git status --short --branch` and `git submodule status`. Read the affected package and the actual diff. Preserve the starting state of unrelated files.
2. Use `./gradlew.bat --version` to identify the JDK and wrapper. On Linux use `./gradlew`. Run Gradle with `--console=plain` when retaining output. Keep local logs under the ignored root `build/` directory.
3. On failure inspect the first relevant diagnostic and its context. Compare it to the previous failure before changing the hypothesis. Preserve the exit code when redirecting logs.
4. Report commands, test totals, environment, findings, evidence paths and gaps. Redact identifiers and exclude credentials from reports, screenshots and logs.

## Emulator

In Android Studio Device Manager, create a Pixel 5 API 35 x86_64 AVD with the default Android image. Start it, unlock the screen and leave Bluetooth enabled. Check `adb devices` before testing. Use an isolated emulator as the only connected target for `connectedDebugAndroidTest`, which can select multiple devices. For targeted inspection use `adb -s SERIAL` with the actual emulator serial. Hardware work follows the separate [checklist](hardware-validation.md).

## Reports under app/build

| Evidence | Location |
| --- | --- |
| JVM results | `reports/tests/testDebugUnitTest/index.html` and `test-results/testDebugUnitTest/` |
| Lint | `reports/lint-results-debug.html` |
| Device tests | `reports/androidTests/connected/debug/index.html` and `outputs/androidTest-results/connected/` |
| Failure images when the runner provides an output directory | `outputs/connected_android_test_additional_output/` |
| Packages | `outputs/apk/debug/` and `outputs/apk/androidTest/debug/` |

Use XML for counts and the first failing case. Inspect a screenshot together with its test state. Keep raw artifacts out of source control.
