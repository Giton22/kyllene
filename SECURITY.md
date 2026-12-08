# Security Policy

## Supported Versions

Only the latest release of Kyllene receives security updates. Older releases are not patched; please update to the latest release before reporting an issue or when applying a fix.

| Version | Supported |
| ------- | --------- |
| `0.21.x` (latest release) | Yes |
| `< 0.21.0` | No |

Kyllene is a client for [Hermes Agent](https://github.com/NousResearch/hermes-agent). If a vulnerability affects Hermes Agent or `hermes dashboard` rather than Kyllene itself, report it directly to the Hermes Agent project.

## Reporting a Vulnerability

Please report security vulnerabilities privately through GitHub Private Vulnerability Reporting:

- [Report a vulnerability on GitHub](https://github.com/Giton22/kyllene/security/advisories/new)

Do not open a public GitHub issue or post vulnerability details in the Discord server.

### What to Include

To help reproduce and assess the issue quickly, please include:

- **Affected component**: Android app (`full` or `foss`), Wear OS companion, desktop app, Pebble watchapp, or shared core.
- **Kyllene version**: found under **Settings -> About -> App version**.
- **Environment**: device or OS version, Hermes Agent version, and connection setup (for example, local Wi-Fi, Tailscale, HTTPS, or Cloudflare Access), if relevant.
- **Description and impact**: what the vulnerability is and what an attacker could do with it.
- **Reproduction steps**: clear steps or a minimal proof of concept.
- **Suggested fix or mitigation**, if you have one.

Please omit real passwords, gateway tokens, private gateway addresses, and personal chat contents from your report.

## Response Expectations

- **Acknowledgement**: you can expect an initial response within **7 days**.
- **Triage and updates**: after confirming the report, the maintainer will assess severity, work on a fix, and share status updates in the private GitHub security advisory.
- **Coordinated disclosure**: please keep details private until a patched release is published or a disclosure date is agreed upon.
