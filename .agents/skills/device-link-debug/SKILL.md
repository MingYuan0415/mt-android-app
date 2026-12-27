---
name: device-link-debug
description: Diagnose MicroTech BLE discovery, pairing, connection loss, foreground service behavior and Device Link operation recovery. Use for Android session failures and cross-device interoperability triage.
---

# Device Link diagnosis

Start with the supplied evidence. Read the [BLE](../../../app/src/main/java/com/microtech/link/ble/README.md) or [session](../../../app/src/main/java/com/microtech/session/README.md) boundary for the first failing stage.

1. Identify app, firmware and contract revisions when available, Android version, foreground state and anonymized peer plus connection generation. Keep raw logs local. Exclude passwords, packet payloads and full addresses.
2. Locate the last successful stage. Check host permission and adapter, advertised service, GATT profile, MTU, bond and CCCD, initial queries, then the pending operation. Distinguish a background transition from link loss. Android may place Numeric Comparison in the notification shade.
3. For missing results, correlate peer, generation and operation ID. Trace ACCEPTED, the indication or GET_OPERATION, saved result, status refresh and ACK. Check foreground visibility, the [polling window](../../../app/src/main/java/com/microtech/session/README.md), manual query and device reboot. A missing record or local timeout alone cannot establish device failure. Compare a suspect packet to the [contract](../../../doc/configuration-governance.md) using synthetic data.
4. For a retained connection check user opt-in, pairing, notification lifetime and disconnect reason. For a stopped event stream verify that retry replaces the client once and returns to manual selection.
5. Reproduce the failing behavior with the smallest relevant [check](../../../doc/verification.md). For a [phone assigned for debugging](../../../AGENTS.md#default-working-mode), use `adb -s SERIAL` to run and retry the relevant [hardware scenarios](../../../doc/hardware-validation.md) directly. Preserve evidence before any reset or bond change.

Return the first failing boundary, supporting evidence, confidence, next discriminating check and unresolved hardware cases. Never infer radio security from a successful fake exchange.
