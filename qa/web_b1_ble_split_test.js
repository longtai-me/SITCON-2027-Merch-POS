// 網頁 BLE 直連：splitEscPosSegments 必須在 GS v 0 點陣帶邊界切段（DLE EOT 不可插進影像資料）。
'use strict';
const fs = require('fs');
const html = fs.readFileSync(process.argv[2], 'utf8');
const m = html.match(/function splitEscPosSegments\(b\) \{[\s\S]*?\n  \}\n/);
if (!m) throw new Error('splitEscPosSegments not found');
const split = new Function(m[0] + '; return splitEscPosSegments;')();
function job(bands) {
  const parts = [[0x1B, 0x40, 0x1B, 0x61, 0x01]];
  for (const h of bands) {
    const hdr = [0x1D, 0x76, 0x30, 0x00, 48, 0, h & 0xFF, h >> 8];
    const img = new Array(48 * h).fill(0x55); // 0x55 / 0x1D 等值出現在影像裡也不能被誤判
    img[0] = 0x1D; img[1] = 0x76; img[2] = 0x30;
    parts.push(hdr.concat(img));
  }
  parts.push([0x1B, 0x64, 0x04, 0x1D, 0x56, 0x42, 0x00]);
  return Uint8Array.from([].concat(...parts));
}
const bands = [24, 24, 24, 7];
const b = job(bands);
const segs = split(b);
if (segs.length !== bands.length + 1) throw new Error('segment count ' + segs.length);
let total = 0;
segs.forEach((s, i) => {
  total += s.length;
  if (i < bands.length) {
    const want = (i === 0 ? 5 : 0) + 8 + 48 * bands[i];
    if (s.length !== want) throw new Error(`segment ${i} length ${s.length} != ${want}`);
  }
});
if (total !== b.length) throw new Error('segments lost bytes');
// ESC J 走紙（n 可能等於 0x1D）必須留在兩帶之間，不可被切進影像或吃掉下一帶的開頭
{
  const band = (h) => [0x1D, 0x76, 0x30, 0x00, 48, 0, h, 0].concat(new Array(48 * h).fill(0x0F));
  const j = Uint8Array.from([0x1B, 0x40, 0x1B, 0x61, 0x01].concat(band(24), [0x1B, 0x4A, 0x1D], band(5), [0x1B, 0x64, 0x04, 0x1D, 0x56, 0x42, 0x00]));
  const sg = split(j);
  if (sg.length !== 3 || sg[1][0] !== 0x1B || sg[1][1] !== 0x4A || sg[1][2] !== 0x1D || sg[1][3] !== 0x1D || sg[1].length !== 3 + 8 + 48 * 5)
    throw new Error('ESC J must stay at the start of the next segment');
}
if (split(Uint8Array.from([0x1B, 0x42, 1, 1])).length !== 1) throw new Error('non-raster job must be one segment');
// GS ( Z 壓縮點陣（新版 receipt 韌體）：長度取自 pL pH；內容裡出現 GS v 0 / GS ( Z 字樣也不可再切
{
  const zb = (n) => { const d = new Array(n).fill(0x11); d[0] = 0x1D; d[1] = 0x76; d[2] = 0x30; d[3] = 0x1D; d[4] = 0x28; d[5] = 0x5A;
    return [0x1D, 0x28, 0x5A, n & 0xFF, n >> 8].concat(d); };
  const j = Uint8Array.from([0x1B, 0x40, 0x1B, 0x61, 0x01].concat(zb(300), [0x1B, 0x4A, 0x10], zb(7), [0x1B, 0x64, 0x04, 0x1D, 0x56, 0x42, 0x00]));
  const sg = split(j);
  if (sg.length !== 3 || sg[0].length !== 5 + 5 + 300 || sg[1].length !== 3 + 5 + 7 || sg[2].length !== 7)
    throw new Error('GS ( Z segments ' + sg.map((x) => x.length).join(','));
}
console.log('WEB_B1_BLE_SPLIT=PASS');
