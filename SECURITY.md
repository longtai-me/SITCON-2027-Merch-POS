# Security Policy

## Supported Versions

| Version | Supported |
| --- | --- |
| `2.7.x` | :white_check_mark: |
| `< 2.7.0` | :x: |

## Security Architecture Baseline

SITCON 2027 Merch POS is engineered for operation on **untrusted / shared event Wi-Fi**:

- **Transport**: Built-in TLS 1.2 / 1.3 with an ephemeral local Root CA (CA private key discarded immediately after signing) and a strict leaf server certificate (`cA=FALSE`, `digitalSignature` only, `serverAuth`, IP SAN) using a 6-suite AEAD-only whitelist (zero CBC / SHA-1 / RSA key exchange).
- **Key Storage**: Mandatory `AndroidKeyStore` AES-256-GCM wrapping with per-secret GCM AAD isolation (`tls_privkey`, `card_hmac_key`, `ext_api_key`), `allowBackup="false"`, zero plaintext fallback, and fail-closed NFC key handling.
- **Web POS Auth & Recovery**: Physical NB55 NFC approval required for all web/client sessions, PBKDF2-HMAC-SHA256 (100,000 iterations), `__Host-` `HttpOnly; SameSite=Strict; Secure` cookies, `X-Requested-With: fetch` enforcement on all `/api/*`, single-flight anti-TOCTOU lock, and `Semaphore(2)` PBKDF2 throttling. Web host is disabled by default (`web_host_desired = false`); once enabled by an admin, `START_STICKY` auto-recovers the HTTPS listener on process restart while invalidating all in-memory sessions so physical approval remains mandatory.
- **RBAC & Staff Card Invariants**: Strict fail-closed `admin` / `cashier` separation (`403 ROLE_ADMIN_REQUIRED`), atomic last-bound-admin guard across card binding (`validateBindAdminGuard`), CSV staff imports (with full rollback & session revocation), and backup restores.
- **Client Pinning & Badge Privacy**: Android (`org.sitcon.merch.client`) and iOS (`SITCONMerchPOS`) enforce HTTPS-only transport with per-host TLS SHA-256 fingerprint pinning. Attendee 7-byte NTAG UIDs are read-only, stored solely as keyed HMAC hashes (`badge_hash`), with optional game-bridge plaintext UIDs held in-memory for at most 10 minutes and never written to SQLite.
- **External API (`/api/v1/*`)**: Disabled by default, strictly isolated from checkout/orders/staff/backup, mandatory HMAC-SHA256 + ±60s timestamp + 150s nonce replay cache, SQLite v8 atomic `ext_idempotency` inside `checkoutLock`, batch inventory adjust deduplication, and byte-level IPv4/IPv6 CIDR allowlist (rejecting `/0` wildcards).
- **Audit Separation**: Operational financial logs (`audit_log`, 5,000 rows) are physically separated from throttled network security alerts (`security_log`, 1,000 rows).

## Reporting a Vulnerability

Please **do not** disclose security vulnerabilities in public GitHub issues.

Report privately via **GitHub Security Advisories** (`Security → Advisories → Report a vulnerability`) or contact the maintainer directly. Please include reproduction steps, affected version, and impact assessment. We aim to acknowledge reports within 48 hours.
