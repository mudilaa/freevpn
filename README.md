# Aura VPN

Android VPN client using the sing-box core. No VPN servers are bundled; add a
server link you control or have permission to use from **Servers → Add server**.

Supported imports: `vless://` (including Reality), `vmess://`, `trojan://`,
`ss://`, `hysteria2://` / `hy2://`, and HTTPS subscriptions containing
supported links as plain text or Base64. Subscription requests retry with
common client User-Agent values if the provider says the device is unsupported.
Subscriptions are refreshed when the app opens, at most once per 24 hours, or
manually from the server list; their URLs are stored in app-private storage.
The app requests Android's VPN permission on the first connection and routes
device traffic through the selected profile. TLS certificate validation stays
enabled.

Each server has a manual TCP-connect latency check. This measures the server
port's TCP response time, not end-to-end VPN throughput; UDP-only servers may
not respond to this check.

## Building

Push to GitHub or run the **Build Aura VPN APK** workflow manually. Download
the `Aura-VPN-APK` artifact from the completed workflow run. The APK is
debug-signed for installation/testing; it is not a Play Store release.

The workflow builds sing-box `v1.14.9` into `libbox.aar` and then builds the
Android app. Aura and the included sing-box library are distributed under
GPL-3.0-or-later; see `LICENSE` and `THIRD_PARTY_NOTICES.md`.

## Current limitations

Per-app routing and live traffic counters are not implemented. The UI does not
show demo servers or simulated connection statistics.
