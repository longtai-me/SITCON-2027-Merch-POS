#!/usr/bin/env python3
"""
SITCON 2027 Merch POS — Official Reference Python Client (Zero Third-Party Dependencies)
Supports:
- Strict HTTPS verification using exported NB55 Root CA (.pem) + optional leaf SHA-256 pinning
- Mandatory HMAC-SHA256 request signing with X-Timestamp + X-Nonce anti-replay
- Inventory queries/adjustments, Coupon management, Sales Summary, and incremental Event polling

Usage:
    export POS_URL="https://192.168.1.108:8081"
    export POS_API_KEY="sitcon_<64-hex>"
    export POS_CA_PEM="./SITCON2027_POS_TLS.pem"
    python3 examples/pos_client.py health
    python3 examples/pos_client.py inventory
    python3 examples/pos_client.py summary
    python3 examples/pos_client.py coupons
    python3 examples/pos_client.py events 0
"""

from __future__ import annotations

import hashlib
import hmac
import http.client
import json
import os
import secrets
import ssl
import sys
import time
import urllib.parse
from typing import Any, Optional


class SitconPosClient:
    def __init__(
        self,
        base_url: str,
        api_key: str,
        ca_pem_path: str,
        pinned_leaf_sha256: str = "",
        timeout: float = 10.0,
    ) -> None:
        parsed = urllib.parse.urlparse(base_url.rstrip("/"))
        if parsed.scheme != "https":
            raise ValueError("正式環境請務必使用 https:// 連線")
        if not parsed.hostname:
            raise ValueError(f"無效的 POS URL: {base_url}")
        self.host = parsed.hostname
        self.port = parsed.port or 443
        self.api_key = api_key.encode("utf-8")
        self.pinned_sha256 = pinned_leaf_sha256.replace(":", "").strip().lower()
        self.timeout = timeout

        self.ssl_ctx = ssl.create_default_context(cafile=ca_pem_path)
        self.ssl_ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        self.ssl_ctx.check_hostname = True
        self.ssl_ctx.verify_mode = ssl.CERT_REQUIRED

    def request(self, method: str, target: str, payload: Optional[dict[str, Any]] = None) -> tuple[int, dict[str, Any]]:
        method_up = method.upper()
        body_bytes = b""
        headers: dict[str, str] = {}
        if payload is not None:
            body_bytes = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"

        ts = str(int(time.time()))
        nonce = secrets.token_hex(16)
        body_sha = hashlib.sha256(body_bytes).hexdigest()
        canonical = f"{method_up}\n{target}\n{ts}\n{nonce}\n{body_sha}"
        sig = hmac.new(self.api_key, canonical.encode("utf-8"), hashlib.sha256).hexdigest()

        headers["X-Timestamp"] = ts
        headers["X-Nonce"] = nonce
        headers["X-Signature"] = sig

        conn = http.client.HTTPSConnection(self.host, self.port, timeout=self.timeout, context=self.ssl_ctx)
        try:
            conn.connect()
            if self.pinned_sha256:
                peer_der = conn.sock.getpeercert(binary_form=True)
                actual_fp = hashlib.sha256(peer_der).hexdigest().lower()
                if not hmac.compare_digest(actual_fp, self.pinned_sha256):
                    raise ssl.SSLError(f"Leaf cert SHA-256 pin mismatch: got {actual_fp}")
            conn.request(method_up, target, body=body_bytes if body_bytes else None, headers=headers)
            resp = conn.getresponse()
            raw = resp.read().decode("utf-8", errors="replace")
            return resp.status, json.loads(raw) if raw else {}
        finally:
            conn.close()

    def health(self) -> dict[str, Any]:
        _, data = self.request("GET", "/api/v1/health")
        return data

    def summary(self) -> dict[str, Any]:
        _, data = self.request("GET", "/api/v1/summary")
        return data

    def list_inventory(self) -> dict[str, Any]:
        _, data = self.request("GET", "/api/v1/inventory")
        return data

    def get_item(self, name: str, cat: str = "") -> dict[str, Any]:
        qs = urllib.parse.urlencode({k: v for k, v in (("name", name), ("cat", cat)) if v})
        _, data = self.request("GET", f"/api/v1/inventory/item?{qs}")
        return data

    def adjust_inventory(self, adjustments: list[dict[str, Any]], reason: str = "") -> dict[str, Any]:
        _, data = self.request("POST", "/api/v1/inventory/adjust", {"reason": reason, "adjustments": adjustments})
        return data

    def list_coupons(self) -> dict[str, Any]:
        _, data = self.request("GET", "/api/v1/coupons")
        return data

    def upsert_coupons(self, coupons: list[dict[str, Any]]) -> dict[str, Any]:
        _, data = self.request("POST", "/api/v1/coupons", {"coupons": coupons})
        return data

    def delete_coupon(self, code: str) -> dict[str, Any]:
        _, data = self.request("DELETE", f"/api/v1/coupons/{urllib.parse.quote(code, safe='')}")
        return data

    def poll_events(self, since_id: int = 0, limit: int = 100) -> dict[str, Any]:
        _, data = self.request("GET", f"/api/v1/events?sinceId={since_id}&limit={limit}")
        return data


if __name__ == "__main__":
    url = os.environ.get("POS_URL", "")
    key = os.environ.get("POS_API_KEY", "")
    ca = os.environ.get("POS_CA_PEM", "")
    pin = os.environ.get("POS_CERT_SHA256", "")
    if not (url and key and ca):
        print("Usage: POS_URL=https://<ip>:8081 POS_API_KEY=sitcon_... POS_CA_PEM=SITCON2027_POS_TLS.pem python3 examples/pos_client.py [health|inventory|summary|coupons|events <sinceId>]")
        sys.exit(2)

    client = SitconPosClient(url, key, ca, pinned_leaf_sha256=pin)
    cmd = sys.argv[1] if len(sys.argv) > 1 else "health"
    if cmd == "health":
        out = client.health()
    elif cmd == "inventory":
        out = client.list_inventory()
    elif cmd == "summary":
        out = client.summary()
    elif cmd == "coupons":
        out = client.list_coupons()
    elif cmd == "events":
        since = int(sys.argv[2]) if len(sys.argv) > 2 else 0
        out = client.poll_events(since)
    else:
        print(f"Unknown command: {cmd}", file=sys.stderr)
        sys.exit(2)
    print(json.dumps(out, ensure_ascii=False, indent=2))
