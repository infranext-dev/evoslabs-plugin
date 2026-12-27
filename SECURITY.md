# Security Policy

Independent security review of this source-available repository is welcome under the terms of [LICENSE](LICENSE) (read-only inspection). Please report vulnerabilities privately rather than publishing exploit code or redistributing source excerpts.

## Reporting a Vulnerability

Report security issues privately using **GitHub Private Vulnerability Reporting**:

- Open the **Security** tab → **Advisories** → **Report a vulnerability**.

You can also contact `support@evoslabs.dev` for private coordination. Do **not** open a public issue, pull request, or discussion post for a suspected vulnerability.

## What Never to Post Publicly

- Never share `plugins/EvosLabs/server-token` or any bearer token.
- Never share pairing codes from `/evos link <code>`.
- Never share unredacted server logs, config files with private URLs, or credentials.

## Token Handling

- Outbound HTTPS only (plain HTTP is rejected for all non-loopback hosts).
- Pairing codes are single-use and short-lived.
- The server token is stored locally in `plugins/EvosLabs/server-token` with owner-only file permissions where supported by the operating system.
- The EvosLabs API stores only a SHA-256 hash of the token for lookup.
- Never point the plugin at untrusted third-party API URLs.

## Redacting Logs Before Sharing

Before attaching logs to a private report:

1. Replace any bearer token or pairing code with `[REDACTED]`.
2. Remove private hostnames, IP addresses, and player usernames if not relevant to the reproduction.
3. Include the plugin version, Paper version, Java version, and Skript version.
