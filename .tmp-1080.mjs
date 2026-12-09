import fs from 'fs';
const F = 'live/src/main/resources/orzmc/webmc/live/live.js';
let s = fs.readFileSync(F, 'utf8');
const before = s.split('\n').length;
function rep(a, b) {
  if (!s.includes(a)) throw new Error('miss: ' + JSON.stringify(a.slice(0, 90)));
  s = s.replace(a, b);
}
function cut(startMark, endMark, keep) {
  const a = s.indexOf(startMark);
  if (a < 0) throw new Error('cut start missing: ' + startMark.slice(0, 50));
  const b = s.indexOf(endMark, a);
  if (b < 0) throw new Error('cut end missing: ' + endMark.slice(0, 50));
  s = s.slice(0, a) + (keep || '') + s.slice(b);
}

// 1) 档位：固定 1080p（平台上限允许时），不再按源尺寸选 480/720
rep(`  function autoProfile(srcW, srcH, p) {
    var tiers = [2160, 1440, 1080, 720, 480];
    var cap = Math.min(p.maxHeight, 1080);
    var h = Math.min(srcH || 720, cap);
    // 就近往上贴一档：1080p 屏幕的浏览器视口通常只有 1000~1040px（含标签栏/任务栏），
    // 严格向下取档就会永远停在 720p。源尺寸达到上一档的 80% 就按上一档推（放大 ≤20%，肉眼无感）。
    var next = 0;
    for (var i = 0; i < tiers.length; i++) {
      if (tiers[i] > h && tiers[i] <= cap) next = tiers[i];
    }
    if (next && h / next >= 0.8) h = next;
    var tier = 480;
    for (var i = 0; i < tiers.length; i++) {
      if (tiers[i] <= h) { tier = tiers[i]; break; }
    }
    var w = Math.round((srcW || 1280) * tier / (srcH || 720) / 2) * 2;
    if (w > 1920) w = 1920;
    var fps = 30;
    var range = recommendedRange(p, tier, fps);
    var target = recommendedBitrate(tier, fps, p.maxBitrateKbps);
    var bitrate = Math.max(range[0], Math.min(target, range[1]));
    return { width: Math.max(2, w), height: tier, fps: fps, bitrateKbps: bitrate, minKbps: range[0], maxKbps: range[1] };
  }`,
`  /**
   * 档位固定 1080p（主流平台都按 1080p 出画质档位）：
   * - 源比 1080 小（窗口模式/小屏）时按比例放大到 1080p，细节不会增加，但平台能给到 1080 档；
   * - 源比 1080 大时按比例缩小，宽度封顶 1920；
   * - 唯一例外：浏览器没有 1080p 硬件编码器时，beginPush() 会退回 720p 保证不卡（软编 1080p 跟不上）。
   */
  function autoProfile(srcW, srcH, p) {
    var tier = Math.min(p.maxHeight, 1080);
    var sw = srcW || 1280;
    var sh = srcH || 720;
    var w = Math.round(sw * tier / sh / 2) * 2;
    if (w > 1920) w = 1920;
    if (w < 2) w = 2;
    var fps = 30;
    var range = recommendedRange(p, tier, fps);
    var target = recommendedBitrate(tier, fps, p.maxBitrateKbps);
    var bitrate = Math.max(range[0], Math.min(target, range[1]));
    return { width: w, height: tier, fps: fps, bitrateKbps: bitrate, minKbps: range[0], maxKbps: range[1] };
  }`);

// 2) 摘要文案：说明「源 → 输出」
rep(`    autoSummary.textContent = profile.height + 'p · ' + profile.fps + 'fps · '
      + (profile.bitrateKbps / 1000).toFixed(1) + ' Mbps · 画面 ' + src
      + (offRatio ? '（比例 ' + aspect.toFixed(2) + ':1）' : '');
    var tip = '按当前画面尺寸与平台建议自动选择';
    if (size && profile.height < cap) {
      tip += '；按源推 ' + profile.height + 'p 最清晰。点工具栏「全屏」让画面变大，会自动升到 ' + cap + 'p';
    }`,
`    var upscaled = !!size && srcH < profile.height - 8;
    autoSummary.textContent = profile.height + 'p · ' + profile.fps + 'fps · '
      + (profile.bitrateKbps / 1000).toFixed(1) + ' Mbps · 画面 ' + src
      + (upscaled ? ' → ' + profile.height + 'p' : '')
      + (offRatio ? '（比例 ' + aspect.toFixed(2) + ':1）' : '');
    var tip = '固定按 1080p（平台主流规格）推送';
    if (upscaled) {
      tip += '；当前画面只有 ' + src + '，会等比放大到 ' + profile.height + 'p，细节不会增加。'
        + '想更清晰就点工具栏「全屏」或按 F11 让游戏画面铺满屏幕';
    }`);

// 3) 删掉「待重开」机制：固定 1080p 后没有升档需求（源变大只是画面变清楚，编码参数不用变）
cut(`    /**
     * 整场分辨率固定：中途换分辨率 = 换 SPS/PPS + 关键帧，YouTube/B 站的转码链路会直接花屏。
     * 源变大（例如刚进全屏）时只挂一个「待重开」标记，悬浮条给出「用 1080p 重开」按钮。
     */
    function maybeReconfigure(srcW, srcH) {`, '    /**\n     * 码率自适应', '');
cut(`    function pollSourceSize() {`, `    function adaptBitrate() {`, '');
rep(`    function tick() {
      try { pollSourceSize(); } catch (e) { }
      adaptBitrate();
    }`,
`    function tick() {
      adaptBitrate();
    }`);

// 4) 悬浮条：只剩「全屏」与「停止」
rep(`      if (fabAction) {
        var needFull = !document.fullscreenElement;
        fabAction.hidden = !needFull && !live.tierChangePending;
        fabAction.textContent = needFull ? '全屏' : ('用 ' + live.tierChangePending.height + 'p 重开');
      }`,
`      if (fabAction) {
        fabAction.hidden = !!document.fullscreenElement;
        fabAction.textContent = '全屏';
      }`);

rep(`    if (fabAction) {
    fabAction.addEventListener('click', function () {
      if (!live) { ensureDialogOpen(); return; }
      if (!document.fullscreenElement) {
        requestPageFullscreen();
        focusGame();
        return;
      }
      if (!live.tierChangePending) return;
      var tag = live.tierChangePending.height + 'p';
      var oldId = live.id;
      stop('按新分辨率重开');
      pendingReplaceId = oldId;
      start();
      setMessage('已按 ' + tag + ' 重新开播');
      focusGame();
    });
  }`, `    if (fabAction) {
    fabAction.addEventListener('click', function () {
      if (!live) { ensureDialogOpen(); return; }
      requestPageFullscreen();
      focusGame();
    });
  }`);

rep(`  var fabAction = document.getElementById('live-fab-action');`, `  var fabAction = document.getElementById('live-fab-action');`);

// tooltip 里 tierChangePending 分支删掉
rep(`    if (live && live.tierChangePending) {
      fab.title = '画面现在是 ' + live.tierChangePending.width + '×' + live.tierChangePending.height
        + '，按这个尺寸应该推 ' + live.tierChangePending.height + 'p。'
        + '平台不允许中途改分辨率（会花屏），点右侧按钮重开一场即可';
      return;
    }
`, '');

// 5) live 状态里去掉 tierChangePending
rep(`      tierChangePending: null\n    };`, `      };\n`);

fs.writeFileSync(F, s);
console.log('ok', before, '->', s.split('\n').length);
