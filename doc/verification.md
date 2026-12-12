# Verification by impact

Choose evidence for the behavior changed. [Agent workflow](agent-workflow.md) covers the environment and report locations. Commands use PowerShell from the repository root after [setup](../README.md).

| Tier | When | Checks |
| --- | --- | --- |
| L0 | Read-only analysis or documentation | Inspect relevant facts. Run `python -B -m unittest discover -s tests/docs` after document or skill edits |
| L1 | Code changes | Run affected JVM classes and compile the affected variant |
| L2 | UI or Android lifecycle | Add relevant instrumentation and inspect visible states using [Design](design/README.md) |
| L3 | Integrated acceptance or explicitly requested commit | Run the regular CI equivalents below, affected L0/L2 checks and review the actual diff |
| H | Explicit hardware diagnosis or acceptance | Follow [Hardware validation](hardware-validation.md) and record each scenario separately |

## Test selection

| Change | JVM or Android test and evidence |
| --- | --- |
| Codec, client or BLE adapter | DeviceLinkV1Test covers golden messages, MTU, event queues, deadlines, retries and recovery. Run the contract checker for contract changes |
| Session | DeviceLinkSessionEngineTest uses virtual time for missed indications, polling limits, concurrent queries, ACK errors, interrupted scans, connection isolation and retries |
| Service or storage | DeviceLinkSessionServiceTest covers notification copy. SessionLifecycleTest exercises binding, recreation, notification teardown, delayed service starts, foreground confirmation, retry from MainActivity and preferences |
| Presentation and credentials | DeviceLinkPresentationTest and WifiCredentialValidationTest |
| Compose, navigation or theme | DeviceLinkHomeScreenTest covers discovery, one-confirmation provisioning, read-only history, manual recovery, credentials and navigation. Inspect affected states and consumers of shared components |
| Build settings | L3 with the changed toolchain |

~~~powershell
./gradlew.bat testDebugUnitTest --tests 'com.microtech.session.DeviceLinkSessionEngineTest'
./gradlew.bat connectedDebugAndroidTest '-Pandroid.testInstrumentationRunnerArguments.class=com.microtech.session.SessionLifecycleTest'
./gradlew.bat connectedDebugAndroidTest
~~~

These instrumentation tests substitute a test client through the test application. They exercise Android and Compose without pairing with real devices. Building the test APK alone provides compilation evidence. The manual [Android UI workflow](../.github/workflows/android-ui.yml) runs all tests or the fully qualified class supplied in `test_class` on API 35. It retains results and available failure screenshots for seven days.

## Integrated checks

~~~powershell
./gradlew.bat testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest
python contracts/device_link/tooling/check.py
git diff --check
git diff --cached --check
~~~

[Regular CI](../.github/workflows/verify.yml) also checks for generated changes in a fresh checkout. Locally compare against the original working state and keep unrelated edits intact. Reuse successful evidence for unchanged inputs. List skipped cases and the reason.
