#!/usr/bin/env node
/**
 * 直播推流的浏览器端到端冒烟（无头 Edge + CDP）。
 *
 * 它做的是「用户点击」这件事：打开 /play → 点「直播」→ 选采集方式/平台 → 填密钥 → 开始，
 * 然后读回状态，确认真的进了 `live` 且服务端收到了媒体字节。
 *
 * 依赖：Node 22+（自带 fetch / WebSocket）、Edge 或 Chrome、一个正在跑的 webmc。
 * 不需要真实平台密钥：把密钥填成本地 ffmpeg 收流地址即可（见 README）。
 *
 * 用法：
 *   node scripts/live-smoke/e2e.mjs \
 *     --url 'http://127.0.0.1:8300/play?version=26.3&token=devtoken' \
 *     --key 'rtmp://127.0.0.1:19350/live/testkey' \
 *     [--mode canvas|tab] [--cdp 9333] [--chrome <path>]
 */
import { spawn } from 'node:child_process';
import { existsSync } from 'node:fs';

const args = new Map();
for (let i = 2; i < process.argv.length; i++) {
  const a = process.argv[i];
  if (!a.startsWith('--')) continue;
  const key = a.slice(2);
  const next = process.argv[i + 1];
  if (next === undefined || next.startsWith('--')) {
    args.set(key, true); // 开关型参数，如 --preview
  } else {
    args.set(key, next);
    i++;
  }
}
const pageUrl = args.get('url');
const streamKey = args.get('key');
const mode = args.get('mode') || 'canvas';
const cdpPort = Number(args.get('cdp') || 9333);
const chromePath = args.get("chrome") || defaultChrome();
const holdMs = Number(args.get("hold") || 4) * 1000;
const wantPreview = args.has("preview");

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
    '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  ];
  return candidates.find((p) => existsSync(p)) || 'google-chrome';
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const browser = spawn(chromePath, [
  '--headless=new',
  '--no-sandbox',
  '--no-first-run',
  '--no-default-browser-check',
  '--disable-extensions',
  '--enable-unsafe-swiftshader',
  '--use-angle=swiftshader',
  `--remote-debugging-port=${cdpPort}`,
  `--user-data-dir=${args.get('profile') || '/tmp/orzmc-live-smoke'}`,
  'about:blank',
], { stdio: 'ignore' });

let ws;
try {
  const out = await run();
  console.log(JSON.stringify(out, null, 2));
  process.exitCode = out.ok ? 0 : 1;
} finally {
  try { ws && ws.close(); } catch (e) {}
  browser.kill();
}

async function run() {
  let ver;
  for (let i = 0; i < 80; i++) {
    try {
      ver = await (await fetch(`http://127.0.0.1:${cdpPort}/json/version`)).json();
      if (ver.webSocketDebuggerUrl) break;
    } catch (e) { /* 等浏览器起来 */ }
    await sleep(250);
  }
  if (!ver || !ver.webSocketDebuggerUrl) throw new Error('浏览器 CDP 没起来');

  ws = new WebSocket(ver.webSocketDebuggerUrl);
  let id = 0;
  const pending = new Map();
  ws.onmessage = (e) => {
    const m = JSON.parse(e.data);
    if (m.id && pending.has(m.id)) { pending.get(m.id)(m); pending.delete(m.id); }
  };
  await new Promise((resolve, reject) => { ws.onopen = resolve; ws.onerror = reject; });
  const send = (method, params, sessionId) => new Promise((resolve) => {
    const mid = ++id;
    pending.set(mid, resolve);
    ws.send(JSON.stringify({ id: mid, method, params: params || {}, sessionId }));
  });

  const target = await send('Target.createTarget', { url: pageUrl });
  const targetId = target.result.targetId;
  const sessionId = (await send('Target.attachToTarget', { targetId, flatten: true })).result.sessionId;
  const s = (m, p) => send(m, p, sessionId);
  await s('Page.enable');
  await s('Runtime.enable');
  const evalJs = async (expression) => {
    const r = await s('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true });
    if (r.result && r.result.exceptionDetails) throw new Error(r.result.exceptionDetails.text);
    return r.result && r.result.result ? r.result.result.value : null;
  };

  let ready = false;
  for (let i = 0; i < 40; i++) {
    ready = await evalJs(`(function(){try{var f=document.querySelector('#game');return !!(f&&f.contentDocument&&f.contentDocument.querySelector('canvas'))}catch(e){return false}})()`);
    if (ready) break;
    await sleep(300);
  }
  if (!ready) throw new Error('iframe 里没有 canvas（客户端没加载完？）');

  const started = await evalJs(`(async function () {
    var out = {};
    var click = function (el) { el.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true })); };
    click(document.getElementById('live'));
    await new Promise(function (r) { setTimeout(r, 300); });
    var mode = document.getElementById('live-mode');
    mode.value = ${JSON.stringify(mode)};
    mode.dispatchEvent(new Event('change'));
    var provider = document.getElementById('live-provider');
    provider.value = 'custom';
    provider.dispatchEvent(new Event('change'));
    document.getElementById('live-key').value = ${JSON.stringify(streamKey)};
    click(document.getElementById('live-start'));
    var t0 = Date.now();
    while (Date.now() - t0 < 15000) {
      await new Promise(function (r) { setTimeout(r, 250); });
      var msg = document.getElementById('live-message').textContent;
      if (/失败|错误|不支持|无法|超时/.test(msg)) break;
      var d = window.__webmcLiveDebug && window.__webmcLiveDebug();
      if (d && d.state === 'live') break;
    }
    return { message: document.getElementById('live-message').textContent };
  })()`);

  // 保持推流一段时间（默认 4 秒），便于人工/脚本观察码率与资源占用
  await sleep(holdMs);

  // 可选：打开本地预览（Ctrl+Shift+L），断言面板有真实像素
  let preview = null;
  if (wantPreview) {
    const mods = 10; // Ctrl(2) + Shift(8)
    await s('Input.dispatchKeyEvent', { type: 'keyDown', modifiers: mods, key: 'L', code: 'KeyL', windowsVirtualKeyCode: 76, nativeVirtualKeyCode: 76 });
    await s('Input.dispatchKeyEvent', { type: 'keyUp', modifiers: mods, key: 'L', code: 'KeyL', windowsVirtualKeyCode: 76, nativeVirtualKeyCode: 76 });
    await sleep(3000);
    preview = await evalJs(`(function(){
      var p = document.getElementById('live-preview');
      var c = document.getElementById('live-preview-canvas');
      if (!p || !c) return { error: 'no preview panel' };
      var nonBlank = 0;
      try {
        var d = c.getContext('2d').getImageData(0, 0, c.width, c.height).data;
        for (var i = 0; i < d.length; i += 4 * 97) { if (d[i] > 8 || d[i + 1] > 8 || d[i + 2] > 8) nonBlank++; }
      } catch (e) { return { error: e.message }; }
      return {
        visible: !p.hidden,
        title: document.getElementById('live-preview-title').textContent,
        stats: document.getElementById('live-preview-stats').textContent,
        size: [c.width, c.height],
        nonBlank: nonBlank
      };
    })()`);
  }

  const result = await evalJs(`(function () {
    var out = {};
    out.message = document.getElementById('live-message').textContent;
    out.fabVisible = !document.getElementById('live-fab').hidden;
    out.debug = window.__webmcLiveDebug ? window.__webmcLiveDebug() : null;
    var stop = document.getElementById('live-fab-stop');
    if (stop) stop.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true }));
    return out;
  })()`);

  const live = !!(result && result.debug && result.debug.state === 'live' && result.debug.bytes > 0);
  const previewOk = !wantPreview || !!(preview && preview.visible && preview.nonBlank > 0);
  return { ok: live && previewOk, startedWith: started && started.message, ...result, preview };
}
