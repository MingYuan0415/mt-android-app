# Configuration and dependency ownership

This guide identifies configuration owners and how to consume a contract revision. [Verification](verification.md) owns check selection.

| Fact | Owner |
| --- | --- |
| Plugin and library versions | [Version catalog](../gradle/libs.versions.toml) |
| Gradle distribution | [Wrapper](../gradle/wrapper/gradle-wrapper.properties) |
| Daemon Java version and provisioning URLs | [Daemon JVM criteria](../gradle/gradle-daemon-jvm.properties) |
| SDK levels, application version, source sets, runner | [Android module](../app/build.gradle.kts) |
| Build environment | [Regular CI](../.github/workflows/verify.yml) and [Android UI tests](../.github/workflows/android-ui.yml) |
| Wire rules and examples | `protocol.yaml` and `vectors/golden.json` in the shared submodule |
| Android transport, reconnect, preferences and theme | [Package owners](architecture.md) |

Keep both CI Java installations aligned with the daemon criteria. The wrapper launcher can use a different compatible JVM. Check both entries in the version output described in [Agent workflow](agent-workflow.md). The Android module controls the compilation target independently.

## Device Link consumption

The Git submodule at `contracts/device_link` selects the source revision for a fresh clone. The [consumer record](../device-link-contract.lock) describes the adopted profile, format, commit, normalized digest and release status. Git identity and schema compatibility answer different questions. Local development can use another checkout while evaluating an upgrade.

1. Review upstream changes to protocol, vectors and release notes before selecting a revision. Keep changes to contract sources upstream.
2. Run the official checker and JVM vector tests in [Verification](verification.md). Record the digest reported by the checker, the adopted commit and release metadata when updating the consumer record and gitlink together. Keep these values out of Gradle and README prose.
3. For changes to wire behavior, update codec, transport or session consumers and run the applicable [device scenarios](hardware-validation.md). A documentation-only revision can share the previous digest.

The checker validates the actual contract and vectors. No build task compares Git nodes, lock metadata or generated source text. A successful check does not establish on-air interoperability.
