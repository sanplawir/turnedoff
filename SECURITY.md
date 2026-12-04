# Security Policy

## Supported Versions

| Version | Supported |
| ------- | --------- |
| 1.0.x   | Yes       |

## Security Architecture of turnedoff

`turnedoff` is engineered with a strict local-first security posture:

- **Strict HTTPS-Only Networking:** Android `network_security_config.xml` explicitly disables cleartext HTTP (`cleartextTrafficPermitted="false"`). Every RSS feed URL, model download URL, redirect target, and app update manifest URL is validated by `UrlSecurityValidator` to enforce `https://` and block SSRF targets (loopback, link-local, RFC 1918 private networks, and cloud metadata IPs).
- **XXE-Hardened XML Parsing:** RSS and Atom feeds are parsed with external general/parameter entities disabled and an empty `EntityResolver`.
- **100% On-Device Data Privacy:** Chats, synced news articles, and queued queries are stored exclusively in private app SQLite storage (`android:allowBackup="false"` and strict `data_extraction_rules.xml`). Zero analytics, ads, or cloud AI telemetry.
- **Minimal Android Permissions:** Only `INTERNET`, `ACCESS_NETWORK_STATE`, and optional `POST_NOTIFICATIONS`.
- **Signed & Verifiable Releases:** Every release APK is R8-minified, signed with a 4096-bit RSA release key kept strictly outside source control, and published with its exact SHA-256 checksum in both GitHub Releases and `version.json`.
- **Hardened Download Site:** Hosted over HTTPS on GitHub Pages with a strict Content Security Policy (`default-src 'self'`, zero inline scripts, zero third-party CDNs or trackers).

## Reporting a Vulnerability

If you discover a security issue in the Android app, update manifest, or download website:

1. **Do not** open a public issue with exploit details.
2. Use GitHub's **Private Vulnerability Reporting** ("Security" tab -> "Report a vulnerability") on this repository.
3. Include steps to reproduce, affected version, and impact. We will acknowledge reports within 72 hours and ship a verified patch release.
