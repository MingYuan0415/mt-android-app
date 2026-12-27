# Verification by impact

Trace the diff to the code that uses each changed API, resource, configuration or contract. Select the smallest set of checks that exercises the affected behavior. The tiers are independent. [Agent workflow](agent-workflow.md) covers the environment and report locations. Commands use PowerShell from the repository root after [setup](../README.md).

| Tier | When | Checks |
| --- | --- | --- |
| L0 | Read-only analysis or documentation | Inspect relevant facts. Run `python -B -m unittest discover -s tests/docs` after document or skill edits |
| L1 | Code or build changes | Run relevant JVM methods or classes. Compile separately only for affected variants the selected tasks miss |
| L2 | UI or Android lifecycle | Run targeted instrumentation. Inspect changed visible states and affected shared component consumers using [Design](design/README.md) |
| L3 | Explicit full regression, release acceptance or project-wide impact | Run the [integrated checks](#integrated-checks) and any applicable L0/L2 checks |
| H | Development or debugging on an assigned device, hardware diagnosis or acceptance | Run the relevant [hardware scenarios](hardware-validation.md) and record each result |

## Test selection

Pick individual cases from these candidates. For example, a file browser breadcrumb change can use the navigation case in FileTransferScreenTest. A change to shared stream ownership also needs coverage from the file and network sessions that use it.

| Change | JVM or Android test and evidence |
| --- | --- |
| Codec, client or BLE adapter | DeviceLinkV1Test covers golden messages, MTU, event queues, deadlines, retries and recovery. Run the contract checker for contract changes |
| Session | DeviceLinkSessionEngineTest uses virtual time for missed indications, polling limits, concurrent queries, ACK errors, interrupted scans, connection isolation and retries |
| Stream | StreamConnectionTest |
| File transfer | DeviceFileClientTest, FileTransferSessionTest, TransferStoreTest, FileTransferScreenTest |
| Network sharing | NetworkProtocolTest, NetworkRelayTest, NetworkSharingSessionTest, NetworkSharingScreenTest |
| Service or storage | DeviceLinkSessionServiceTest covers notification copy. SessionLifecycleTest exercises binding, recreation, notification teardown, delayed service starts, foreground confirmation, retry from MainActivity and preferences |
| Presentation and credentials | DeviceLinkPresentationTest and WifiCredentialValidationTest |
| Compose, navigation or theme | DeviceLinkHomeScreenTest covers discovery, one-confirmation provisioning, read-only history, manual recovery, credentials and navigation. Inspect affected states and consumers of shared components |
| Build settings | Run affected tasks with the changed toolchain |

~~~powershell
./gradlew.bat testDebugUnitTest --tests 'com.microtech.session.NetworkSharingSessionTest'
./gradlew.bat connectedDebugAndroidTest '-Pandroid.testInstrumentationRunnerArguments.class=com.microtech.ui.devicelink.FileTransferScreenTest#breadcrumbsJumpToAnyParentAndControlsStayVisibleWhileScrolling'
~~~

These instrumentation tests substitute a test client through the test application. They exercise Android and Compose without pairing with real devices. Building the test APK alone provides compilation evidence. The manual [Android UI workflow](../.github/workflows/android-ui.yml) runs all tests or the fully qualified class supplied in `test_class` on API 35. It retains results and available failure screenshots for seven days.

## Commit review

Review the staged patch against the requested scope. Run `git diff --check` and `git diff --cached --check`. Reuse passing checks when the staged inputs match what was tested, including dependencies, toolchain and relevant runtime conditions. Account for unstaged changes when comparing inputs. Run only missing or invalidated checks. A commit alone never triggers L3.

## Integrated checks

~~~powershell
./gradlew.bat testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest
python contracts/device_link/tooling/check.py
~~~

[Regular CI](../.github/workflows/verify.yml) also checks for generated changes in a fresh checkout. Locally compare against the original working state and keep unrelated edits intact. For a requested full instrumentation run, use `./gradlew.bat connectedDebugAndroidTest` on an [isolated emulator](agent-workflow.md#emulator).
