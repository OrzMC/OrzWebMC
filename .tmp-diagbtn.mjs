import fs from 'fs';

// ---------------- HTML：诊断按钮（悬浮条 + 弹窗底部） ----------------
const H = 'live/src/main/resources/orzmc/webmc/live/live-dialog.html';
let h = fs.readFileSync(H, 'utf8');

h = h.replace(
  `    <footer class="live-foot">
      <button type="button" id="live-cancel" class="bar-button">取消</button>`,
  `    <footer class="live-foot">
      <button type="button" id="live-diag-open" class="bar-button live-grow-left">诊断</button>
      <button type="button" id="live-cancel" class="bar-button">取消</button>`
);
h = h.replace(
  `  <button type="button" id="live-fab-action" hidden>全屏</button>`,
  `  <button type="button" id="live-fab-diag" title="打开诊断信息（也可按 Ctrl+Alt+D）">诊断</button>
  <button type="button" id="live-fab-action" hidden>全屏</button>`
);
fs.writeFileSync(H, h);

// ---------------- CSS：footer 布局 ----------------
const C = 'live/src/main/resources/orzmc/webmc/live/live.css';
let c = fs.readFileSync(C, 'utf8');
c += `
.live-foot .live-grow-left{margin-right:auto}
`;
fs.writeFileSync(C, c);

// ---------------- JS ----------------
const F = 'live/src/main/resources/orzmc/webmc/live/live.js';
let s = fs.readFileSync(F, 'utf8');
function rep(a, b) {
  if (!s.includes(a)) throw new Error('miss: ' + JSON.stringify(a.slice(0, 90)));
  s = s.replace(a, b);
}

// 1) 计数：进帧 / 出帧 / 丢弃 / 编码队列
rep(`    function encodeFrame(source, timestamp) {
      if (live !== state) { source.close(); return; }`,
`    function encodeFrame(source, timestamp) {
      state.framesIn = (state.framesIn || 0) + 1;
      if (live !== state) { source.close(); return; }`);

// 2) 诊断面板内容加量（视频链路的关键计数）
rep(`    lines.push(diagPad('实编码', 10) + '—（未开播）');`,
`    lines.push(diagPad('实编码', 10) + '—（未开播）');
    }
    if (live) {
      var enc = live.videoEncoder;
      lines.push(diagPad('视频链路', 10) + '入帧 ' + (live.framesIn || 0)
        + ' · 出片 ' + (live.videoOutputs || 0)
        + ' · 丢帧 ' + (live.dropped || 0)
        + ' · 编码队列 ' + (enc && enc.encodeQueueSize != null ? enc.encodeQueueSize : '?'));
      lines.push(diagPad('上行', 10) + '已发 ' + Math.round((live.bytes || 0) / 1024) + ' KB'
        + ' · 待发 ' + Math.round((live.pendingBytes || 0) / 1024) + ' KB'
        + ' · WS 缓冲 ' + (live.ws ? Math.round(live.ws.bufferedAmount / 1024) : '?') + ' KB'
        + ' · 状态 ' + (live.ws ? live.ws.readyState : '?'));
      lines.push(diagPad('码率', 10) + '目标 ' + (live.bitrateUsed || 0) + ' kbps'
        + (live.auto ? '（区间 ' + live.auto.minKbps + '–' + live.auto.maxKbps + '）' : ''));
    }`);

// 3) 打开诊断：悬浮条按钮 + 弹窗按钮（快捷键可能被浏览器/客户端吃掉）
rep(`  if (diagClose) diagClose.addEventListener('click', function () { diagPanel.hidden = true; });`,
`  if (diagClose) diagClose.addEventListener('click', function () { diagPanel.hidden = true; });
  ['live-fab-diag', 'live-diag-open'].forEach(function (id) {
    var b = document.getElementById(id);
    if (b) b.addEventListener('click', function () { toggleDiag(); focusGame(); });
  });`);

fs.writeFileSync(F, s);
console.log('ok');
