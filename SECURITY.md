# Security Policy — FALCON

## Supported Versions

| Version | Supported |
|---|---|
| `6.5.x` | Yes |
| `< 6.5.0` | Please update to the latest release |

## Data & Privacy Model
- **On-device processing:** Media extraction, Aria2c transfers, and FFmpeg muxing execute locally on the user's device.
- **Session cookies:** Optional Facebook/Instagram/X/LinkedIn login cookies are stored exclusively on-device for authenticated story/post access and are never uploaded to developer-owned analytics servers.
- **Optional Cloud fallback:** Only invoked if the user explicitly triggers cloud fallback when local extraction fails.

## Reporting a Vulnerability
Please **do not** open a public GitHub issue for security vulnerabilities.

Email `nguyenvuu190911@gmail.com` with subject `[SECURITY] FALCON - <short summary>` including:
- Affected version and Android API level
- Steps to reproduce or proof of concept
- Potential impact and suggested remediation (if known)

We aim to acknowledge reports within 48 hours and coordinate a fix before public disclosure.
