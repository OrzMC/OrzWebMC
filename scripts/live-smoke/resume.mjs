#!/usr/bin/env node
/**
 * 「断线自愈」冒烟：推流中把服务端会话从外面掐掉，验证前端**自动重连**并且不重新采集。
 *
 * 场景对应 7×24：
 *   - WS 断开（网络抖动、服务端重启、平台被掐）不应该结束直播；
 *   - 重连必须复用已有的采集轨道（否则浏览器会再弹一次「共享」框，无人值守就卡死）。
 *
 * 做法：
 *   1. 打开 /play，按正常流程开播（复用 e2e.mjs 的点击序列）；
 *   2. 用运维接口 DELETE /live/api/sessions/{id} 强制停掉当前会话（= 服务端把 WS 掐了）；
 *   3. 等几秒，检查：是否自动建了新会话、`live.state` 是否回到 live、消息里是否出现「自动重连」。
 *
 * 用法：
 *   node scripts/live-smoke/resume.mjs \
 *     --url 'http://127.0.0.1:8300/play?version=26.3&token=devtoken' \
 *     --key 'rtmp://127.0.0.1:19350/live/testkey' \
 *     --token devtoken [--cdp 9333] [--wait 12]
 */
import { spawn } from 'node:child_process';
import { existsSync } from 'node:fs';

const args = new Map();
for (let i = 2; i < process.argv.length; i++) {
  const a = process.argv[i];
  if (!a.startsWith('--')) continue;
  const key = a.slice(2);
  const next = process.argv[i + 1];
  if (next === undefined || next.startsWith('--')) args.set(key, true);
  else { args.set(key, next); i++; }
}

const pageUrl = args.get('url');
const streamKey = args.get('key');
const token = args.get('token') || new URL(pageUrl || 'http://x').searchParams.get('token') || '';
const cdpPort = Number(args.get('cdp') || 9333);
const waitSec = Number(args.get('wait') || 12);
const chromePath = args.get('chrome') || defaultChrome();

if (!pageUrl || !streamKey) {
  console.error('缺少 --url / --key，见文件头注释');
  process.exit(2);
}

function defaultChrome() {
  const candidates = [
    'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',
    'C:/Program Files/Microsoft/Edge/Application/msedge.exe',
    'C:/Program Files/Google/Chrome/Application/chrome.exe',
    '/usr/bin/google-chrome',
    '/usr/bin/chromium',
  ];
  return candidates.find((p) => existsSync(p)) || 'google-chrome';
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const origin = new URL(pageUrl).origin;
const api = (path, init) => fetch(origin + path, {
  ...init,
  headers: { 'X-Live-Token': token, 'Content-Type': 'application/json', ...(init && init.headers) },
});

const browser = spawn(chromePath, [
  '--headless=new', '--no-sandbox', '--no-first-run', '--no-default-browser-check',
  '--disable-extensions', '--enable-unsafe-swiftshader', '--use-angle=swiftshader',
  `--remote-debugging-port=${cdpPort}`,
  `--user-data-dir=${args.get('profile') || '/tmp/orzmc-live-resume'}`,
  'about:blank',
], { stdio: 'ignore' });

let ws;
try {
  const out = await run();
  console.log(JSON.stringify(out, null, 2));
  process.exitCode = out.ok ? 0 : 1;
} catch (e) {
  console.error('FAIL', e && e.message);
  process.exitCode = 1;
} finally {
  try { ws && ws.close(); } catch (e) { /* ignore */ }
  browser.kill();
}

async function run() {
  // --- CDP 连接 ---
  let ver = null;
  for (let i = 0; i < 60 && !ver; i++) {
    await sleep(250);
    try { ver = await (await fetch(`http://127.0.0.1:${cdpPort}/json/version`)).json(); } catch (e) { /* not up yet */ }
  }
  if (!ver) throw new Error('CDP 连不上（浏览器没起来？）');

  ws = new WebSocket(ver.webSocketDebuggerUrl);
  let seq = 0;
  const pending = new Map();
  ws.onmessage = (e) => {
    const m = JSON.parse(e.data);
    if (m.id && pending.has(m.id)) { pending.get(m.id)(m); pending.delete(m.id); }
  };
  await new Promise((res, rej) => { ws.onopen = res; ws.onerror = rej; });
  const send = (method, params, sessionId) => new Promise((res) => {
    const id = ++seq;
    pending.set(id, res);
    ws.send(JSON.stringify({ id, method, params: params || {}, sessionId }));
  });

  const target = await send('Target.createTarget', { url: pageUrl });
  const targetId = target.result.targetId;
  const sessionId = (await send('Target.attachToTarget', { targetId, flatten: true })).result.sessionId;
  const s = (m, p) => send(m, p, sessionId);
  await s('Page.enable');
  await s('Runtime.enable');
  await sleep(4000); // 等客户端加载

  const evalJs = async (expression) => {
    const r = await s('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true });
    if (r.result && r.result.exceptionDetails) {
      throw new Error((r.result.exceptionDetails.exception || {}).description || r.result.exceptionDetails.text);
    }
    return r.result && r.result.result ? r.result.result.value : null;
  };

  // --- 1. 正常开播 ---
  const started = await evalJs(`(async function () {
    var click = function (el) { el.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true })); };
    click(document.getElementById('live'));
    await new Promise(function (r) { setTimeout(r, 300); });
    document.getElementById('live-audio').checked = false;
    document.getElementById('live-audio').dispatchEvent(new Event('change'));
    var provider = document.getElementById('live-provider');
    provider.value = 'custom';
    provider.dispatchEvent(new Event('change'));
    document.getElementById('live-key').value = ${JSON.stringify(streamKey)};
    click(document.getElementById('live-start'));
    var t0 = Date.now();
    while (Date.now() - t0 < 15000) {
      await new Promise(function (r) { setTimeout(r, 250); });
      var d = window.__webmcLiveDebug && window.__webmcLiveDebug();
      if (d && d.state === 'live') break;
    }
    var d = window.__webmcLiveDebug && window.__webmcLiveDebug();
    return { state: d && d.state, bytes: d && d.bytes };
  })()`);

  await sleep(3000);
  const before = await evalJs(`(function () { var d = window.__webmcLiveDebug && window.__webmcLiveDebug(); return { state: d && d.state, bytes: d && d.bytes }; })()`);
  if (!before || before.state !== 'live') {
    return { ok: false, stage: 'start', started, before };
  }

  // --- 2. 从外面把会话掐掉（等价于服务端/网络单方面断开）---
  const listRes = await api('/live/api/sessions');
  const list = await listRes.json();
  const sessions = Array.isArray(list) ? list : (list.sessions || []);
  const current = sessions.find((x) => x.state === 'live' || x.state === 'connecting') || sessions[0];
  if (!current) return { ok: false, stage: 'list', list };
  await api(`/live/api/sessions/${current.id}`, { method: 'DELETE' });

  // --- 3. 等自动重连 ---
  const deadline = Date.now() + waitSec * 1000;
  let after = null;
  let message = '';
  while (Date.now() < deadline) {
    await sleep(500);
    const probe = await evalJs(`(function () {
      var d = window.__webmcLiveDebug && window.__webmcLiveDebug();
      return { state: d && d.state, bytes: d && d.bytes, message: document.getElementById('live-message').textContent };
    })()`);
    message = probe.message || '';
    if (probe.state === 'live' && probe.bytes > 0) { after = probe; break; }
    after = probe;
  }

  const afterList = await (await api('/live/api/sessions')).json();
  const afterSessions = Array.isArray(afterList) ? afterList : (afterList.sessions || []);
  const newId = afterSessions.map((x) => x.id).find((id) => id !== current.id);

  return {
    ok: !!(after && after.state === 'live' && newId),
    killedSession: current.id,
    newSession: newId || null,
    before,
    after,
    message,
    autoReconnect: /自动重连|重连/.test(message) || !!newId,
  };
}
