/*
 * OrzWebMC 直播推流（客户端侧采集 + 编码 + FLV 封装）。
 *
 * 设计前提：**算力在客户端**。浏览器用 WebCodecs 硬编 H.264/AAC，自己封成 FLV tag，
 * 通过 WebSocket 交给服务端；服务端只把 FLV tag 原样搬进 RTMP 消息，不做解码/转码/重封装。
 *
 * 能力不足时的行为：
 * - 没有 WebCodecs / getDisplayMedia → 直播按钮置灰并给出说明（不做服务端转码兜底）；
 * - 没有 AAC 编码器 → 只推视频（页面会提示本次直播无声音）。
 */
(function () {
  'use strict';

  var cfg = window.__webmcLive;
  var button = document.getElementById('live');
  var dialog = document.getElementById('live-dialog');
  var form = document.getElementById('live-form');
  var fab = document.getElementById('live-fab');
  if (!cfg || !cfg.providers || !cfg.providers.length || !button || !dialog || !form) return;

  var token = new URLSearchParams(location.search).get('token') || '';
  var selectProvider = document.getElementById('live-provider');
  var selectProvider2 = document.getElementById('live-provider2');
  var inputKey2 = document.getElementById('live-key2');
  var key2Field = document.getElementById('live-key2-field');
  var labelKey2 = document.getElementById('live-key2-label');
  var selectMode = document.getElementById('live-mode');
  var modeHint = document.getElementById('live-mode-hint');
  var inputKey = document.getElementById('live-key');
  var labelKey = document.getElementById('live-key-label');
  var autoSummary = document.getElementById('live-auto-summary');
  var inputAudio = document.getElementById('live-audio');
  var inputHidebar = document.getElementById('live-hidebar');
  var message = document.getElementById('live-message');
  var startButton = document.getElementById('live-start');
  var fabText = document.getElementById('live-fab-text');
  var shell = document.querySelector(cfg.shellSelector || '#shell');
  var frame = document.querySelector(cfg.iframeSelector || '#game');
  var previewPanel = document.getElementById('live-preview');
  var previewCanvas = document.getElementById('live-preview-canvas');
  var previewCtx = previewCanvas ? previewCanvas.getContext('2d') : null;
  var previewStats = document.getElementById('live-preview-stats');
  var previewTitle = document.getElementById('live-preview-title');
  var previewClose = document.getElementById('live-preview-close');
  var previewFull = document.getElementById('live-preview-full');

  var live = null; // 当前推流状态
  var hasEncoder = !!(window.VideoEncoder && window.VideoFrame);
  // 标签页采集（含声音）需要安全上下文：localhost / HTTPS。局域网 HTTP 下没有 mediaDevices。
  var canTab = !!(navigator.mediaDevices && navigator.mediaDevices.getDisplayMedia);

  if (!hasEncoder) {
    button.disabled = true;
    button.title = '当前浏览器不支持 WebCodecs 编码，请使用 Chrome / Edge';
    button.classList.add('unsupported');
    return;
  }

  /* ---------------------------------------------------------------- 表单 */

  function provider() {
    for (var i = 0; i < cfg.providers.length; i++) {
      if (cfg.providers[i].id === selectProvider.value) return cfg.providers[i];
    }
    return cfg.providers[0];
  }

  function fillProviders() {
    selectProvider.innerHTML = '';
    if (selectProvider2) selectProvider2.innerHTML = '<option value="">不推第二个平台</option>';
    cfg.providers.forEach(function (p) {
      var option = document.createElement('option');
      option.value = p.id;
      option.textContent = p.name;
      selectProvider.appendChild(option);
      if (selectProvider2) {
        var option2 = document.createElement('option');
        option2.value = p.id;
        option2.textContent = p.name;
        selectProvider2.appendChild(option2);
      }
    });
    // 默认平台（默认 YouTube）；被裁剪掉时自然回落到第一个
    if (cfg.defaultProvider && selectProvider.querySelector('option[value="' + cfg.defaultProvider + '"]')) {
      selectProvider.value = cfg.defaultProvider;
    }
  }

  function numOptions(select, values, suffix) {
    select.innerHTML = '';
    values.forEach(function (v) {
      var option = document.createElement('option');
      option.value = String(v);
      option.textContent = String(v) + (suffix || '');
      select.appendChild(option);
    });
  }

  /**
   * 平台「建议目标码率」（Studio 会按这个值判断高/低）：
   * YouTube 实测：1080p30 ≈ 6800（我们取 6000 留余量）、720p30 ≈ 2500、480p ≈ 1500。
   */
  function recommendedBitrate(height, fps, max) {
    var rec;
    if (height >= 1080) rec = fps >= 60 ? 8000 : 6000;
    else if (height >= 720) rec = fps >= 60 ? 4000 : 2500;
    else rec = 1500;
    return Math.min(rec, max);
  }

  /** 平台官方建议区间（kbps）：YouTube Live 编码器设置表；B 站 1080p 建议 4000–6000。 */
  var BITRATE_RANGES = {
    youtube: {
      480: { 30: [500, 2000] },
      720: { 30: [1500, 4000], 60: [2250, 6000] },
      1080: { 30: [3000, 6000], 60: [4500, 9000] }
    },
    bilibili: {
      480: { 30: [500, 2000] },
      720: { 30: [1500, 4000], 60: [2250, 6000] },
      1080: { 30: [4000, 6000], 60: [4500, 8000] }
    }
  };

  function recommendedRange(p, height, fps) {
    var table = BITRATE_RANGES[p.id] || BITRATE_RANGES.youtube;
    var byHeight = table[height] || table[1080] || { 30: [1500, 6000] };
    var range = byHeight[fps] || byHeight[30];
    return [range[0], Math.min(range[1], p.maxBitrateKbps)];
  }

  /** 选中的推流平台（主 + 可选副平台）。 */
  function selectedProviders() {
    var list = [provider()];
    var second = selectProvider2 && selectProvider2.value ? providerById(selectProvider2.value) : null;
    if (second && second.id !== list[0].id) list.push(second);
    return list;
  }

  function providerById(id) {
    for (var i = 0; i < cfg.providers.length; i++) {
      if (cfg.providers[i].id === id) return cfg.providers[i];
    }
    return null;
  }

  /** 多平台同播时取各平台上限的交集（B 站 30fps、YouTube 60fps → 30）。 */
  function limitsFor(providers) {
    var p = providers[0];
    return {
      maxHeight: Math.min.apply(null, providers.map(function (x) { return x.maxHeight; })),
      maxFps: Math.min.apply(null, providers.map(function (x) { return x.maxFps; })),
      maxBitrateKbps: Math.min.apply(null, providers.map(function (x) { return x.maxBitrateKbps; })),
      id: p.id,
      name: providers.map(function (x) { return x.name; }).join(' + ')
    };
  }

  /**
   * 自动档位：按「当前画面尺寸」+「平台建议」决定分辨率/帧率/码率，用户不用选。
   * tier 向下取标准档（2160/1440/1080/720/480），帧率只给 30（60fps 需两倍码率与编码能力）。
   */
  function autoProfile(srcW, srcH, p) {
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
  }

  /** 读取当前游戏 canvas 尺寸（拿不到就给 0）。 */
  function currentCanvasSize() {
    var selector = cfg.iframeSelector || '#game';
    var el = document.querySelector(selector);
    if (!el) return null;
    var doc = null;
    try { doc = el.contentDocument || (el.contentWindow && el.contentWindow.document); } catch (e) { return null; }
    var canvas = doc && doc.querySelector('canvas');
    return canvas ? { width: canvas.width, height: canvas.height } : null;
  }

  /** 弹窗里的只读摘要：一行说清「会自动推什么」，细节放 title。 */
  function updateAutoSummary() {
    if (!autoSummary) return;
    var p = limitsFor(selectedProviders());
    var size = currentCanvasSize();
    var cap = Math.min(p.maxHeight, 1080);
    var srcH = size ? size.height : 720;
    var profile = autoProfile(size ? size.width : 1280, srcH, p);
    var src = size ? size.width + '×' + size.height : '等待客户端渲染';
    var aspect = size && size.height ? size.width / size.height : 0;
    var offRatio = aspect > 0 && Math.abs(aspect - 16 / 9) / (16 / 9) > 0.08;
    autoSummary.textContent = profile.height + 'p · ' + profile.fps + 'fps · '
      + (profile.bitrateKbps / 1000).toFixed(1) + ' Mbps · 画面 ' + src
      + (offRatio ? '（比例 ' + aspect.toFixed(2) + ':1）' : '');
    var tip = '按当前画面尺寸与平台建议自动选择';
    if (size && profile.height < cap) {
      tip += '；按源推 ' + profile.height + 'p 最清晰。点工具栏「全屏」让画面变大，会自动升到 ' + cap + 'p';
    }
    if (offRatio) {
      tip += '；画面不是 16:9（' + aspect.toFixed(2) + ':1），平台播放器上下会有黑边 —— '
        + '点工具栏「全屏」（真全屏，会隐藏浏览器标签栏/任务栏）或按 F11 即可变成 16:9';
    }
    autoSummary.title = tip;
  }

  function refreshLimits() {
    var p = provider();
    // 第二个平台的下拉里排除主平台（同一个平台不支持双路）
    if (selectProvider2) {
      var keep = selectProvider2.value && selectProvider2.value !== p.id ? selectProvider2.value : '';
      selectProvider2.innerHTML = '<option value="">不推第二个平台</option>';
      cfg.providers.forEach(function (x) {
        if (x.id === p.id) return;
        var option = document.createElement('option');
        option.value = x.id;
        option.textContent = x.name;
        selectProvider2.appendChild(option);
      });
      selectProvider2.value = keep;
    }
    labelKey.textContent = p.keyLabel;
    inputKey.placeholder = p.keyHint || '';
    inputKey.title = p.note || '';
    selectProvider.title = p.note || '';
    var second = selectProvider2 && selectProvider2.value ? providerById(selectProvider2.value) : null;
    if (key2Field) key2Field.hidden = !second;
    if (second) {
      if (labelKey2) labelKey2.textContent = second.keyLabel + '（' + second.name + '）';
      if (inputKey2) { inputKey2.placeholder = second.keyHint || ''; inputKey2.title = second.note || ''; }
    } else if (inputKey2) {
      inputKey2.value = '';
    }
    updateAutoSummary();
  }

  function syncMode() {
    if (!canTab) {
      // 非安全上下文（通常是局域网 HTTP）：浏览器不给屏幕/标签页采集，只能用 canvas。
      selectMode.value = 'canvas';
      ['tab', 'hybrid'].forEach(function (v) {
        var option = selectMode.querySelector('option[value="' + v + '"]');
        if (option) { option.disabled = true; option.textContent = option.textContent.replace('会弹选择框', '需 HTTPS'); }
      });
    }
    var mode = selectMode.value;
    var canvasMode = mode === 'canvas';
    var pageMode = mode === 'page';
    var hybrid = mode === 'hybrid';
    inputAudio.disabled = canvasMode;
    if (canvasMode) inputAudio.checked = false;
    if (hybrid || pageMode) inputAudio.checked = true; // 这两种模式就是要声音
    // page 模式要拍到工具栏，不能把工具栏藏起来
    if (inputHidebar) {
      inputHidebar.disabled = pageMode;
      if (pageMode) inputHidebar.checked = false;
    }
    // 默认不显示说明；只有「需要用户注意」的场景才出现一行短提示
    var warn = '';
    if (!canTab) {
      warn = '当前是局域网 HTTP：只能用「游戏画面（无声音）」，要声音请用 localhost 或 HTTPS';
    } else if (canvasMode) {
      warn = '无声音；推流期间请保持本标签页在前台';
    }
    if (modeHint) {
      modeHint.textContent = warn;
      modeHint.hidden = !warn;
    }
    var selLabel = { hybrid: '游戏画面 + 声音', canvas: '游戏画面（无声音）', tab: '整个标签页' };
    selectMode.title = '游戏画面：只拍 canvas（最干净）；整个标签页：连工具栏一起拍。含声音的模式需要一次系统选择框。';
    void selLabel;
  }

  function setMessage(text, isError) {
    message.textContent = text || '';
    message.classList.toggle('error', !!isError);
  }

  function openDialog() {
    if (live) return;
    refreshLimits();
    syncMode();
    setMessage('');
    if (!canTab) {
      setMessage('当前不是安全上下文（局域网 HTTP）：浏览器禁止标签页/屏幕采集，只能用「游戏画面」模式（无声音）；要声音请用 HTTPS 访问。', true);
    }
    if (typeof dialog.showModal === 'function') dialog.showModal();
    else dialog.setAttribute('open', '');
    inputKey.focus();
  }

  function closeDialog() {
    if (typeof dialog.close === 'function') dialog.close();
    else dialog.removeAttribute('open');
    focusGame();
  }

  function focusGame() {
    if (!frame) return;
    try { frame.contentWindow.focus(); } catch (e) { try { frame.focus(); } catch (e2) {} }
  }

  /* ------------------------------------------- 本地预览（纯前端，不经过服务端） */

  // 推流中：把编码后的 H.264 解回来 → 看到的就是观众拿到的画质；
  // 未推流：直接预览采集画面（不编码、不建会话、服务端完全不知情）。
  var preview = {
    mode: null,        // 'encoded' | 'raw'
    frozen: false,     // 点击画面冻结，方便逐帧看清晰度
    decoder: null,
    descKey: '',
    frames: 0,
    fpsAt: 0,
    fps: 0,
    rawStream: null,
    rawVideo: null,
    rawRaf: 0,
    geo: null          // {left,top,width,height}：预览窗口的位置与大小
  };

  function previewVisible() {
    return !!(previewPanel && !previewPanel.hidden);
  }

  function setPreviewStats(text) {
    preview.lastStats = text;
    if (previewStats) previewStats.textContent = text;
  }

  /** 冻结状态直接补在状态栏尾部（不重画画面，所以不会自然刷新）。 */
  function markFrozen() {
    var base = (preview.lastStats || '').replace(/ · 已冻结$/, '');
    setPreviewStats(base + (preview.frozen ? ' · 已冻结' : ''));
  }

  function previewFullscreen() {
    return !!previewPanel && document.fullscreenElement === previewPanel;
  }

  /** 悬浮条提示：视口不够高（浏览器标签栏/共享提示条在吃空间）时告诉用户怎么升档。 */
  function updateFabTitle(tag, kbps) {
    if (!fab) return;
    if (live && live.tierChangePending) {
      fab.title = '画面现在是 ' + live.tierChangePending.width + '×' + live.tierChangePending.height
        + '，按这个尺寸应该推 ' + live.tierChangePending.height + 'p。'
        + '平台不允许中途改分辨率（会花屏），点右侧按钮重开一场即可';
      return;
    }
    var shortViewport = window.innerHeight < 864 && !document.fullscreenElement;
    fab.title = shortViewport
      ? '当前视口 ' + window.innerWidth + '×' + window.innerHeight
        + '，只能推 ' + (tag || '720p') + '。浏览器标签栏/共享提示条/任务栏占了高度，'
        + '点右侧「全屏」或按 F11 后可升到 1080p'
      : (tag ? '当前按 ' + tag + ' / ' + kbps + ' kbps 推流；游戏画面变大可自动升档' : '');
  }

  /** 状态栏尾部：当前是 1:1 还是被缩小到百分之多少。 */
  function displayTag() {
    if (!previewCanvas || !previewCanvas.width) return '';
    var css = previewCanvas.getBoundingClientRect().width;
    if (!css) return '';
    var pct = Math.round(css / previewCanvas.width * 100);
    return ' · 显示 ' + (pct >= 99 ? '1:1' : pct + '%');
  }

  function previewMaxed() {
    return !!previewPanel && (previewFullscreen() || previewPanel.classList.contains('max'));
  }

  /** 画面按可用空间等比放到最大并居中（1080p 画面 + 1080p 屏幕时就是 1:1 原始像素）。 */
  function layoutPreview() {
    if (!previewCanvas || !previewPanel || previewPanel.hidden) return;
    var cw = previewCanvas.width, ch = previewCanvas.height;
    if (!cw || !ch) return;
    var stage = previewPanel.querySelector('.live-preview-stage');
    var boxW = ((stage ? stage.clientWidth : previewPanel.clientWidth) || 0) - 1;
    var boxH = ((stage ? stage.clientHeight : previewPanel.clientHeight) || 0) - 1;
    if (boxW <= 0 || boxH <= 0) return;
    var scale = Math.min(boxW / cw, boxH / ch);
    previewCanvas.style.width = Math.round(cw * scale) + 'px';
    previewCanvas.style.height = Math.round(ch * scale) + 'px';
  }

  /* ---- 预览窗口几何：像普通窗口一样「拖标题栏移动、拖边框/角改大小」 ---- */

  var PREVIEW_GEO_KEY = 'webmc.preview.geo';
  var PREVIEW_MIN_W = 280, PREVIEW_MIN_H = 170;

  function loadPreviewGeo() {
    try {
      var g = JSON.parse(localStorage.getItem(PREVIEW_GEO_KEY) || 'null');
      if (g && g.width > 0 && g.height > 0) return g;
    } catch (e) { }
    return null;
  }

  function savePreviewGeo() {
    try {
      if (preview.geo) localStorage.setItem(PREVIEW_GEO_KEY, JSON.stringify(preview.geo));
    } catch (e) { }
  }

  /** 保证窗口可用：不超出视口、且至少露出 60px 让用户能抓回来。 */
  function clampPreviewGeo(g) {
    var w = Math.min(Math.max(Math.round(g.width), PREVIEW_MIN_W), Math.max(PREVIEW_MIN_W, window.innerWidth - 16));
    var h = Math.min(Math.max(Math.round(g.height), PREVIEW_MIN_H), Math.max(PREVIEW_MIN_H, window.innerHeight - 16));
    var left = Math.min(Math.max(g.left, 60 - w), window.innerWidth - 60);
    var top = Math.min(Math.max(g.top, 0), window.innerHeight - 40);
    return { left: Math.round(left), top: Math.round(top), width: w, height: h };
  }

  function defaultPreviewGeo() {
    var w = Math.min(600, Math.max(PREVIEW_MIN_W, Math.round(window.innerWidth * 0.46)));
    var head = previewPanel.querySelector('.live-preview-head');
    var chrome = ((head && head.offsetHeight) || 30) + ((previewStats && previewStats.offsetHeight) || 24) + 2;
    var h = Math.round(w * 9 / 16) + chrome;
    return { left: window.innerWidth - w - 12, top: window.innerHeight - h - 12, width: w, height: h };
  }

  function applyPreviewGeo(g) {
    if (!previewPanel) return;
    preview.geo = clampPreviewGeo(g);
    if (previewMaxed()) return;
    previewPanel.style.left = preview.geo.left + 'px';
    previewPanel.style.top = preview.geo.top + 'px';
    previewPanel.style.width = preview.geo.width + 'px';
    previewPanel.style.height = preview.geo.height + 'px';
    previewPanel.style.right = 'auto';
    previewPanel.style.bottom = 'auto';
    layoutPreview();
  }

  var PREVIEW_RESIZE_DIRS = ['n', 's', 'e', 'w', 'ne', 'nw', 'se', 'sw'];

  function buildPreviewHandles() {
    if (!previewPanel || previewPanel.__liveHandles) return;
    previewPanel.__liveHandles = 1;
    PREVIEW_RESIZE_DIRS.forEach(function (dir) {
      var handle = document.createElement('div');
      handle.className = 'live-rz live-rz-' + dir;
      handle.setAttribute('aria-hidden', 'true');
      handle.addEventListener('pointerdown', function (e) { beginPreviewDrag(e, 'resize', dir); });
      previewPanel.appendChild(handle);
    });
  }

  /* ---- 预览窗口的指针手势：移动 / 缩放 / 点画面冻结 ----
   * 跟手的关键：
   * 1. setPointerCapture —— 指针被捕获后，即使划过游戏 iframe（另一个文档），
   *    事件仍然回到被捕获元素；否则鼠标一动快就"断了"（之前的 window.pointermove 会丢）。
   * 2. 移动只改 transform: translate3d（合成层，不触发布局），松手才提交 left/top。
   * 3. 缩放每个动画帧只写一次样式，并在拖动期间关掉 backdrop-filter，省掉大面积重绘。
   */
  var previewDrag = null;

  function beginPreviewDrag(e, mode, dir) {
    if (!previewPanel || previewMaxed() || (e.button !== undefined && e.button !== 0)) return;
    if (mode !== 'stage' && e.target && e.target.closest && e.target.closest('button')) return;
    e.preventDefault();
    var rect = previewPanel.getBoundingClientRect();
    var head = previewPanel.querySelector('.live-preview-head');
    previewDrag = {
      mode: mode,
      dir: dir || '',
      el: e.currentTarget,
      pointerId: e.pointerId,
      x0: e.clientX,
      y0: e.clientY,
      moved: false,
      raf: 0,
      geo: null,
      base: { left: rect.left, top: rect.top, width: rect.width, height: rect.height },
      // 标题栏 + 状态栏 + 边框：缩放时用它把面板尺寸换算成画面区尺寸（免得每帧读布局）
      chrome: ((head && head.offsetHeight) || 30) + ((previewStats && previewStats.offsetHeight) || 24) + 2
    };
    var el = previewDrag.el;
    el.addEventListener('pointermove', previewDragMove);
    el.addEventListener('pointerup', previewDragEnd);
    el.addEventListener('pointercancel', previewDragEnd);
    el.addEventListener('lostpointercapture', previewDragEnd);
    try { el.setPointerCapture(e.pointerId); } catch (err) { }
  }

  function previewDragMove(e) {
    var d = previewDrag;
    if (!d || (e.pointerId !== undefined && e.pointerId !== d.pointerId)) return;
    var dx = e.clientX - d.x0;
    var dy = e.clientY - d.y0;
    if (!d.moved) {
      if (Math.abs(dx) < 3 && Math.abs(dy) < 3) return;   // 3px 内当作点击
      d.moved = true;
      previewPanel.classList.add(d.mode === 'resize' ? 'resizing' : 'moving');
    }
    if (d.mode === 'resize') {
      // pointermove 本身已按帧合并（Chrome 每帧只派发一次），这里直接落样式即可，
      // 再套一层 rAF 反而在掉帧时显得"不跟手"
      d.geo = previewResizeGeo(d, dx, dy, e.shiftKey);
      flushPreviewDrag();
      return;
    }
    // 移动：只改 transform，拖动期间一次布局都不做
    previewPanel.style.transform = 'translate3d(' + dx + 'px,' + dy + 'px,0)';
    d.geo = {
      left: d.base.left + dx,
      top: d.base.top + dy,
      width: d.base.width,
      height: d.base.height
    };
  }

  /**
   * 按拖动方向算出新的窗口几何。
   * shift=true 时按「拖动开始时的窗口长宽比」等比缩放：
   * 角手柄取位移更大的那个轴作驱动，边手柄由被拖的边驱动，另一端保持中心/对角不动。
   */
  function previewResizeGeo(d, dx, dy, shift) {
    var b = d.base, dir = d.dir;
    var ratio = b.width / b.height;
    var horiz = dir.indexOf('e') >= 0 || dir.indexOf('w') >= 0;
    var vert = dir.indexOf('n') >= 0 || dir.indexOf('s') >= 0;
    var g = { left: b.left, top: b.top, width: b.width, height: b.height };
    if (horiz) g.width = dir.indexOf('e') >= 0 ? b.width + dx : b.width - dx;
    if (vert) g.height = dir.indexOf('s') >= 0 ? b.height + dy : b.height - dy;

    if (shift) {
      var driveWidth = horiz && vert ? Math.abs(dx) >= Math.abs(dy) : horiz;
      if (driveWidth) {
        g.height = g.width / ratio;
        if (!vert) g.top = b.top + (b.height - g.height) / 2;   // 边手柄：垂直居中
      } else {
        g.width = g.height * ratio;
        if (!horiz) g.left = b.left + (b.width - g.width) / 2;  // 边手柄：水平居中
      }
    }
    // 被拖的对边/对角固定
    if (dir.indexOf('w') >= 0) g.left = b.left + b.width - g.width;
    if (dir.indexOf('n') >= 0) g.top = b.top + b.height - g.height;

    if (shift) {
      // 等比时最小尺寸要一起收，否则比例会被拉坏
      if (g.width < PREVIEW_MIN_W || g.height < PREVIEW_MIN_H) {
        var w = Math.max(PREVIEW_MIN_W, PREVIEW_MIN_H * ratio);
        var h = w / ratio;
        if (dir.indexOf('w') >= 0) g.left = b.left + b.width - w;
        if (dir.indexOf('n') >= 0) g.top = b.top + b.height - h;
        g.width = w;
        g.height = h;
      }
    } else {
      if (g.width < PREVIEW_MIN_W) {
        if (dir.indexOf('w') >= 0) g.left = b.left + b.width - PREVIEW_MIN_W;
        g.width = PREVIEW_MIN_W;
      }
      if (g.height < PREVIEW_MIN_H) {
        if (dir.indexOf('n') >= 0) g.top = b.top + b.height - PREVIEW_MIN_H;
        g.height = PREVIEW_MIN_H;
      }
    }
    return {
      left: Math.round(g.left),
      top: Math.round(g.top),
      width: Math.round(g.width),
      height: Math.round(g.height)
    };
  }

  function flushPreviewDrag() {
    var d = previewDrag;
    if (!d) return;
    var g = d.geo;
    if (!g) return;
    previewPanel.style.left = g.left + 'px';
    previewPanel.style.top = g.top + 'px';
    previewPanel.style.width = g.width + 'px';
    previewPanel.style.height = g.height + 'px';
    previewPanel.style.right = 'auto';
    previewPanel.style.bottom = 'auto';
    fitPreviewCanvas(g.width - 2, g.height - d.chrome);
  }

  function previewDragEnd(e) {
    var d = previewDrag;
    if (!d || (e && e.pointerId !== undefined && e.pointerId !== d.pointerId)) return;
    previewDrag = null;
    if (d.raf) { cancelAnimationFrame(d.raf); d.raf = 0; }
    var el = d.el;
    el.removeEventListener('pointermove', previewDragMove);
    el.removeEventListener('pointerup', previewDragEnd);
    el.removeEventListener('pointercancel', previewDragEnd);
    el.removeEventListener('lostpointercapture', previewDragEnd);
    try { el.releasePointerCapture(d.pointerId); } catch (err) { }
    previewPanel.classList.remove('moving', 'resizing');

    if (d.mode === 'stage' && !d.moved) {   // 点画面 = 冻结/继续
      togglePreviewFreeze();
      return;
    }
    var g = d.geo || d.base;
    applyPreviewGeo(g);
    if (d.mode !== 'resize') previewPanel.style.transform = '';
    savePreviewGeo();
  }

  function togglePreviewFreeze() {
    preview.frozen = !preview.frozen;
    if (previewCanvas) {
      previewCanvas.title = preview.frozen ? '已冻结，点击继续' : '点击冻结当前画面（再点继续）';
    }
    markFrozen();
  }

  /**
   * 预览全屏会让浏览器把「文档视口」换成整屏尺寸，而 `#shell.full` 用的是 100vw/100vh，
   * 于是游戏 iframe（和它的 canvas）会被顶大 → 推流分辨率跟着抖。
   * 进预览全屏前把播放壳钉成当前像素尺寸，退出时还原，游戏画面完全不受影响。
   */
  var previewFrozenShell = null;

  function freezeShellForPreview() {
    if (previewFrozenShell) return;
    var el = document.querySelector(cfg.shellSelector || '#shell');
    if (!el) return;
    var r = el.getBoundingClientRect();
    if (!r.width || !r.height) return;
    previewFrozenShell = { el: el, width: el.style.width, height: el.style.height };
    el.style.width = Math.round(r.width) + 'px';
    el.style.height = Math.round(r.height) + 'px';
  }

  function restoreShellAfterPreview() {
    var f = previewFrozenShell;
    if (!f) return;
    f.el.style.width = f.width;
    f.el.style.height = f.height;
    previewFrozenShell = null;
  }

  /** 全屏/放大时清掉内联几何，否则会压住 :fullscreen / .max 的尺寸规则。 */
  function clearPreviewInlineGeo() {
    if (!previewPanel) return;
    previewPanel.style.left = '';
    previewPanel.style.top = '';
    previewPanel.style.width = '';
    previewPanel.style.height = '';
  }

  function togglePreviewFull() {
    if (!previewPanel) return;
    if (previewMaxed()) {
      previewPanel.classList.remove('max');
      if (previewFullscreen() && document.exitFullscreen) document.exitFullscreen().catch(function () { });
      restoreShellAfterPreview();
      applyPreviewGeo(preview.geo || defaultPreviewGeo());
      return;
    }
    // 进入全屏前先把当前浮窗几何记下来，退出时还原
    if (!preview.geo) preview.geo = defaultPreviewGeo();
    freezeShellForPreview();
    clearPreviewInlineGeo();
    // 页面本身已经整屏（点了工具栏「全屏」/F11）时，预览只要铺满窗口就够了；
    // 再抢 fullscreen 反而会把整页全屏挤掉，退出后又掉回窗口模式。
    if (document.fullscreenElement && document.fullscreenElement !== previewPanel) {
      previewPanel.classList.add('max');
      layoutPreview();
      return;
    }
    if (previewPanel.requestFullscreen) {
      var done = previewPanel.requestFullscreen();
      if (done && done.catch) {
        done.catch(function () {
          previewPanel.classList.add('max');
          clearPreviewInlineGeo();
          layoutPreview();
        });
      }
    } else {
      previewPanel.classList.add('max');
      clearPreviewInlineGeo();
      layoutPreview();
    }
    setTimeout(layoutPreview, 60);
  }

  function stopEncodedPreview() {
    try { preview.decoder && preview.decoder.close(); } catch (e) { }
    preview.decoder = null;
    preview.descKey = '';
  }

  function stopRawPreview() {
    if (preview.rawRaf) cancelAnimationFrame(preview.rawRaf);
    preview.rawRaf = 0;
    if (preview.rawVideo) {
      try { preview.rawVideo.pause(); } catch (e) { }
      preview.rawVideo.srcObject = null;
      preview.rawVideo = null;
    }
    if (preview.rawStream) {
      try { preview.rawStream.getTracks().forEach(function (t) { t.stop(); }); } catch (e) { }
      preview.rawStream = null;
    }
  }

  function hidePreview() {
    if (previewFullscreen() && document.exitFullscreen) document.exitFullscreen().catch(function () { });
    preview.frozen = false;
    previewDrag = null;
    if (previewPanel) {
      previewPanel.style.transform = '';
      previewPanel.hidden = true;
      previewPanel.classList.remove('max');
    }
    if (previewFull) previewFull.textContent = '⤢';
    restoreShellAfterPreview();
    if (previewPanel) previewPanel.classList.remove('raw');
    stopEncodedPreview();
    stopRawPreview();
    preview.mode = null;
    preview.frames = 0;
    preview.fps = 0;
  }

  function showPreview(mode) {
    if (!previewPanel) return false;
    previewPanel.hidden = false;
    preview.frozen = false;
    buildPreviewHandles();
    requestAnimationFrame(function () {
      applyPreviewGeo(preview.geo || loadPreviewGeo() || defaultPreviewGeo());
      layoutPreview();
    });
    previewPanel.classList.toggle('raw', mode === 'raw');
    if (previewTitle) previewTitle.textContent = mode === 'encoded' ? '本地预览 · 编码后画质' : '本地预览 · 仅采集（未编码）';
    preview.mode = mode;
    return true;
  }

  function sameBytes(a, b) {
    if (!a || !b || a.length !== b.length) return false;
    for (var i = 0; i < a.length; i++) if (a[i] !== b[i]) return false;
    return true;
  }

  function drawPreviewFrame(frame) {
    if (!previewCtx || !previewCanvas) { frame.close(); return; }
    if (preview.frozen) { frame.close(); return; }
    var w = frame.displayWidth || frame.codedWidth || 16;
    var h = frame.displayHeight || frame.codedHeight || 9;
    if (previewCanvas.width !== w || previewCanvas.height !== h) {
      previewCanvas.width = w;
      previewCanvas.height = h;
      layoutPreview();
    }
    try { previewCtx.drawImage(frame, 0, 0, w, h); } catch (e) { }
    frame.close();
    preview.frames++;
    var now = Date.now();
    if (!preview.fpsAt) preview.fpsAt = now;
    if (now - preview.fpsAt >= 1000) {
      preview.fps = Math.round(preview.frames * 1000 / (now - preview.fpsAt));
      preview.frames = 0;
      preview.fpsAt = now;
      var p = live && live.encodeTag ? live.encodeTag : h + 'p';
      var kbps = live && live.bitrateUsed ? live.bitrateUsed : 0;
      setPreviewStats(w + '×' + h + ' · ' + preview.fps + ' fps · 目标 ' + kbps + ' kbps'
        + (live && live.dropped ? ' · 丢帧 ' + live.dropped : '')
        + (previewPanel && previewPanel.classList.contains('raw') ? '（未编码）' : '')
        + displayTag() + (preview.frozen ? ' · 已冻结' : ''));
    }
  }

  function ensurePreviewDecoder(dc) {
    var desc = dc && dc.description ? uint8(dc.description) : null;
    var cfg = (live && live.videoConfig) || {};
    var codec = (dc && dc.codec) || cfg.codec;
    if (!desc || !codec) return false;
    var key = codec + ':' + desc.length + ':' + desc[0] + ':' + desc[desc.length - 1];
    if (preview.decoder && preview.descKey === key) return true;
    stopEncodedPreview();
    try {
      preview.decoder = new VideoDecoder({
        output: drawPreviewFrame,
        error: function (e) {
          console.warn('[webmc-live] preview decoder error:', e && e.message);
          stopEncodedPreview();
          setPreviewStats('预览解码失败（不影响推流）');
        }
      });
      preview.decoder.configure({
        codec: codec,
        codedWidth: (dc.codedWidth) || cfg.width,
        codedHeight: (dc.codedHeight) || cfg.height,
        optimizeForLatency: true,
        description: desc
      });
      preview.descKey = key;
      console.info('[webmc-live] preview decoder configured', codec, desc.length);
      return true;
    } catch (e) {
      console.warn('[webmc-live] preview configure failed:', e && e.message);
      stopEncodedPreview();
      return false;
    }
  }

  /** 由视频编码器回调调用：把刚编出来的 chunk 喂给预览解码器。 */
  function feedPreviewVideo(chunk, dc, data) {
    preview.calls = (preview.calls || 0) + 1;
    if (!previewVisible() || preview.mode !== 'encoded' || !data) return;
    try {
      if (!ensurePreviewDecoder(dc)) return;
      preview.decoder.decode(new EncodedVideoChunk({
        type: chunk.type,
        timestamp: chunk.timestamp,
        duration: chunk.duration || 0,
        data: data
      }));
    } catch (e) { console.warn('[webmc-live] preview feed failed:', e && e.message); }
  }

  /** 未推流时的预览：直接画同源 canvas，不编码、不占服务端。 */
  function startRawPreview() {
    var selector = cfg.iframeSelector || '#game';
    var el = document.querySelector(selector);
    var doc = null;
    try { doc = el && (el.contentDocument || (el.contentWindow && el.contentWindow.document)); } catch (e) { }
    var canvas = doc && doc.querySelector('canvas');
    if (!canvas || typeof canvas.captureStream !== 'function') {
      setMessage('本地预览：找不到可采集的游戏画面（跨域或不支持 canvas 预览）', true);
      return false;
    }
    showPreview('raw');
    preview.rawStream = canvas.captureStream(30);
    var video = document.createElement('video');
    video.muted = true;
    video.playsInline = true;
    video.srcObject = preview.rawStream;
    preview.rawVideo = video;
    video.play().catch(function () { });
    var draw = function () {
      if (!previewVisible() || preview.mode !== 'raw') return;
      // 必须从 <video> 画：WebGL canvas 没开 preserveDrawingBuffer 时 drawImage(canvas) 拿到的是黑屏
      var vw = video.videoWidth || canvas.width;
      var vh = video.videoHeight || canvas.height;
      if (previewCanvas.width !== vw || previewCanvas.height !== vh) {
        previewCanvas.width = vw;
        previewCanvas.height = vh;
      }
      if (preview.frozen) {
        var fnow = Date.now();
        if (!preview.fpsAt || fnow - preview.fpsAt >= 2000) { preview.fpsAt = fnow; markFrozen(); }
        preview.rawRaf = requestAnimationFrame(draw);
        return;
      }
      try { previewCtx.drawImage(video, 0, 0, previewCanvas.width, previewCanvas.height); } catch (e) { }
      preview.frames++;
      var now = Date.now();
      if (!preview.fpsAt) preview.fpsAt = now;
      if (now - preview.fpsAt >= 1000) {
        preview.fps = Math.round(preview.frames * 1000 / (now - preview.fpsAt));
        preview.frames = 0;
        preview.fpsAt = now;
        setPreviewStats(previewCanvas.width + '×' + previewCanvas.height + ' · ' + preview.fps + ' fps · 未编码（不占服务端）'
          + displayTag() + (preview.frozen ? ' · 已冻结' : ''));
      }
      preview.rawRaf = requestAnimationFrame(draw);
    };
    preview.rawRaf = requestAnimationFrame(draw);
    return true;
  }

  /**
   * 让预览模式自动跟随推流状态：开播 → 「编码后画质」，停播 → 「仅采集」。
   * 不这样同步的话，预览会一直停在打开时的模式（开播后还看采集、停播后冻在最后一帧）。
   */
  function syncPreviewMode() {
    if (!previewPanel || previewPanel.hidden) return;
    var wantEncoded = !!(live && live.state);
    if (wantEncoded && preview.mode !== 'encoded') {
      stopRawPreview();
      if (showPreview('encoded')) setPreviewStats('等待编码帧…');
      return;
    }
    if (!wantEncoded && preview.mode !== 'raw') {
      stopEncodedPreview();
      if (!startRawPreview()) hidePreview();   // 采集不到画面就收起，别留个空窗
    }
  }

  function togglePreview() {
    if (previewVisible()) {
      hidePreview();
      return;
    }
    if (live && live.state) {
      if (showPreview('encoded')) setPreviewStats('等待编码帧…');
    } else {
      startRawPreview();
    }
  }

  /** 快捷键要同时挂在顶层页面和游戏 iframe 上（焦点在游戏里时父页面收不到 keydown）。 */
  function previewHotkey(e) {
    if (e.ctrlKey && e.shiftKey && (e.code === 'KeyL' || e.key === 'L' || e.key === 'l')) {
      e.preventDefault();
      e.stopPropagation();
      togglePreview();
    }
  }

  function attachFrameHotkeys() {
    try {
      var doc = frame && (frame.contentDocument || (frame.contentWindow && frame.contentWindow.document));
      if (doc && !doc.__webmcLiveHotkeys) {
        doc.__webmcLiveHotkeys = 1;
        doc.addEventListener('keydown', previewHotkey, true);
        doc.addEventListener('keydown', diagHotkey, true);
      }
    } catch (e) { /* 跨域就只保留顶层快捷键 */ }
  }

  window.addEventListener('keydown', previewHotkey, true);
  window.addEventListener('keydown', diagHotkey, true);
  if (frame) {
    frame.addEventListener('load', attachFrameHotkeys);
    attachFrameHotkeys();
  }
  if (previewClose) previewClose.addEventListener('click', hidePreview);
  if (previewFull) previewFull.addEventListener('click', togglePreviewFull);
  if (previewCanvas) previewCanvas.title = '点击冻结当前画面（再点继续）；拖动画面可移动窗口';
  var previewHead = previewPanel && previewPanel.querySelector('.live-preview-head');
  var previewStage = previewPanel && previewPanel.querySelector('.live-preview-stage');
  if (previewHead) previewHead.addEventListener('pointerdown', function (e) { beginPreviewDrag(e, 'move'); });
  // 画面区也能拖（多数人第一反应是拖着画面走）；没拖动就是点击 → 冻结
  if (previewStage) previewStage.addEventListener('pointerdown', function (e) { beginPreviewDrag(e, 'stage'); });
  var previewStatsBar = previewPanel && previewPanel.querySelector('.live-preview-stats');
  if (previewStatsBar) previewStatsBar.addEventListener('pointerdown', function (e) { beginPreviewDrag(e, 'move'); });
  if (previewPanel) {
    previewPanel.title = '拖动标题栏或画面移动；拖动四边/四角缩放（按住 Shift 等比）；双击标题栏回到默认位置';
    previewHead && previewHead.addEventListener('dblclick', function () {
      applyPreviewGeo(defaultPreviewGeo());
      savePreviewGeo();
    });
  }
  // 失焦兜底：极端情况下（窗口切换/指针被系统收走）保证手势复位
  window.addEventListener('blur', function () {
    if (!previewDrag) return;
    var d = previewDrag;
    previewDrag = null;
    previewPanel.classList.remove('moving', 'resizing');
    if (d.mode !== 'resize') previewPanel.style.transform = '';
    var g = d.geo || d.base;
    applyPreviewGeo(g);
    savePreviewGeo();
  });
  document.addEventListener('fullscreenchange', function () {
    // 进/退全屏会改变焦点归属，键盘会落到外层文档上 → 游戏收不到按键
    setTimeout(focusGame, 0);
    if (live && !document.fullscreenElement) {
      console.info('[webmc-live] 已退出全屏（Esc）；画面会等比缩放并留黑边，档位不变，'
        + '想恢复满屏请点悬浮条「全屏」或按 F11');
    }
    if (previewFull) previewFull.textContent = previewMaxed() ? '⤡' : '⤢';
    if (!previewMaxed()) {
      restoreShellAfterPreview();
      applyPreviewGeo(preview.geo || defaultPreviewGeo());
    } else { clearPreviewInlineGeo(); layoutPreview(); }
  });
  window.addEventListener('resize', function () {
    if (previewMaxed()) layoutPreview();
    else applyPreviewGeo(preview.geo || defaultPreviewGeo());
  });
  if (typeof ResizeObserver === 'function' && previewPanel) {
    new ResizeObserver(function () { if (!previewFullscreen()) layoutPreview(); }).observe(previewPanel);
  }

  /* ------------------------------------------------------------- 采集编码 */

  function concat(chunks) {
    var total = 0;
    chunks.forEach(function (c) { total += c.length; });
    var out = new Uint8Array(total);
    var offset = 0;
    chunks.forEach(function (c) { out.set(c, offset); offset += c.length; });
    return out;
  }

  function flvTag(type, timestamp, payload) {
    var ts = timestamp & 0xFFFFFFFF;
    var head = new Uint8Array(11);
    head[0] = type;
    head[1] = (payload.length >>> 16) & 0xFF;
    head[2] = (payload.length >>> 8) & 0xFF;
    head[3] = payload.length & 0xFF;
    head[4] = (ts >>> 16) & 0xFF;
    head[5] = (ts >>> 8) & 0xFF;
    head[6] = ts & 0xFF;
    head[7] = (ts >>> 24) & 0xFF;
    // FLV 每个 tag 后面必须跟 4 字节 PreviousTagSize（= 11 + dataSize），
    // 否则服务端切 tag 时会错位（真机 e2e 才暴露出来）。
    var prev = new Uint8Array(4);
    var prevSize = 11 + payload.length;
    prev[0] = (prevSize >>> 24) & 0xFF;
    prev[1] = (prevSize >>> 16) & 0xFF;
    prev[2] = (prevSize >>> 8) & 0xFF;
    prev[3] = prevSize & 0xFF;
    return concat([head, payload, prev]);
  }

  function amf0String(s) {
    var bytes = new TextEncoder().encode(s);
    var out = new Uint8Array(3 + bytes.length);
    out[0] = 0x02;
    out[1] = (bytes.length >>> 8) & 0xFF;
    out[2] = bytes.length & 0xFF;
    out.set(bytes, 3);
    return out;
  }

  function amf0Number(n) {
    var out = new Uint8Array(9);
    out[0] = 0x00;
    new DataView(out.buffer).setFloat64(1, n);
    return out;
  }

  function amf0Bool(b) {
    return new Uint8Array([0x01, b ? 1 : 0]);
  }

  function amf0Object(obj) {
    var parts = [];
    Object.keys(obj).forEach(function (k) {
      var key = new TextEncoder().encode(k);
      var head = new Uint8Array(2 + key.length);
      head[0] = (key.length >>> 8) & 0xFF;
      head[1] = key.length & 0xFF;
      head.set(key, 2);
      parts.push(head);
      var v = obj[k];
      if (typeof v === 'number') parts.push(amf0Number(v));
      else if (typeof v === 'boolean') parts.push(amf0Bool(v));
      else parts.push(amf0String(String(v)));
    });
    parts.push(new Uint8Array([0x00, 0x00, 0x09]));
    return concat(parts);
  }

  function metadataTag(width, height, fps, hasAudio) {
    var body = amf0Object({
      duration: 0,
      width: width,
      height: height,
      videocodecid: 7,
      videodatarate: 0,
      framerate: fps,
      videokeyframe_frequency: 2,
      audiocodecid: hasAudio ? 10 : 0,
      audiodatarate: hasAudio ? 128 : 0,
      encoder: 'OrzWebMC'
    });
    var name = amf0String('onMetaData');
    // onMetaData 用 ECMA array 包裹：0x08 + count(4) + props + 0x00 0x00 0x09
    var payload = concat([name, new Uint8Array([0x08]), new Uint8Array([0, 0, 0, 0]), body]);
    return flvTag(18, 0, payload);
  }

  /**
   * 直接采集同源 iframe 里的游戏 canvas：不需要用户选标签页，也不弹系统框。
   * 代价是没有音频（浏览器不允许无授权取标签页声音）。
   */
  async function captureCanvasStream(fps) {
    var selector = cfg.iframeSelector || '#game';
    var el = document.querySelector(selector);
    if (!el) throw new Error('找不到游戏画面容器（' + selector + '）');
    var doc = null;
    try {
      doc = el.contentDocument || (el.contentWindow && el.contentWindow.document);
    } catch (e) {
      throw new Error('游戏画面与页面不同源，无法直接采集；请改用「标签页」模式');
    }
    if (!doc) throw new Error('游戏画面尚未就绪，请等客户端加载完再试');
    var canvas = doc.querySelector('canvas');
    if (!canvas) throw new Error('客户端还没有开始渲染（找不到 canvas），请等进入主界面后重试');
    if (typeof canvas.captureStream !== 'function') throw new Error('当前浏览器不支持 canvas 采集，请改用「标签页」模式');
    var stream = canvas.captureStream(fps);
    stream.__size = { width: canvas.width, height: canvas.height };
    return stream;
  }

  /**
   * 选 H.264 编码配置。
   *
   * 注意 level 必须跟分辨率匹配：`avc1.4d401f` = Main **3.1**（最高 720p），
   * 1080p 必须用 level 4.0+（`avc1.4d4028`/`avc1.640028`），否则 isConfigSupported 恒为 false。
   * 若目标分辨率编不了，逐级降到 720p / 480p；仍不行返回 null。
   */
  async function pickVideo(width, height, fps, bitrateKbps) {
    var modes = ['prefer-hardware', 'no-preference'];
    var sizes = [[width, height]];
    if (height > 720) sizes.push([Math.round(width * 720 / height / 2) * 2, 720]);
    if (height > 480) sizes.push([Math.round(width * 480 / height / 2) * 2, 480]);

    for (var s = 0; s < sizes.length; s++) {
      var w = Math.max(2, sizes[s][0]);
      var h = Math.max(2, sizes[s][1]);
      var codecs = h > 720
        ? ['avc1.640028', 'avc1.4d4028', 'avc1.640029', 'avc1.4d4029', 'avc1.640032']
        : ['avc1.42001f', 'avc1.4d401f', 'avc1.64001f', 'avc1.42001e', 'avc1.4d4028', 'avc1.640028'];
      for (var m = 0; m < modes.length; m++) {
        for (var i = 0; i < codecs.length; i++) {
          var config = {
            codec: codecs[i],
            width: w,
            height: h,
            bitrate: bitrateKbps * 1000,
            framerate: fps,
            latencyMode: 'realtime',
            hardwareAcceleration: modes[m],
            avc: { format: 'avc' }
          };
          try {
            var support = await VideoEncoder.isConfigSupported(config);
            if (support && support.supported) {
              return { config: config, width: w, height: h, downgraded: h < height };
            }
          } catch (e) { /* 换下一个 codec / 软编 / 分辨率 */ }
        }
      }
    }
    return null;
  }

  /**
   * 选 AAC 配置。**必须和采集轨道的采样率/声道数一致**，否则 encode() 会报
   * 「Input audio buffer is incompatible with codec parameters」（标签页音频常见 44.1kHz/单声道）。
   */
  async function pickAudioConfig(track) {
    if (!window.AudioEncoder) return null;
    var settings = track && track.getSettings ? track.getSettings() : {};
    var sampleRate = settings.sampleRate || 48000;
    var channels = settings.channelCount || 2;
    var candidates = [
      { codec: 'mp4a.40.2', sampleRate: sampleRate, numberOfChannels: channels, bitrate: 128000 },
      { codec: 'mp4a.40.2', sampleRate: sampleRate, numberOfChannels: Math.min(channels, 2), bitrate: 96000 }
    ];
    for (var i = 0; i < candidates.length; i++) {
      try {
        var support = await AudioEncoder.isConfigSupported(candidates[i]);
        if (support && support.supported) return candidates[i];
      } catch (e) { /* 无 AAC 编码器 */ }
    }
    return null;
  }

  /**
   * 把「播放壳」的 CSS 矩形换算成采集帧（viewport）里的像素矩形。
   * 标签页采集的帧 = 视口大小（CSS px × DPR），所以用帧宽/视口宽做比例。
   */
  function cropRect(el, settings, stream) {
    var vw = window.innerWidth || 1;
    var vh = window.innerHeight || 1;
    var frameW = (settings && settings.width) || (stream.__size && stream.__size.width) || vw;
    var frameH = (settings && settings.height) || (stream.__size && stream.__size.height) || vh;
    var kx = frameW / vw;
    var ky = frameH / vh;
    var r = el.getBoundingClientRect();
    var x = Math.max(0, Math.round(r.left * kx));
    var y = Math.max(0, Math.round(r.top * ky));
    var w = Math.max(2, Math.round(r.width * kx));
    var h = Math.max(2, Math.round(r.height * ky));
    if (x + w > frameW) w = Math.max(2, frameW - x);
    if (y + h > frameH) h = Math.max(2, frameH - y);
    return { x: x, y: y, width: w, height: h, frameW: frameW, frameH: frameH };
  }

  function uint8(source) {
    if (!source) return null;
    if (source instanceof Uint8Array) return source;
    return new Uint8Array(source);
  }

  /** AAC-LC 的 AudioSpecificConfig（仅当编码器没给 decoderConfig.description 时兜底）。 */
  function aacAudioSpecificConfig(config) {
    var rates = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350];
    var rate = (config && config.sampleRate) || 48000;
    var channels = (config && config.numberOfChannels) || 2;
    var index = rates.indexOf(rate);
    if (index < 0) index = 3; // 48000
    return new Uint8Array([
      (2 << 3) | (index >> 1),
      ((index & 1) << 7) | (channels << 3)
    ]);
  }

  function hasAdts(data) {
    return data.length > 7 && data[0] === 0xFF && (data[1] & 0xF0) === 0xF0;
  }

  /* ------------------------------------------- 诊断浮层（Ctrl+Alt+D） */

  // 用户机器上不方便开 DevTools（一开就改变视口尺寸），所以把关键数据直接画在页面上。
  var diagPanel = document.getElementById('live-diag');
  var diagBody = document.getElementById('live-diag-body');
  var diagCopy = document.getElementById('live-diag-copy');
  var diagClose = document.getElementById('live-diag-close');

  function diagPad(v, n) {
    v = String(v);
    while (v.length < (n || 10)) v += ' ';
    return v;
  }

  function buildDiagText() {
    var lines = [];
    var size = currentCanvasSize();
    var frame = document.querySelector(cfg.iframeSelector || '#game');
    var doc = null;
    try { doc = frame && (frame.contentDocument || frame.contentWindow.document); } catch (e) { }
    var canvas = doc && doc.querySelector('canvas');
    var rect = canvas && canvas.getBoundingClientRect ? canvas.getBoundingClientRect() : null;
    var settings = (live && live.stream && live.stream.getVideoTracks()[0] && live.stream.getVideoTracks()[0].getSettings)
      ? live.stream.getVideoTracks()[0].getSettings() : null;
    var pv = previewPanel ? {
      hidden: previewPanel.hidden,
      maxed: previewMaxed()
    } : null;

    lines.push(diagPad('视口', 10) + window.innerWidth + '×' + window.innerHeight
      + '  @' + (window.devicePixelRatio || 1) + 'x'
      + (document.fullscreenElement ? '  [全屏 ' + document.fullscreenElement.tagName.toLowerCase() + ']' : '  [非全屏]'));
    lines.push(diagPad('屏幕', 10) + window.screen.width + '×' + window.screen.height
      + '  可用 ' + window.screen.availWidth + '×' + window.screen.availHeight);
    lines.push(diagPad('游戏 canvas', 10) + (canvas ? canvas.width + '×' + canvas.height : '未找到')
      + (rect ? '  CSS ' + Math.round(rect.width) + '×' + Math.round(rect.height) : ''));
    lines.push(diagPad('采集轨道', 10) + (settings && settings.width ? settings.width + '×' + settings.height : '—'));
    if (live && live.videoConfig) {
      lines.push(diagPad('实编码', 10) + live.videoConfig.width + '×' + live.videoConfig.height
        + '  ' + live.videoConfig.codec + '  ' + Math.round((live.videoConfig.bitrate || 0) / 1000) + ' kbps');
    } else {
      lines.push(diagPad('实编码', 10) + '—（未开播）');
    }
    if (size) {
      var p = limitsFor(selectedProviders());
      var prof = autoProfile(size.width, size.height, p);
      lines.push(diagPad('按源应推', 10) + prof.height + 'p  ' + prof.width + '×' + prof.height
        + '  ' + prof.bitrateKbps + ' kbps  （比例 ' + (size.width / size.height).toFixed(2) + ':1）');
    }
    lines.push(diagPad('悬浮条', 10) + (document.getElementById('live-fab') && !document.getElementById('live-fab').hidden
      ? document.getElementById('live-fab-text').textContent : '隐藏'));
    if (pv) lines.push(diagPad('预览', 10) + (pv.hidden ? '关闭' : (pv.maxed ? '放大/全屏' : '浮窗 ' + preview.mode)));
    lines.push(diagPad('UA', 10) + (navigator.userAgent || '').slice(0, 120));
    return lines.join('\n');
  }

  function refreshDiag() {
    if (!diagBody || !diagPanel || diagPanel.hidden) return;
    diagBody.textContent = buildDiagText();
  }

  function toggleDiag() {
    if (!diagPanel) return;
    diagPanel.hidden = !diagPanel.hidden;
    refreshDiag();
  }

  if (diagClose) diagClose.addEventListener('click', function () { diagPanel.hidden = true; });
  if (diagCopy) {
    diagCopy.addEventListener('click', function () {
      var text = buildDiagText();
      var done = function () { diagCopy.textContent = '已复制'; setTimeout(function () { diagCopy.textContent = '复制'; }, 1500); };
      try {
        if (navigator.clipboard && navigator.clipboard.writeText) navigator.clipboard.writeText(text).then(done, done);
        else { window.prompt('复制下面的内容：', text); }
      } catch (e) { window.prompt('复制下面的内容：', text); }
    });
  }
  setInterval(refreshDiag, 1000);

  /** Ctrl+Alt+D 开关诊断浮层（同时挂在顶层和游戏 iframe 上）。 */
  function diagHotkey(e) {
    if (e.ctrlKey && e.altKey && (e.code === 'KeyD' || e.key === 'D' || e.key === 'd')) {
      e.preventDefault();
      e.stopPropagation();
      toggleDiag();
    }
  }

  /* --------------------------------------------------------------- 推流 */

  // 上一次开播用的参数：弹窗里的密钥用完即清（不留 DOM），重开播要用这份副本。
  var lastStartParams = null;

  /**
   * 等服务端把上一个会话放掉再重开：limit 是「同一来源最多 N 路」，
   * 停流到服务端清理有几百毫秒延迟，立刻重开会收到「同一来源的推流数已达上限」。
   */
  function waitSessionsCleared(done) {
    var tries = 0;
    (function poll() {
      if (tries++ > 15) { done(); return; }      // 约 6 秒后放弃等待，让 start() 自己报错
      api('/live/api/sessions').then(function (data) {
        var n = data && data.sessions ? data.sessions.length : 0;
        if (!n) { done(); return; }
        setTimeout(poll, 400);
      }).catch(function () { setTimeout(poll, 400); });
    })();
  }

  /** 校验失败时把弹窗重新打开，否则 setMessage 写在关着的弹窗里，用户看不到原因。 */
  function ensureDialogOpen() {
    try {
      if (dialog && !dialog.open && dialog.showModal) dialog.showModal();
    } catch (e) { }
  }

  /**
   * 整页全屏（等价 F11）。必须在用户点击的手势里同步调用，否则浏览器会拒绝。
   * 顺手把播放壳切到 .full，否则全屏了壳还是 1180×820、游戏画面不会变大。
   */
  function requestPageFullscreen(silent) {
    if (document.fullscreenElement) return;
    var shellEl = document.querySelector(cfg.shellSelector || '#shell');
    var sizeBtn = document.getElementById('size');
    if (shellEl && !shellEl.classList.contains('full')) {
      shellEl.classList.add('full');
      if (sizeBtn) {
        sizeBtn.textContent = '小窗';
        sizeBtn.setAttribute('aria-pressed', 'true');
      }
    }
    try {
      var p = document.documentElement.requestFullscreen ? document.documentElement.requestFullscreen() : null;
      if (p && p.catch) {
        p.catch(function (e) { if (!silent) console.warn('[webmc-live] fullscreen denied:', e && e.message); });
      }
    } catch (e) {
      if (!silent) console.warn('[webmc-live] fullscreen threw:', e && e.message);
    }
  }

  async function start() {
    var mainProvider = provider();
    var providers = selectedProviders();
    var p = limitsFor(providers);
    var key = inputKey.value.trim();
    if (!key) {
      setMessage(mainProvider.keyLabel + '不能为空', true);
      ensureDialogOpen();
      return;
    }
    var extraTargets = [];
    if (providers.length > 1) {
      var secondProvider = providers[1];
      var key2 = inputKey2 ? inputKey2.value.trim() : '';
      if (!key2) {
        setMessage('第二个平台（' + secondProvider.name + '）的' + secondProvider.keyLabel + '不能为空，或把第二平台改成「不推」', true);
        ensureDialogOpen();
        return;
      }
      extraTargets.push({ provider: secondProvider.id, key: key2 });
    }
    startButton.disabled = true;
    setMessage('正在创建推流会话…');

    var size = currentCanvasSize();
    var auto = autoProfile(size ? size.width : 1280, size ? size.height : 720, p);
    var fps = auto.fps;
    var height = auto.height;
    var mode = selectMode.value;
    var canvasMode = mode === 'canvas' || !canTab;
    var hybrid = !canvasMode && mode === 'hybrid';
    var pageMode = !canvasMode && mode === 'page';
    // canvas 直采不包含音频；hybrid/page 用标签页音轨做声音。
    var wantAudio = canvasMode ? false : (hybrid || pageMode ? true : inputAudio.checked);
    // canvas 直采没有系统选择框，可以立刻进全屏（让浏览器标签栏/任务栏让出空间）。
    // 带 getDisplayMedia 的模式不行：「允许共享此标签页」弹框会让浏览器退出全屏，
    // 结果就是刚开始 1080p、一确认就掉 720p。那种模式交给悬浮条的「全屏」按钮。
    if (canvasMode) requestPageFullscreen();
    var stream = null; // 失败时要主动关掉，否则浏览器顶部会一直挂着「共享中」

    try {
      var created = await api('/live/api/sessions', {
        method: 'POST',
        body: JSON.stringify({
          targets: [{ provider: mainProvider.id, key: key }].concat(extraTargets),
          height: height,
          fps: fps,
          bitrateKbps: auto.bitrateKbps,
          audio: wantAudio
        })
      });
      lastStartParams = {
        mode: selectMode.value,
        provider: mainProvider.id,
        key: key,
        provider2: providers.length > 1 ? providers[1].id : '',
        key2: (inputKey2 && providers.length > 1) ? inputKey2.value.trim() : ''
      };
      inputKey.value = '';
      if (inputKey2) inputKey2.value = '';

      if (canvasMode) {
        setMessage('正在采集游戏画面…');
        stream = await captureCanvasStream(fps);
      } else if (hybrid) {
        // 画面：canvas（只含游戏区域）；声音：标签页音频（浏览器唯一能给到游戏声音的途径）。
        var canvasStream = await captureCanvasStream(fps);
        setMessage('请选择要共享音频的标签页（选当前标签页并勾选「分享标签页音频」）…');
        var tabStream = await navigator.mediaDevices.getDisplayMedia({
          video: { frameRate: fps, width: { max: 1920 }, height: { max: height } },
          audio: true,
          preferCurrentTab: true,
          selfBrowserSurface: 'include',
          surfaceSwitching: 'exclude',
          systemAudio: 'exclude'
        });
        var tabAudio = tabStream.getAudioTracks();
        tabStream.getVideoTracks().forEach(function (t) { try { t.stop(); } catch (e) { } });
        if (!tabAudio.length) {
          setMessage('浏览器没有给到标签页音频，本次直播只推游戏画面（无声音）。', true);
          wantAudio = false;
          stream = canvasStream;
        } else {
          stream = new MediaStream([canvasStream.getVideoTracks()[0]].concat(tabAudio));
          stream.__size = canvasStream.__size;
        }
      } else if (pageMode) {
        // 拍整个「播放壳」：游戏 + 工具栏，编码前按 shell 外接矩形裁剪，去掉页面背景。
        setMessage('请选择当前标签页，并勾选「分享标签页音频」…');
        stream = await navigator.mediaDevices.getDisplayMedia({
          video: { frameRate: fps },
          audio: true,
          preferCurrentTab: true,
          selfBrowserSurface: 'include',
          surfaceSwitching: 'exclude',
          systemAudio: 'exclude'
        });
        if (!stream.getAudioTracks().length) {
          setMessage('没有拿到标签页音频，本次直播只推画面。', true);
          wantAudio = false;
        }
        var shellEl = document.querySelector(cfg.shellSelector || '#shell');
        if (!shellEl) {
          throw new Error('找不到播放壳容器（' + (cfg.shellSelector || '#shell') + '）');
        }
        stream.__crop = shellEl;
      } else {
        setMessage('请选择要直播的标签页（勾选「分享音频」以带上游戏声音）…');
        stream = await navigator.mediaDevices.getDisplayMedia({
          video: { frameRate: fps, width: { max: 1920 }, height: { max: height } },
          audio: wantAudio,
          preferCurrentTab: true,
          selfBrowserSurface: 'include',
          surfaceSwitching: 'exclude',
          systemAudio: 'exclude'
        });
      }

      if (!canvasMode) requestPageFullscreen(true);   // 选择框关掉后能进就进，进不去靠悬浮条按钮
      await beginPush(created, stream, wantAudio);
    } catch (e) {
      if (stream) {
        try { stream.getTracks().forEach(function (t) { t.stop(); }); } catch (e2) { }
      }
      startButton.disabled = false;
      setMessage(errorText(e), true);
      ensureDialogOpen();
      if (live) stop('启动失败');
    }
  }

  async function beginPush(created, stream, wantAudio) {
    var track = stream.getVideoTracks()[0];
    if (!track) throw new Error('没有拿到画面轨道');
    var settings = track.getSettings ? track.getSettings() : {};
    var fallback = stream.__size || {};
    var srcW = settings.width || fallback.width || 1280;
    var srcH = settings.height || fallback.height || 720;

    var cropEl = stream.__crop || null;
    if (cropEl) {
      var crop = cropRect(cropEl, settings, stream);
      srcW = crop.width;
      srcH = crop.height;
    }

    var p = provider();
    var auto = autoProfile(srcW, srcH, p);
    var encW = auto.width;
    var encH = auto.height;
    var bitrateUsed = auto.bitrateKbps;

    var picked = await pickVideo(encW, encH, auto.fps, bitrateUsed);
    if (!picked) {
      throw new Error('该浏览器无法编码 H.264（WebCodecs 全部分辨率均不支持）：请升级 Chrome/Edge；'
        + 'Windows N 版需先安装「媒体功能包」');
    }
    var videoConfig = picked.config;
    encW = picked.width;
    encH = picked.height;
    if (picked.downgraded) setMessage('浏览器不支该分辨率，已自动降到 ' + encH + 'p。', false);
    var audioTrack = stream.getAudioTracks()[0] || null;
    var audioConfig = wantAudio && audioTrack ? await pickAudioConfig(audioTrack) : null;
    if (wantAudio && !audioConfig) setMessage('浏览器没有可用的 AAC 编码器，本次直播只推画面（无声音）。', true);

    var ws = new WebSocket((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + created.ingestPath);
    ws.binaryType = 'arraybuffer';

    live = {
      id: created.id,
      state: 'connecting',
      ws: ws,
      stream: stream,
      encoders: [],
      canvas: null,
      ctx: null,
      videoConfig: videoConfig,
      audioConfig: audioConfig,
      encodeTag: encH + 'p',
      bitrateUsed: bitrateUsed,
      auto: { minKbps: auto.minKbps, maxKbps: auto.maxKbps, targetKbps: auto.bitrateKbps, fps: auto.fps },
      lastReconfigureAt: 0,
      startedAt: Date.now(),
      bytes: 0,
      dropped: 0,
      pending: [],
      pendingBytes: 0,
      videoSeqSent: false,
      audioSeqSent: false,
      metaSent: false,
      avcC: null,
      asc: null,
      lastKeyTs: -1e9,
      stopReason: null,
      timer: 0,
      tierChangePending: null
    };
    syncPreviewMode();          // 开播 → 预览自动从「仅采集」切到「编码后画质」

    // 等服务端「平台连接成功」再开始发数据，避免连接期间把缓冲撑满
    var pumped = false;
    function startPump() {
      if (pumped) return;
      pumped = true;
      if (live.pumpTimeout) { clearTimeout(live.pumpTimeout); live.pumpTimeout = 0; }
      pump(videoConfig, audioConfig, encW, encH, auto.fps, stream.__crop || null);
    }
    ws.onopen = function () {
      setMessage('已连接服务端，正在等待平台确认（最多 20 秒）…');
      live.pumpTimeout = setTimeout(function () {
        if (!pumped) fail('平台连接超时（串流密钥错误或网络不通）');
      }, 20000);
    };
    ws.onmessage = function (event) {
      if (typeof event.data !== 'string') return;
      var stats;
      try { stats = JSON.parse(event.data); } catch (e) { return; }
      if (stats.type === 'ready' || stats.state === 'live') startPump();
      onStats(stats);
    };
    ws.onerror = function () { fail('与服务端的连接出错'); };
    ws.onclose = function () {
      if (live && live.state === 'live') fail('推流连接已断开');
    };

    live.timer = setInterval(flush, 120);
    if (inputHidebar.checked && shell) shell.classList.add('live-hidebar');
    fab.hidden = false;
    fabText.textContent = '正在连接…';
    button.classList.add('live-on');
    updateFabTitle(encH + 'p', bitrateUsed);
    startButton.disabled = false;
    closeDialog();

    track.onended = function () { stop('您停止了屏幕共享'); };
    // 混合模式下画面来自 canvas，用户停止共享时只会结束音轨，也要跟着停。
    stream.getAudioTracks().forEach(function (t) {
      t.onended = function () { stop('标签页音频共享已停止'); };
    });
  }

  function pump(videoConfig, audioConfig, width, height, fps, cropEl) {
    var state = live;
    var videoBase = -1;
    var audioBase = -1;

    /* ---- 视频编码器 ---- */
    function onVideoOutput(chunk, meta) {
      state.videoOutputs = (state.videoOutputs || 0) + 1;
      if (meta && meta.decoderConfig) {
        state.decoderConfig = meta.decoderConfig;
        if (meta.decoderConfig.description) state.avcC = uint8(meta.decoderConfig.description);
      }
      var data = new Uint8Array(chunk.byteLength);
      chunk.copyTo(data);
      if (!state.avcC) {
        state.noConfig = (state.noConfig || 0) + 1;
        if (state.noConfig === 90) fail('编码器没有返回 AVC 配置，无法封装 FLV');
        return;
      }
      state.noConfig = 0;
      var ts = videoBase > 0 ? Math.max(0, Math.round((chunk.timestamp - videoBase) / 1000)) : 0;
      if (!state.videoSeqSent) {
        state.videoSeqSent = true;
        state.pending.push(flvTag(9, 0, concat([new Uint8Array([0x17, 0, 0, 0, 0]), state.avcC])));
        maybeSendMetadata();
      }
      feedPreviewVideo(chunk, state.decoderConfig, data);
      var key = chunk.type === 'key';
      state.pending.push(flvTag(9, ts, concat([new Uint8Array([key ? 0x17 : 0x27, 0x01, 0, 0, 0]), data])));
      state.pendingBytes += data.length;
      if (state.pendingBytes >= 32768) flush();
    }

    function createVideoEncoder(config) {
      state.decoderConfig = null;
      var enc = new VideoEncoder({
        output: onVideoOutput,
        error: function (e) { fail('视频编码失败：' + e.message); }
      });
      enc.configure(config);
      state.encoders.push(enc);
      state.videoEncoder = enc;
      return enc;
    }

    createVideoEncoder(videoConfig);

    /* ---- 音频编码器（可选；无 AAC 编码器则不推声音） ---- */
    var audioEncoder = null;
    if (audioConfig) {
      audioEncoder = new AudioEncoder({
        output: function (chunk, meta) {
          if (meta && meta.decoderConfig && meta.decoderConfig.description) {
            state.asc = uint8(meta.decoderConfig.description);
          }
          var data = new Uint8Array(chunk.byteLength);
          chunk.copyTo(data);
          if (hasAdts(data)) data = data.subarray(7);
          if (!state.asc) state.asc = aacAudioSpecificConfig(live && live.audioConfig);
          var ts = audioBase > 0 ? Math.max(0, Math.round((chunk.timestamp - audioBase) / 1000)) : 0;
          if (!state.audioSeqSent) {
            state.audioSeqSent = true;
            state.pending.push(flvTag(8, 0, concat([new Uint8Array([0xAF, 0x00]), state.asc])));
            maybeSendMetadata();
          }
          state.pending.push(flvTag(8, ts, concat([new Uint8Array([0xAF, 0x01]), data])));
          state.pendingBytes += data.length;
          if (state.pendingBytes >= 32768) flush();
        },
        // 音频编码出错不应该把整场直播打断：关掉音频，继续推画面。
        error: function (e) {
          console.warn('[webmc-live] audio encoder error, disable audio:', e && e.message);
          setMessage('音频编码失败，已改为只推画面：' + (e && e.message), true);
          try { audioEncoder.close(); } catch (e2) { }
          audioEncoder = null;
          live && (live.audioConfig = null);
        }
      });
      try { audioEncoder.configure(audioConfig); } catch (e) {
        console.warn('[webmc-live] audio configure failed:', e && e.message);
        setMessage('音频编码初始化失败，本次直播只推画面。', true);
        try { audioEncoder.close(); } catch (e2) { }
        audioEncoder = null;
      }
      if (audioEncoder) state.encoders.push(audioEncoder);
    }

    /* ---- 画面：MediaStreamTrackProcessor（无则退回 <video> + rVFC） ---- */
    var videoTrack = state.stream.getVideoTracks()[0];

    var reconfiguring = false;
    /**
     * 中途改分辨率 = 换 SPS/PPS + 关键帧。YouTube / B 站的转码链路对此很敏感：
     * 实测 1080p → 720p 之后播放端直接变成彩条 + 灰块的失步画面（整场废掉）。
     * 所以默认**整场固定分辨率**，源尺寸变了只提示并给出「重开」按钮。
     */
    var MID_STREAM_RESIZE = false;

    /**
     * 画面尺寸变化（例如用户把游戏全屏）时，按新尺寸重新选档并重配编码器。
     * 必须重新选 codec（1080p 需要 level 4.0），并重发 AVC 序列头，否则解码器还按老参数解。
     */
    function maybeReconfigure(srcW, srcH) {
      if (reconfiguring || !state.videoEncoder || !srcW || !srcH) return;
      // 预览全屏/放大期间视口可能变化（浏览器 UI 消失、shell 尺寸变化），这不是用户在调画面，
      // 编码档位不要跟着跳。
      if (previewMaxed()) return;
      var now = Date.now();
      if (now - state.lastReconfigureAt < 8000) return;
      var limits = provider();
      var desired = autoProfile(srcW, srcH, limits);
      var aspectNow = width / height;
      var aspectNew = desired.width / desired.height;
      var aspectChanged = Math.abs(aspectNow - aspectNew) / aspectNew > 0.02;
      if (desired.height === height && !aspectChanged) {
        if (live && live.tierChangePending) live.tierChangePending = null;
        return;
      }
      if (!MID_STREAM_RESIZE) {
        // 只有「变大」才提示重开（升档有意义）；变小就保持原档 + 等比缩放留黑边（Esc 退出全屏属于这种）
        if (desired.height > height) {
          if (live && (!live.tierChangePending || live.tierChangePending.height !== desired.height)) {
            live.tierChangePending = { width: desired.width, height: desired.height };
            console.info('[webmc-live] 源变大 → 现在可推 ' + desired.height + 'p；'
              + '中途改分辨率会让平台解码失步，请点悬浮条「重开」');
          }
        } else if (live && live.tierChangePending) {
          live.tierChangePending = null;
        }
        return;
      }
      // 只在明显变化时动（升档，或降两档以上），避免抖
      if (desired.height < height && (height - desired.height) < 360) return;
      reconfiguring = true;
      pickVideo(desired.width, desired.height, desired.fps, desired.bitrateKbps).then(function (picked) {
        reconfiguring = false;
        if (!picked || !state.videoEncoder) return;
        try {
          state.videoConfig = picked.config;
          var oldEncoder = state.videoEncoder;
          state.videoEncoder = null;
          try { oldEncoder && oldEncoder.close(); } catch (e2) { }
          state.avcC = null;
          state.videoSeqSent = false; // 让新的编码器重新给出序列头
          state.lastKeyTs = -1e9;
          createVideoEncoder(picked.config);
          width = picked.width;
          height = picked.height;
          state.encodeTag = picked.height + 'p';
          state.bitrateUsed = desired.bitrateKbps;
          state.auto = { minKbps: desired.minKbps, maxKbps: desired.maxKbps, targetKbps: desired.bitrateKbps, fps: desired.fps };
          state.lastReconfigureAt = Date.now();
          console.info('[webmc-live] reconfigure ->', picked.width + 'x' + picked.height, desired.bitrateKbps + 'kbps');
        } catch (e) {
          console.warn('[webmc-live] reconfigure failed:', e && e.message);
        }
      }).catch(function (e) {
        reconfiguring = false;
        console.warn('[webmc-live] reconfigure pick failed:', e && e.message);
      });
    }

    /**
     * 码率自适应：连续卡顿才降，持续稳定才升，范围限制在平台建议区间。
     * 开播前 10 秒是启动洪峰（关键帧+序列头），不参与判断。
     */
    var slowChecks = 0;
    var okChecks = 0;
    /** 每 3 秒：先看画面是否变大/变小（全屏切换），再决定是否调码率。 */
    function tick() {
      try { pollSourceSize(); } catch (e) { }
      adaptBitrate();
    }
    function pollSourceSize() {
      var t = state.stream && state.stream.getVideoTracks()[0];
      var settings = t && t.getSettings ? t.getSettings() : null;
      if (settings) state.lastSettings = settings;
      if (cropEl && settings) {
        var rect = cropRect(cropEl, settings, state.stream);
        maybeReconfigure(rect.width, rect.height);
        return;
      }
      // canvas 直采时直接读 DOM 里的 canvas 尺寸，比 track.getSettings() 更及时可靠
      // （游戏切全屏后 canvas 会立刻变大，但轨道 settings 可能要等下一帧）。
      var c = currentCanvasSize();
      if (c && c.width && c.height) {
        maybeReconfigure(c.width, c.height);
        return;
      }
      if (settings && settings.width && settings.height) maybeReconfigure(settings.width, settings.height);
    }
    function adaptBitrate() {
      if (!state.videoEncoder || !state.auto) return;
      if (Date.now() - (state.startedAt || 0) < 10000) return;
      var enc = state.videoEncoder;
      // 只看「发不出去」：编码队列高是客户端 CPU 问题，降码率没用，别乱降。
      var backed = !!(state.ws && state.ws.bufferedAmount > 2 * 1024 * 1024);
      var current = state.bitrateUsed || state.auto.targetKbps;
      var next = current;
      if (backed) {
        slowChecks++;
        okChecks = 0;
        if (slowChecks < 2) return; // 连续两次才降
        next = Math.max(state.auto.minKbps, Math.round(current * 0.8));
      } else {
        slowChecks = 0;
        okChecks++;
        if (okChecks < 5) return; // 持续 15 秒稳定才升
        next = Math.min(state.auto.targetKbps, Math.round(current * 1.1));
      }
      if (next === current) return;
      try {
        state.videoConfig = Object.assign({}, state.videoConfig, { bitrate: next * 1000 });
        enc.configure(state.videoConfig);
        state.bitrateUsed = next;
        console.info('[webmc-live] bitrate ->', next + 'kbps');
      } catch (e) { }
    }

    function encodeFrame(source, timestamp) {
      if (live !== state) { source.close(); return; }
      if (state.pendingBytes > 2 * 1024 * 1024) { // 上行跟不上，丢帧（不动关键帧节奏）
        state.dropped++;
        source.close();
        return;
      }
      if (videoBase < 0) videoBase = timestamp;
      var rel = timestamp - videoBase;
      var key = state.lastKeyTs < 0 || rel - state.lastKeyTs >= 2000;
      if (key) state.lastKeyTs = rel;
      var target = source;
      try {
        var needCanvas = !!cropEl || source.width !== width || source.height !== height;
        if (needCanvas) {
          if (!state.canvas) {
            state.canvas = new OffscreenCanvas(width, height);
            state.ctx = state.canvas.getContext('2d', { alpha: false, desynchronized: true });
          }
          if (cropEl) {
            // 只画「播放壳」这一块：游戏 + 工具栏
            var rect = cropRect(cropEl, state.lastSettings || {}, state.stream);
            maybeReconfigure(rect.width, rect.height);
            var sRatio = Math.min(width / rect.width, height / rect.height);
            var dW = Math.max(2, Math.round(rect.width * sRatio));
            var dH = Math.max(2, Math.round(rect.height * sRatio));
            var dX = Math.round((width - dW) / 2);
            var dY = Math.round((height - dH) / 2);
            if (dX > 0 || dY > 0) {
              state.ctx.fillStyle = '#000';
              state.ctx.fillRect(0, 0, width, height);
            }
            state.ctx.drawImage(source, rect.x, rect.y,
              Math.max(2, rect.width), Math.max(2, rect.height), dX, dY, dW, dH);
          } else {
            // 源尺寸 ≠ 编码尺寸（Esc 退出全屏 / 改窗口）时等比缩放 + 上下黑边，
            // 不要直接拉伸，否则画面会被压扁。
            var fit = Math.min(width / source.width, height / source.height);
            var fW = Math.max(2, Math.round(source.width * fit));
            var fH = Math.max(2, Math.round(source.height * fit));
            var fx = Math.round((width - fW) / 2);
            var fy = Math.round((height - fH) / 2);
            state.ctx.fillStyle = '#000';
            state.ctx.fillRect(0, 0, width, height);
            state.ctx.drawImage(source, fx, fy, fW, fH);
          }
          target = new VideoFrame(state.canvas, { timestamp: timestamp });
          source.close();
        }
        if (!state.videoEncoder) return;
        state.videoEncoder.encode(target, { keyFrame: key });
      } catch (e) {
        /* 编码器已关闭时忽略 */
      } finally {
        try { target.close(); } catch (e) { /* ignore */ }
      }
    }

    if (window.MediaStreamTrackProcessor) {
      var processor = new MediaStreamTrackProcessor({ track: videoTrack });
      var reader = processor.readable.getReader();
      (async function loop() {
        while (live === state) {
          var result;
          try { result = await reader.read(); } catch (e) { break; }
          if (result.done) break;
          encodeFrame(result.value, result.value.timestamp);
        }
        try { reader.cancel(); } catch (e) { /* ignore */ }
      })();
    } else {
      var video = document.createElement('video');
      video.muted = true;
      video.playsInline = true;
      video.srcObject = new MediaStream([videoTrack]);
      video.play().catch(function () {});
      var lastTs = 0;
      var onFrame = function (now, meta) {
        if (live !== state) return;
        var ts = Math.round((meta ? meta.mediaTime : now / 1000) * 1e6);
        if (ts <= lastTs) { video.requestVideoFrameCallback(onFrame); return; }
        lastTs = ts;
        encodeFrame(new VideoFrame(video, { timestamp: ts }), ts);
        video.requestVideoFrameCallback(onFrame);
      };
      if (video.requestVideoFrameCallback) video.requestVideoFrameCallback(onFrame);
    }

    setInterval(tick, 3000);

    /* ---- 声音 ---- */
    if (audioEncoder) {
      var audioTrack = state.stream.getAudioTracks()[0];
      if (audioTrack && window.MediaStreamTrackProcessor) {
        var aProcessor = new MediaStreamTrackProcessor({ track: audioTrack });
        var aReader = aProcessor.readable.getReader();
        (async function loopAudio() {
          while (live === state) {
            var result;
            try { result = await aReader.read(); } catch (e) { break; }
            if (result.done) break;
            var data = result.value;
            if (audioBase < 0) audioBase = data.timestamp;
            try { audioEncoder.encode(data); } catch (e) { /* ignore */ }
            data.close();
          }
        })();
      }
    }
  }

  function maybeSendMetadata() {
    if (!live || live.metaSent) return;
    if (!live.videoSeqSent) return;
    if (live.audioConfig && !live.audioSeqSent) return;
    live.metaSent = true;
    var width = live.videoConfig.width;
    var height = live.videoConfig.height;
    live.pending.unshift(metadataTag(width, height, live.videoConfig.framerate || 30, !!live.audioConfig));
  }

  function flush() {
    if (!live) return;
    var ws = live.ws;
    if (!ws || ws.readyState !== 1 || !live.pending.length) return;
    if (ws.bufferedAmount > 4 * 1024 * 1024) return; // 让客户端先消化，下一轮再发
    var payload = concat(live.pending);
    live.pending = [];
    live.pendingBytes = 0;
    live.bytes += payload.length;
    try { ws.send(payload); } catch (e) { fail('发送数据失败：' + e.message); }
  }

  function onStats(stats) {
    if (!live || stats.id !== live.id) return;
    if (stats.state === 'live') {
      // 刚开流：共享选择框 / 全屏都抢过焦点，把键盘还给客户端，否则游戏收不到按键
      if (live.state !== 'live') setTimeout(focusGame, 0);
      live.state = 'live';
      fabText.textContent = (live.encodeTag ? live.encodeTag + ' · ' : '') + formatDuration(stats.uptimeMs) + ' · ' + stats.kbps + ' kbps';
      if (fabFull) fabFull.hidden = !!document.fullscreenElement;
      if (fabRestart) {
        fabRestart.hidden = !live.tierChangePending;
        if (live.tierChangePending) fabRestart.textContent = '用 ' + live.tierChangePending.height + 'p 重开';
      }
      updateFabTitle(live.encodeTag, stats.kbps);
      setMessage('推流中：' + formatDuration(stats.uptimeMs) + ' · ' + stats.kbps + ' kbps');
    } else if (stats.state === 'failed') {
      fail(stats.error || '推流失败');
    } else if (stats.state === 'stopped') {
      stop(stats.error || '推流已停止');
    }
  }

  function formatDuration(ms) {
    var total = Math.floor((ms || 0) / 1000);
    var h = Math.floor(total / 3600);
    var m = Math.floor((total % 3600) / 60);
    var s = total % 60;
    return (h > 0 ? h + ':' : '') + (m < 10 && h > 0 ? '0' : '') + m + ':' + (s < 10 ? '0' : '') + s;
  }

  function fail(text) {
    console.error('[webmc-live] fail:', text);
    setMessage(text, true);
    stop(text);
    // 失败时把弹窗拉回来，否则用户只看到「什么都没发生」
    if (dialog && !dialog.open && !live) {
      try { dialog.showModal(); } catch (e) { }
    }
  }

  function stop(reason) {
    if (!live) return;
    var state = live;
    live = null;
    console.warn('[webmc-live] stop:', reason || '(no reason)', 'wsState=' + (state.ws && state.ws.readyState));
    clearInterval(state.timer);
    if (state.pumpTimeout) clearTimeout(state.pumpTimeout);
    try {
      if (state.ws && state.ws.readyState === 1 && reason) {
        state.ws.send(JSON.stringify({ type: 'stop', reason: reason }));
      }
    } catch (e) { }
    try { state.ws && state.ws.close(); } catch (e) { /* ignore */ }
    state.encoders.forEach(function (encoder) {
      try { encoder.flush(); } catch (e) { /* ignore */ }
      try { encoder.close(); } catch (e) { /* ignore */ }
    });
    state.stream.getTracks().forEach(function (track) { try { track.stop(); } catch (e) {} });
    if (shell) shell.classList.remove('live-hidebar');
    syncPreviewMode();          // 停播 → 预览自动切回「仅采集」，不用手动重开
    fab.hidden = true;
    button.classList.remove('live-on');
    startButton.disabled = false;
    if (reason) setMessage(reason, false);
    focusGame();
  }

  function errorText(e) {
    if (!e) return '未知错误';
    if (e.name === 'NotAllowedError') return '您取消了屏幕共享，未开始推流。';
    if (e.name === 'NotSupportedError') return '当前浏览器不支持所需的采集能力，请使用 Chrome / Edge。';
    return e.message || String(e);
  }

  async function api(path, options) {
    options = options || {};
    var headers = options.headers || {};
    headers['Content-Type'] = 'application/json';
    if (token) headers['X-Live-Token'] = token;
    var response = await fetch(path, {
      method: options.method || 'GET',
      headers: headers,
      body: options.body,
      credentials: 'same-origin'
    });
    var text = await response.text();
    var data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = null; }
    if (!response.ok) {
      var error = new Error((data && data.error) || ('请求失败（' + response.status + '）'));
      error.name = response.status === 401 ? 'Unauthorized' : 'HttpError';
      throw error;
    }
    return data;
  }

  /* --------------------------------------------------------------- 事件 */

  button.addEventListener('click', openDialog);
  document.getElementById('live-close').addEventListener('click', closeDialog);
  document.getElementById('live-cancel').addEventListener('click', closeDialog);
  selectProvider.addEventListener('change', refreshLimits);
  if (selectProvider2) selectProvider2.addEventListener('change', refreshLimits);
  selectMode.addEventListener('change', syncMode);
  form.addEventListener('submit', function (event) {
    event.preventDefault();
    start();
  });
  document.getElementById('live-fab-stop').addEventListener('click', function () { stop('已停止直播'); });
  // 屏幕共享的「允许共享此标签页」弹框会让浏览器退出全屏，而之后浏览器又在页面顶部
  // 强制加一条「正在共享此标签页」的条子；这时只能靠用户再点一次（点击手势才允许全屏）。
  var fabFull = document.getElementById('live-fab-full');
  if (fabFull) fabFull.addEventListener('click', function () { requestPageFullscreen(); focusGame(); });
  // 源尺寸变了（比如刚进了全屏）→ 允许一键按新档位重开一场
  var fabRestart = document.getElementById('live-fab-restart');
  if (fabRestart) {
    fabRestart.addEventListener('click', function () {
      var params = lastStartParams;
      if (!params) { ensureDialogOpen(); return; }
      var tag = (live && live.tierChangePending) ? live.tierChangePending.height + 'p' : '';
      // 把参数写回弹窗控件，start() 才能照常走校验
      try {
        selectMode.value = params.mode;
        selectMode.dispatchEvent(new Event('change'));
        selectProvider.value = params.provider;
        selectProvider.dispatchEvent(new Event('change'));
        if (selectProvider2) {
          selectProvider2.value = params.provider2 || '';
          selectProvider2.dispatchEvent(new Event('change'));
        }
      } catch (e) { }
      inputKey.value = params.key || '';
      if (inputKey2) inputKey2.value = params.key2 || '';
      stop('按新分辨率重开');
      waitSessionsCleared(function () {
        start();
        if (tag) setMessage('已按 ' + tag + ' 重新开播');
      });
      focusGame();
    });
  }
  dialog.addEventListener('cancel', function (event) { event.preventDefault(); closeDialog(); });
  window.addEventListener('beforeunload', function (event) {
    if (!live) return;
    event.preventDefault();
    event.returnValue = '';
  });

  // 排障钩子：控制台执行 __webmcLiveDebug() 可看当前推流内部状态
  window.__webmcLiveDebug = function () {
    if (!live) return { live: false };
    return {
      live: true, state: live.state, bytes: live.bytes, dropped: live.dropped,
      pendingBytes: live.pendingBytes, encoders: live.encoders.length,
      videoSeqSent: live.videoSeqSent, audioSeqSent: live.audioSeqSent,
      preview: { hidden: !!(previewPanel && previewPanel.hidden), mode: preview.mode, calls: preview.calls || 0, outs: live.videoOutputs || 0, frames: preview.frames, fps: preview.fps, decoder: preview.decoder ? preview.decoder.state : null, descKey: preview.descKey },
      encode: live.videoConfig ? { codec: live.videoConfig.codec, width: live.videoConfig.width, height: live.videoConfig.height, bitrate: live.videoConfig.bitrate } : null,
      metaSent: live.metaSent, avcC: !!live.avcC, noConfig: live.noConfig || 0,
      wsState: live.ws && live.ws.readyState, buffered: live.ws && live.ws.bufferedAmount,
      // 分辨率排查用：源头到底多大（canvas / 轨道 / 裁剪框）
      viewport: window.innerWidth + 'x' + window.innerHeight + ' @' + (window.devicePixelRatio || 1) + 'x'
        + (document.fullscreenElement ? ' (fullscreen)' : ''),
      source: (function () {
        var t = live.stream && live.stream.getVideoTracks()[0];
        var st = t && t.getSettings ? t.getSettings() : null;
        return {
          canvas: currentCanvasSize(),
          track: st ? { width: st.width, height: st.height } : null,
          encoded: live.videoConfig ? { width: live.videoConfig.width, height: live.videoConfig.height } : null
        };
      })()
    };
  };

  fillProviders();
  refreshLimits();
  syncMode();
  button.hidden = false;
})();
