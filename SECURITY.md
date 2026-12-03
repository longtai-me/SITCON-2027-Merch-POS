# Security Policy

## Supported Versions

| Version | Supported |
| --- | --- |
| `2.0.x` | :white_check_mark: |
| `< 2.0.0` | :x: |

## Security Architecture Baseline

SITCON 2027 Merch POS is engineered for operation on **untrusted / shared event Wi-Fi**:

- **Transport**: Built-in TLS 1.2 / 1.3 with an ephemeral local Root CA (CA private key discarded immediately after signing) and a strict leaf server certificate (`cA=FALSE`, `digitalSignature` only, `serverAuth`, IP SAN) using a 6-suite AEAD-only whitelist (zero CBC / SHA-1 / RSA key exchange).
- **Key Storage**: Mandatory `AndroidKeyStore` AES-256-GCM wrapping with per-secret GCM AAD isolation (`tls_privkey`, `card_hmac_key`, `ext_api_key`), `allowBackup="false"`, zero plaintext fallback, and fail-closed NFC key handling.
- **Web POS Auth**: Physical NB55 NFC approval required for all web sessions, PBKDF2-HMAC-SHA256 (100,000 iterations), `__Host-` `HttpOnly; SameSite=Strict; Secure` cookies, `X-Requested-With: fetch` enforcement on all `/api/*`, single-flight anti-TOCTOU lock, and `Semaphore(2)` PBKDF2 throttling.
- **External API (`/api/v1/*`)**: Disabled by default, strictly isolated from checkout/orders/staff/backup, mandatory HMAC-SHA256 + ±60s timestamp + 150s nonce replay cache, and byte-level IPv4/IPv6 CIDR allowlist (rejecting `/0` wildcards).
- **Audit Separation**: Operational financial logs (`audit_log`, 5,000 rows) are physically separated from throttled network security alerts (`security_log`, 1,000 rows).

## Reporting a Vulnerability

Please **do not** disclose security vulnerabilities in public GitHub issues.

Report privately via **GitHub Security Advisories** (`Security → Advisories → Report a vulnerability`) or contact the maintainer directly. Please include reproduction steps, affected version, and impact assessment. We aim to acknowledge reports within 48 hours.
