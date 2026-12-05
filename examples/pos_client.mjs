#!/usr/bin/env node
/**
 * SITCON 2027 Merch POS — Official Reference Node.js Client (Zero Dependencies, Node 18+)
 *
 * Usage:
 *   POS_URL=https://192.168.1.108:8081 \
 *   POS_API_KEY=sitcon_<64-hex> \
 *   POS_CA_PEM=./SITCON2027_POS_TLS.pem \
 *   node examples/pos_client.mjs health
 */

import crypto from 'node:crypto';
import tls from 'node:tls';
import fs from 'node:fs';
import https from 'node:https';
import { URL } from 'node:url';

export class SitconPosClient {
  constructor({ baseUrl, apiKey, caPemPath, pinnedLeafSha256 = '', timeoutMs = 10000 }) {
    const u = new URL(baseUrl);
    if (u.protocol !== 'https:') throw new Error('正式環境請務必使用 https:// 連線');
    this.hostname = u.hostname;
    this.port = Number(u.port || 443);
    this.apiKey = Buffer.from(apiKey, 'utf8');
    this.ca = fs.readFileSync(caPemPath);
    this.pinnedSha256 = pinnedLeafSha256.replace(/:/g, '').trim().toLowerCase();
    this.timeoutMs = timeoutMs;
  }

  request(method, target, payload = null) {
    return new Promise((resolve, reject) => {
      const m = method.toUpperCase();
      const bodyBuf = payload != null ? Buffer.from(JSON.stringify(payload), 'utf8') : Buffer.alloc(0);
      const ts = String(Math.floor(Date.now() / 1000));
      const nonce = crypto.randomBytes(16).toString('hex');
      const bodySha = crypto.createHash('sha256').update(bodyBuf).digest('hex');
      const canonical = `${m}\n${target}\n${ts}\n${nonce}\n${bodySha}`;
      const sig = crypto.createHmac('sha256', this.apiKey).update(canonical, 'utf8').digest('hex');

      const headers = {
        'X-Timestamp': ts,
        'X-Nonce': nonce,
        'X-Signature': sig,
      };
      if (bodyBuf.length > 0) {
        headers['Content-Type'] = 'application/json; charset=utf-8';
        headers['Content-Length'] = String(bodyBuf.length);
      }

      const req = https.request(
        {
          hostname: this.hostname,
          port: this.port,
          path: target,
          method: m,
          ca: this.ca,
          rejectUnauthorized: true,
          minVersion: 'TLSv1.2',
          timeout: this.timeoutMs,
          checkServerIdentity: (host, cert) => {
            const baseErr = tls.checkServerIdentity(host, cert);
            if (baseErr) return baseErr;
            if (!this.pinnedSha256) return undefined;
            const actual = crypto.createHash('sha256').update(cert.raw).digest('hex').toLowerCase();
            if (
              actual.length !== this.pinnedSha256.length ||
              !crypto.timingSafeEqual(Buffer.from(actual), Buffer.from(this.pinnedSha256))
            ) {
              return new Error(`Leaf cert SHA-256 pin mismatch: got ${actual}`);
            }
            return undefined;
          },
          headers,
        },
        (res) => {
          const chunks = [];
          res.on('data', (c) => chunks.push(c));
          res.on('end', () => {
            const text = Buffer.concat(chunks).toString('utf8');
            try {
              resolve({ status: res.statusCode, data: text ? JSON.parse(text) : {} });
            } catch (e) {
              reject(new Error(`Invalid JSON (HTTP ${res.statusCode}): ${text}`));
            }
          });
        }
      );

      req.on('timeout', () => req.destroy(new Error('Request timeout')));
      req.on('error', reject);
      if (bodyBuf.length > 0) req.write(bodyBuf);
      req.end();
    });
  }
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const { POS_URL, POS_API_KEY, POS_CA_PEM, POS_CERT_SHA256 } = process.env;
  if (!POS_URL || !POS_API_KEY || !POS_CA_PEM) {
    console.error('Usage: POS_URL=https://<ip>:8081 POS_API_KEY=sitcon_... POS_CA_PEM=SITCON2027_POS_TLS.pem node examples/pos_client.mjs [health|inventory|summary|coupons|events <sinceId>]');
    process.exit(2);
  }
  const client = new SitconPosClient({
    baseUrl: POS_URL,
    apiKey: POS_API_KEY,
    caPemPath: POS_CA_PEM,
    pinnedLeafSha256: POS_CERT_SHA256 || '',
  });
  const cmd = process.argv[2] || 'health';
  const map = {
    health: '/api/v1/health',
    inventory: '/api/v1/inventory',
    summary: '/api/v1/summary',
    coupons: '/api/v1/coupons',
    events: `/api/v1/events?sinceId=${Number(process.argv[3] || 0)}&limit=100`,
  };
  if (!map[cmd]) {
    console.error(`Unknown command: ${cmd}`);
    process.exit(2);
  }
  const res = await client.request('GET', map[cmd]);
  console.log(JSON.stringify(res.data, null, 2));
}
