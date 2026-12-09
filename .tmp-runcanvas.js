const fs = require('fs');
const PORT = Number(process.argv[3]);
const url = process.argv[2];
const expr = fs.readFileSync(process.argv[4], 'utf8');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
(async () => {
  const ver = await (await fetch(`http://127.0.0.1:${PORT}/json/version`)).json();
  const ws = new WebSocket(ver.webSocketDebuggerUrl);
  let id = 0; const pending = new Map();
  ws.onmessage = (e) => { const m = JSON.parse(e.data); if (m.id && pending.has(m.id)) { pending.get(m.id)(m); pending.delete(m.id); } };
  await new Promise((r, j) => { ws.onopen = r; ws.onerror = j; });
  const send = (method, params, sessionId) => new Promise((res) => { const mid = ++id; pending.set(mid, res); ws.send(JSON.stringify({ id: mid, method, params: params || {}, sessionId })); });
  const t = await send('Target.createTarget', { url });
  const targetId = t.result.targetId;
  const sid = (await send('Target.attachToTarget', { targetId, flatten: true })).result.sessionId;
  const s = (m, p) => send(m, p, sid);
  await s('Page.enable'); await s('Runtime.enable');
  const ev = async (e) => { const r = await s('Runtime.evaluate', { expression: e, awaitPromise: true, returnByValue: true }); if (r.result && r.result.exceptionDetails) { const d = r.result.exceptionDetails; return { error: (d.exception && d.exception.description) || d.text }; } return r.result && r.result.result ? r.result.result.value : null; };
  await send('Emulation.setDeviceMetricsOverride', { width: 1920, height: 1080, deviceScaleFactor: 1, mobile: false }, sid);
  for (let i = 0; i < 120; i++) { if (await ev('(function(){try{var f=document.querySelector("#game");var d=f.contentDocument;var c=d&&d.querySelector("canvas");return !!(c&&c.width>0)}catch(e){return false}})()')) break; await sleep(500); }
  await sleep(4000);
  const r = await ev(expr);
  console.log(JSON.stringify(r, null, 1));
  await send('Target.closeTarget', { targetId });
  ws.close();
})().catch((e) => { console.error('FAIL', e.message); process.exit(1); });
