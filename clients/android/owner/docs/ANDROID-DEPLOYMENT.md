# Android server management

The app bundles the unchanged LETHE 0.7.4.3 server scripts under
`app/src/main/assets/server/`. The Android manager uses the same JSON event
protocol and the same ownership and deletion-plan checks as the Windows client.

## UI integration

Create `new DeployManager(context, profile)` once per deployment dialog.
Run `execute(action, confirmation, progress)` from a background executor.
`Progress.onProgress(String)` runs on that executor and should post to the UI.

Supported actions:

- `status`: checks server. Its result enables mutation for five minutes.
- `auto-install`: installs TCP and UDP; needs a fresh compatible status result.
- `udp-remove`: requires `{ "udpConfirmed": true }` after explicit confirmation.
- `remove-plan`: returns the backend's paths, services, domain and plan token.
- `remove`: requires exact `{ "planToken": "...", "confirmDomain": "..." }`
  from the fresh plan after the user types its domain.

For a combined removal, first check VPS, confirm removal of UDP if installed,
wait for `udp_absent` with `udpInstalled=false`, request a new TCP removal plan,
show its contents, then ask the user to type the exact domain. A declined second
confirmation preserves TCP; already-confirmed UDP deletion has happened.

The manager holds the caller's profile object but snapshots it per operation.
Changing any profile field invalidates the cached check and removal plan.
Generate and save missing TCP/UDP credentials before the check preceding an
installation. Windows imports should already contain both current profiles.
The manager never writes a new password to the user's stored profile.

A missing SSH key pin returns `host_key_required`; a differing key returns
`host_key_mismatch`. Both include the observed `fingerprint` and `keyType`.
No credentials or commands are transmitted before the exact key is accepted.
The UI must show the pin and require an explicit verification against the VPS
console before saving it; mismatch must never be replaced automatically.

Do not offer deployment while the local VPN is connected. Once a mutation
starts, keep its execution owner alive until completion. `cancel()` disconnects
this client but cannot promise that the remote operation was rolled back;
a later status check is required.

## Dependencies and provenance

- JSch `com.github.mwiede:jsch:0.2.26`.
  Official source: https://github.com/mwiede/jsch/tree/jsch-0.2.26
- Bouncy Castle `org.bouncycastle:bcprov-jdk18on:1.80`.
  Source: https://github.com/bcgit/bc-java/tree/r1rv80
- The JSch README documents the Java 8 baseline and BC support for Ed25519 and
  X25519. Android uses the explicit BC adapters for these algorithms; it does
  not replace the Android security provider.
- Licenses are preserved in `vendor/licenses/`.

## Validation

`DeployManagerTest` has 13 local JVM tests with a fake SSH transport. They cover
host pin refusals before uploads/commands, required recent status, changes to
settings, foreign-server refusal, UDP confirmation, fresh deletion plans,
exact domain/token and replay refusal, failed stage ownership, absent reports,
credential URI decoding, canonical configuration hashing, secret redaction,
and SHA256 calculation from the actual SSH public-key blob.

They compiled and passed using the installed JBR with Java 17 bytecode and the
Android SDK API 37 compile jar. No real SSH connection or VPS mutation was used.
