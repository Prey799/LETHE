# LETHE Android native engines

The application supports arm64-v8a, Android 10 (API 29) and later.

HTTPS/TCP uses the official NaiveProxy Android executable. UDP/HTTP3 uses
sing-box's Hysteria2 outbound, with both TCP and UDP destinations supported.
The service starts only the selected engine, listening on `127.0.0.1:10808`.
The executable is loaded from `ApplicationInfo.nativeLibraryDir`; Android's
native library extraction must remain enabled. Credentials occur only in the
private runtime configuration file, never in process command arguments.

The HEV AAR exposes `hev.htproxy.TProxyService`. `TunnelBridge.start` creates
HEV's worker thread, and returns before its event loop starts. Check
`TunnelBridge.isRunning()` after startup and during the session. Stop HEV on
a background thread, then close the service-owned `ParcelFileDescriptor`.
HEV does not close an externally supplied TUN descriptor. Statistics are
`[txPackets, txBytes, rxPackets, rxBytes]` and reset each session.

The service must capture IPv4 `0.0.0.0/0` and IPv6 `::/0`, use local addresses
`198.18.0.1/30` and `fdfe:dcba:9876::1/126`, and advertise DNS `198.18.0.2`.
Exclude only the LETHE application's own UID from VPN routing, so its native
engine sockets can reach the configured server without routing loops.

HEV's mapped DNS answers A queries with synthetic addresses from
`100.64.0.0/10`, then substitutes the original hostname in SOCKS requests.
Destination resolution happens at the VPN server. AAAA queries return a
successful empty answer; literal IPv6 connections are still captured by TUN.
Normal non-DNS UDP is not supported by the HTTPS/TCP Naive transport and its
SOCKS server rejects UDP association. The Hysteria2 mode carries that traffic.
No fallback to direct Internet traffic is configured in either engine.

`EngineConfig.java` uses the activated profile server IPv4 for the connection and
the stored domain for certificate verification. It refuses a mismatched
Naive profile or a mismatched UDP domain/port and never disables TLS checking.

## Sources and reproducibility

- [NaiveProxy v154.0.8037.49-5](https://github.com/klzgrad/naiveproxy/releases/tag/v154.0.8037.49-5), Android arm64 plugin APK. Only its `libnaive.so` is packaged.
- [HEV 2.19.3](https://github.com/heiher/hev-socks5-tunnel/releases/tag/2.19.3), official self-contained Android AAR.
- [sing-box v1.14.4](https://github.com/SagerNet/sing-box/tree/v1.14.4), Android arm64 CLI; custom source build uses `with_quic` and explicit 16 KiB linker page alignment.
- [HEV JNI implementation](https://github.com/heiher/hev-socks5-tunnel/blob/2.19.3/src/hev-jni.c) and [mapped DNS implementation](https://github.com/heiher/hev-socks5-tunnel/blob/2.19.3/src/hev-mapped-dns.c).

Release downloads and their GitHub-published SHA-256 checksums are pinned in
`dependencies.lock.json`. `Restore-Engines.ps1` restores those exact downloads.
`Build-SingBox-Android.sh` rebuilds the fixed source release using Go and NDK
r28c, for a package supporting both 4 KiB and 16 KiB Android memory pages.
License texts are in `vendor/licenses`.

`tests/EngineConfigTest.java` compiles on a normal Java runtime with org.json;
it uses synthetic values only, checks generated configuration, and rejects
malformed or inconsistent profiles. Hardware VPN connectivity needs a phone
or emulator; desktop config checks do not establish a real VPN connection.
