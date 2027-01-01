# Security Policy

## Security Model (Android-only fork)

This fork runs a **host service on Android** and serves a browser viewer over plain HTTP on port `8080`:

- **Access code**: Each app launch generates a cryptographically random 6-character code (16-symbol alphabet, `SecureRandom`). `POST /api/auth` validates the code in constant time and issues an `HttpOnly; SameSite=Lax` session cookie. All other `/api/*` endpoints (including `/api/status` and `/api/offer`) return `401 {authRequired:true}` without a valid cookie.
- **Media & input**: Video and input travel over WebRTC with DTLS-SRTP encryption via the in-tree `tailrtc` engine (ICE/STUN, Mbed TLS). No third-party relay or cloud account is used.
- **Input injection**: Remote touch requires the user to explicitly enable the app's Android Accessibility service. Gestures are dispatched through `AccessibilityService.dispatchGesture`.

## Threat boundaries

- Signaling and authentication are **plain HTTP**. Only run this on a trusted private LAN or inside an encrypted VPN/mesh such as Tailscale. Do not expose port `8080` to the public internet or untrusted networks; an attacker on the path could intercept the access code or tamper with SDP/DTLS fingerprints.
- The 6-character code is a pairing credential, not a substitute for network isolation. Restarting the app rotates the code and invalidates previously issued cookies.
- The web viewer assets (HTML/JS/CSS) are served publicly so the login form can render; they contain no session data or host state.
- No telemetry, analytics, cloud accounts, or third-party relays are used.

## Supported Versions

Security fixes apply to the latest version of this fork.

## Reporting a Vulnerability

Use [GitHub Private Vulnerability Reporting](https://github.com/by2314/tailremote-android/security/advisories/new) instead of public issues. Include a reproduction, affected device/Android version, and impact.