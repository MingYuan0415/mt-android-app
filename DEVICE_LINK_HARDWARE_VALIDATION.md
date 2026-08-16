# Device Link v2 hardware validation

Status: pending. Do not mark the contract `verified.yaml` combination as
verified until an immutable Android commit and firmware commit complete this
checklist.

## Discovery and GATT

- Confirm Flags `0x06`, Device Link v2 service data (five bytes:
  `version=2`, mode flags, nonzero three-byte identifier), and short name
  `MT` are all present in the primary legacy advertisement rather than the
  scan response. Android may merge primary and scan-response data in
  `ScanRecord`; use the HCI trace, not the merged byte array, as evidence for
  placement and AD order.
- Confirm the v2 characteristic set: `link_state` (read/notify), `session_rx`
  / `session_tx` (Write Request / indication), and `control_rx` / `control_tx`
  (Write Request / indication). No Transfer service and no v1 UUIDs may
  appear.
- Exercise scan (public and bindable modes), connect, cancellation,
  indication timeout, disconnect, and reconnect recovery on at least the
  minimum MTU and preferred MTU (498).

## Security and lifecycle

- Complete the positive QR binding path on a real device: link-v2 QR
  discriminator correlation, QR POP Security 2, Secure Connections bonding,
  GetManifest validation, AuthorizePrepare, local confirmation, the
  AuthorizeCommit probe (`CONFIRMATION_REQUIRED` + token), the accepted Commit
  retry, and the first authorized `GetLinkSnapshot`.
- Complete the positive public-discovery path: derived public SRP password
  (KAT in `fixtures/core/v2/security.json`), candidate admission, local
  confirmation, and Commit. Confirm a bound device reached via public
  discovery stays read-only (Prepare returns `RESOURCE_EXHAUSTED`).
- Confirm the Security 2 AES-GCM counter convention: a single shared counter
  starting at 1 (from the Resp1 nonce) that increments after both encrypt and
  decrypt, with the 12-byte nonce built from the first eight device nonce
  bytes plus the big-endian counter. The pinned contract does not freeze this
  rule (`security_adapter.json` is descriptive); the App asserts it only in
  JVM tests, so a real device exchange must confirm the counter stays
  synchronized across a request/response pair and a later reconnect.
- Disconnect after Commit, establish a new Security 2 session with the stored
  long-term credential, and recover authorization with `GetAuthorization`
  (recovery bit, session channel).
- Confirm request call ids restart at 1 on a new Security 2 epoch and are
  contiguous within an epoch; confirm duplicate/conflict behavior against
  `fixtures/core/v2/replay.json`.
- Confirm operation slots, terminal retention (half-open 60 000 ms), and
  `RESOURCE_EXHAUSTED`/`NOT_FOUND` behavior against
  `fixtures/core/v2/operations.json`.
- Exercise the semantic cases classified as hardware-required by
  `ContractFixtureCoverageTest`. Record a separate result for every fixture
  ID, including NVS failure, orphan-bond cleanup, replacement crashes,
  revoke/reset recovery, ACL limits, SC-only pairing, CCCD restoration,
  request/epoch sequence rules, and atomic snapshot baselines.
- Verify POP, discriminator, application credentials, and authorization IDs
  do not appear in logs, backups, device transfer, or crash reports.

## Evidence

- The App-side JVM inventory (`testDebugUnitTest`) consumes the pinned
  contract fixtures directly; a green JVM test is not device evidence.
- Record Android, firmware, and contract commits plus device/OS identifiers.
- Attach one pass/fail result per shared semantic fixture ID. A fixture
  marked hardware-required is pending until its device trace and state
  assertions are recorded.
- Attach the shared fixture results and BLE traces for the positive flows
  (QR and public discovery) and every failure. Record the negotiated MTU,
  GATT channel, request type, result, and post-condition needed by each case.
- Update `contracts/provisioning/compatibility/verified.yaml` only in a later
  contract commit after every required scenario passes.
