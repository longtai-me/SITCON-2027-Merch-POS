#!/usr/bin/env node
/**
 * SITCON 2027 Merch POS ⇄ 2027-game 大地遊戲即時橋接器（Zero Dependencies, Node 18+）
 *
 * 運作原理：
 * 1. 以 TLS CA + SHA-256 Pinning + HMAC-SHA256 輪詢 POS 的 `GET /api/v1/events?sinceId=...`
 * 2. 當收到含會眾 7-byte NTAG `badgeUid` 的 `ORDER_CREATED` 事件時（須先於 NB55 開啟「大地遊戲 NTAG 橋接」）：
 *    - 透過 `2027-game` 的 `GET /api/admin/state` 將 `badgeUid` 對應為 `playerId`
 *    - 若設定 `GAME_PACK_AMOUNT > 0`（預設 1）且訂單實付達 `GAME_MIN_TOTAL`（預設 0）：
 *      呼叫 `POST /api/admin/actions` 執行 `remotePacks`（帶入冪等 `deliveryId = "pos-<orderNo>"`）
 *    - 若設定 `GAME_BOOTH_ID`（例：`merch-booth`）：
 *      同步呼叫 `POST /api/admin/actions` 執行 `boothComplete`
 * 3. 將已處理的 `nextSinceId` 寫入本機游標檔（預設 `.game-bridge-cursor.json`），重啟不重複發放。
 *
 * 使用範例：
 *   POS_URL=https://192.168.1.108:8081 \
 *   POS_API_KEY=sitcon_<64-hex> \
 *   POS_CA_PEM=./SITCON2027_POS_TLS.pem \
 *   POS_CERT_SHA256=<64-hex> \
 *   GAME_API_URL=https://game.sitcon.party \
 *   GAME_ADMIN_TOKEN=<admin-token> \
 *   GAME_PACK_AMOUNT=1 \
 *   GAME_MIN_TOTAL=100 \
 *   node examples/game_bridge.mjs [--once] [--dry-run]
 */

import fs from 'node:fs';
import { SitconPosClient } from './pos_client.mjs';

const NTAG_RE = /^[0-9A-F]{14}$/;

export function normalizeNtagUid(raw) {
  const s = String(raw || '').replace(/[\s:-]/g, '').toUpperCase();
  return NTAG_RE.test(s) ? s : '';
}

export function loadCursor(cursorPath) {
  try {
    const j = JSON.parse(fs.readFileSync(cursorPath, 'utf8'));
    return Math.max(0, Number(j.sinceId || 0));
  } catch {
    return 0;
  }
}

export function saveCursor(cursorPath, sinceId) {
  const tmp = `${cursorPath}.tmp`;
  fs.writeFileSync(tmp, JSON.stringify({ sinceId: Number(sinceId), updatedAt: new Date().toISOString() }, null, 2));
  fs.renameSync(tmp, cursorPath);
}

export class GameAdminClient {
  constructor({ baseUrl, adminToken, cookie = '', allowInsecureHttp = false }) {
    const clean = String(baseUrl || '').replace(/\/+$/, '');
    if (!allowInsecureHttp && !clean.startsWith('https://')) {
      throw new Error('GAME_API_URL 必須使用 https://（僅本機開發測試可設 GAME_ALLOW_INSECURE_HTTP=1）');
    }
    this.baseUrl = clean;
    this.adminToken = adminToken || '';
    this.cookie = cookie || '';
    this.uidToPlayer = new Map();
  }

  _headers(hasBody = false) {
    const h = { Accept: 'application/json' };
    if (hasBody) h['Content-Type'] = 'application/json; charset=utf-8';
    if (this.adminToken) h['Authorization'] = `Bearer ${this.adminToken}`;
    if (this.cookie) h['Cookie'] = this.cookie;
    return h;
  }

  async refreshPlayers() {
    const res = await fetch(`${this.baseUrl}/api/admin/state`, {
      method: 'GET',
      headers: this._headers(false),
      signal: AbortSignal.timeout(10000),
    });
    if (!res.ok) throw new Error(`2027-game GET /api/admin/state failed: HTTP ${res.status}`);
    const data = await res.json();
    const players = Array.isArray(data?.players)
      ? data.players
      : Array.isArray(data?.state?.players)
        ? data.state.players
        : [];
    const next = new Map();
    for (const p of players) {
      const uid = normalizeNtagUid(p?.badgeUid || p?.uid || p?.nfcUid || '');
      const pid = p?.id || p?.playerId || '';
      if (uid && pid) next.set(uid, { playerId: String(pid), name: String(p?.name || p?.nickname || pid) });
    }
    this.uidToPlayer = next;
    return next.size;
  }

  async resolvePlayerByUid(rawUid) {
    const uid = normalizeNtagUid(rawUid);
    if (!uid) return null;
    if (this.uidToPlayer.has(uid)) return this.uidToPlayer.get(uid);
    await this.refreshPlayers();
    return this.uidToPlayer.get(uid) || null;
  }

  async adminAction(action, args) {
    const res = await fetch(`${this.baseUrl}/api/admin/actions`, {
      method: 'POST',
      headers: this._headers(true),
      body: JSON.stringify({ action, args }),
      signal: AbortSignal.timeout(10000),
    });
    const text = await res.text();
    let body = {};
    try { body = text ? JSON.parse(text) : {}; } catch { body = { raw: text }; }
    return { status: res.status, ok: res.ok, body };
  }
}

async function processOrderEvent(ev, game, cfg) {
  const p = ev?.payload || {};
  const orderNo = String(p.orderNo || `ev-${ev.id}`);
  const deliveryId = String(p.deliveryId || `pos-${orderNo}`);
  const total = Number(p.total || 0);
  const badgeUid = normalizeNtagUid(p.badgeUid || '');

  if (!badgeUid) {
    if (p.hasBadge) {
      console.warn(`[bridge] 訂單 ${orderNo} 有感應名牌，但未附明文 badgeUid（請於 NB55 開啟「大地遊戲 NTAG 橋接」）`);
    }
    return;
  }
  if (total < cfg.minTotal) {
    console.log(`[bridge] 訂單 ${orderNo} 金額 $${total} 未達門檻 $${cfg.minTotal}，略過發放`);
    return;
  }

  const player = await game.resolvePlayerByUid(badgeUid);
  if (!player) {
    console.warn(`[bridge] 訂單 ${orderNo} 名牌 ****${badgeUid.slice(-4)} 在 2027-game 查無玩家，略過`);
    return;
  }

  if (cfg.packAmount > 0) {
    const args = {
      playerId: player.playerId,
      deliveryId,
      amount: cfg.packAmount,
      reason: `SITCON 紀念品攤位消費（${orderNo}）`,
    };
    if (cfg.dryRun) {
      console.log(`[dry-run] remotePacks ->`, JSON.stringify(args));
    } else {
      const r = await game.adminAction('remotePacks', args);
      if (r.ok) {
        console.log(`[bridge] ✓ 已發放 ${cfg.packAmount} 包卡包給 ${player.name}（${orderNo} / ${deliveryId}）`);
      } else if (r.status === 409) {
        console.log(`[bridge] ↺ ${deliveryId} 已處理過（2027-game 回報重複交付，略過）`);
      } else {
        throw new Error(`remotePacks 失敗 HTTP ${r.status}: ${JSON.stringify(r.body)}`);
      }
    }
  }

  if (cfg.boothId) {
    const args = { playerId: player.playerId, boothId: cfg.boothId };
    if (cfg.dryRun) {
      console.log(`[dry-run] boothComplete ->`, JSON.stringify(args));
    } else {
      const r = await game.adminAction('boothComplete', args);
      if (r.ok || r.status === 409) {
        console.log(`[bridge] ✓ 已標記攤位完成 ${cfg.boothId} -> ${player.name}（${orderNo}）`);
      } else {
        throw new Error(`boothComplete 失敗 HTTP ${r.status}: ${JSON.stringify(r.body)}`);
      }
    }
  }
}

async function run() {
  const args = new Set(process.argv.slice(2));
  const once = args.has('--once');
  const dryRun = args.has('--dry-run');

  const {
    POS_URL,
    POS_API_KEY,
    POS_CA_PEM,
    POS_CERT_SHA256 = '',
    GAME_API_URL,
    GAME_ADMIN_TOKEN = '',
    GAME_ADMIN_COOKIE = '',
    GAME_PACK_AMOUNT = '1',
    GAME_MIN_TOTAL = '0',
    GAME_BOOTH_ID = '',
    POLL_INTERVAL_MS = '3000',
    CURSOR_FILE = '.game-bridge-cursor.json',
  } = process.env;

  if (!POS_URL || !POS_API_KEY || !POS_CA_PEM || !GAME_API_URL) {
    console.error(
      'Usage: POS_URL=https://<ip>:8081 POS_API_KEY=sitcon_... POS_CA_PEM=./SITCON2027_POS_TLS.pem GAME_API_URL=https://<game-host> [GAME_ADMIN_TOKEN=...] node examples/game_bridge.mjs [--once] [--dry-run]'
    );
    process.exit(2);
  }

  const pos = new SitconPosClient({
    baseUrl: POS_URL,
    apiKey: POS_API_KEY,
    caPemPath: POS_CA_PEM,
    pinnedLeafSha256: POS_CERT_SHA256,
  });
  const game = new GameAdminClient({
    baseUrl: GAME_API_URL,
    adminToken: GAME_ADMIN_TOKEN,
    cookie: GAME_ADMIN_COOKIE,
    allowInsecureHttp: process.env.GAME_ALLOW_INSECURE_HTTP === '1',
  });
  const cfg = {
    packAmount: Math.max(0, Number(GAME_PACK_AMOUNT) || 0),
    minTotal: Math.max(0, Number(GAME_MIN_TOTAL) || 0),
    boothId: GAME_BOOTH_ID.trim(),
    pollMs: Math.max(1000, Number(POLL_INTERVAL_MS) || 3000),
    dryRun,
  };

  let sinceId = loadCursor(CURSOR_FILE);
  console.log(`[bridge] 啟動 SITCON 2027 POS ⇄ 大地遊戲橋接器（sinceId=${sinceId}, dryRun=${dryRun}）`);

  const tick = async () => {
    const res = await pos.request('GET', `/api/v1/events?sinceId=${sinceId}&limit=100`);
    if (res.status !== 200 || !res.data?.ok) {
      throw new Error(`POS /api/v1/events HTTP ${res.status}: ${JSON.stringify(res.data)}`);
    }
    const events = Array.isArray(res.data.events) ? res.data.events : [];
    for (const ev of events) {
      if (ev.type === 'ORDER_CREATED') {
        await processOrderEvent(ev, game, cfg);
      }
      if (Number(ev.id) > sinceId) {
        sinceId = Number(ev.id);
        if (!dryRun) saveCursor(CURSOR_FILE, sinceId);
      }
    }
    const nextSince = Number(res.data.nextSinceId || sinceId);
    if (nextSince > sinceId) {
      sinceId = nextSince;
      if (!dryRun) saveCursor(CURSOR_FILE, sinceId);
    }
  };

  if (once) {
    await tick();
    return;
  }

  while (true) {
    try {
      await tick();
    } catch (e) {
      console.error(`[bridge] 輪詢異常（將於 ${cfg.pollMs}ms 後重試）：`, e.message);
    }
    await new Promise((r) => setTimeout(r, cfg.pollMs));
  }
}

if (import.meta.url === `file://${process.argv[1]}`) {
  run().catch((e) => {
    console.error('[bridge] Fatal:', e);
    process.exit(1);
  });
}
