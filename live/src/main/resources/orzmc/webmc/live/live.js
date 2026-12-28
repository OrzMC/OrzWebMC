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
  // 自己的按钮打上标记，样式不再依赖宿主 .bar-button / .live 类名
  if (button) button.classList.add('live-launch');
  var dialog = document.getElementById('live-dialog');
  var form = document.getElementById('live-form');
  var fab = document.getElementById('live-fab');
  if (!cfg || !cfg.providers || !cfg.providers.length || !button || !dialog || !form) return;

  /**
   * 文案：默认中文；宿主可传 cfg.i18n = { 'key': '文字' } 覆盖（缺的键回落到默认）。
   * HTML 里用 data-i18n / data-i18n-ph 标注；JS 里的固定文案用 t('key')。
   */
  var I18N_DEFAULTS = {
    'dialog.start': '开始直播',
    'label.provider': '平台',
    'label.provider2': '再推一个平台',
    'label.audio': '带上游戏声音',
    'btn.diag': '诊断',
    'btn.cancel': '取消',
    'btn.copy': '复制',
    'btn.stop': '停止',
    'btn.fullscreen': '全屏',
    'btn.windowed': '小窗',
    'fab.live': '直播中',
    'diag.title': '直播诊断',
    'diag.thumb': '编码器实际收到的画面（1 秒刷新）',
    'auth.title': '需要直播访问凭据',
    'auth.desc': '当前页面没有直播访问权限。请输入管理员提供的直播访问凭据后继续。',
    'auth.label': '直播访问凭据',
    'auth.placeholder': '粘贴访问凭据',
    'auth.submit': '验证并继续',
    'auth.need': '需要直播访问凭据后才能使用直播功能',
    'auth.checking': '正在验证…',
    'auth.invalid': '凭据不正确，请重新输入',
    'auth.empty': '请输入直播访问凭据',
    'msg.creating': '正在创建推流会话…',
    'msg.capturing': '正在采集游戏画面…',
    'msg.pickTab': '请选择要共享音频的标签页（选当前标签页并勾选「分享标签页音频」）…',
    'msg.connecting': '已连接服务端，正在等待平台确认（最多 20 秒）…',
    'msg.live': '推流中：',
    'msg.stopped': '已停止直播',
    'msg.noAudio': '浏览器没有给到标签页音频，本次直播只推画面（无声音）。',
    'msg.fullscreenDenied': '浏览器拒绝了全屏请求，请按 F11 或点工具栏「全屏」',
  };
  var I18N = Object.assign({}, I18N_DEFAULTS, cfg.i18n || {});
  function t(key, fallback) {
    var v = I18N[key];
    if (v != null) return v;
    return fallback == null ? key : fallback;
  }
  function applyI18n() {
    Array.prototype.forEach.call(document.querySelectorAll('[data-i18n]'), function (el) {
      var v = I18N[el.getAttribute('data-i18n')];
      if (v != null) el.textContent = v;
    });
    Array.prototype.forEach.call(document.querySelectorAll('[data-i18n-ph]'), function (el) {
      var v = I18N[el.getAttribute('data-i18n-ph')];
      if (v != null) el.placeholder = v;
    });
  }

  function readStoredToken() {
    try { return sessionStorage.getItem('webmcLiveToken') || ''; } catch (e) { return ''; }
  }
  function storeToken(value) {
    try {
      if (value) sessionStorage.setItem('webmcLiveToken', value);
      else sessionStorage.removeItem('webmcLiveToken');
    } catch (e) { }
  }
  // 令牌：配置优先，其次 URL 的 ?token=（访问令牌），再次本会话内已通过验证的直播凭据
  var token = cfg.token || new URLSearchParams(location.search).get('token') || readStoredToken() || '';
  // API 前缀：反代到子路径时可改
  var API_BASE = cfg.apiBase || '/live';
  var selectProvider = document.getElementById('live-provider');
  var selectProvider2 = document.getElementById('live-provider2');
  var inputKey2 = document.getElementById('live-key2');
  var key2Field = document.getElementById('live-key2-field');
  var labelKey2 = document.getElementById('live-key2-label');
  var modeHint = document.getElementById('live-mode-hint');
  var inputKey = document.getElementById('live-key');
  var labelKey = document.getElementById('live-key-label');
  var autoSummary = document.getElementById('live-auto-summary');
  var inputAudio = document.getElementById('live-audio');
  var message = document.getElementById('live-message');
  var startButton = document.getElementById('live-start');
  var fabText = document.getElementById('live-fab-text');
  var authDialog = document.getElementById('live-auth-dialog');
  var authForm = document.getElementById('live-auth-form');
  var authInput = document.getElementById('live-auth-token');
  var authMessage = document.getElementById('live-auth-message');
  var authSubmit = document.getElementById('live-auth-submit');
  var shell = document.querySelector(cfg.shellSelector || '#shell');
  var frame = document.querySelector(cfg.iframeSelector || '#game');

  var live = null;          // 当前推流状态
  var pendingReplaceId = null;  // 重开时要顶掉的旧会话 id
  var authorizedToken = '';     // 本次会话内已验证通过的直播凭据

  /* ---- 7×24 自愈状态 ---- */
  // wantLive：用户希望保持在播。只有它为 true 时，连接断开才自动重连（用户主动停止时置 false）。
  var wantLive = false;
  // keepStream：连接断开后保留下来的采集轨道。轨道不能 stop —— 一旦 stop，浏览器会要求用户
  // 再点一次「共享」才能重新采集，自动重连就没意义了。
  var keepStream = null;
  var resumeAttempt = 0;
  var resumeTimer = 0;
  var lastWantAudio = false;
  var wakeLock = null;
  // 浏览器侧事件（切后台/断线/重连/编码器错误…）。一边报给服务端落日志，一边留在本地给诊断面板看。
  var eventLog = [];

  // 断线期间产生的事件先攒着，重连成功后补报（ws-lost / reconnect-attempt 这类事件必然发生在 WS 已死时）
  var pendingReports = [];

  function report(event, detail) {
    var line = { t: Date.now(), event: event, detail: detail || '' };
    eventLog.push(line);
    if (eventLog.length > 80) eventLog.shift();
    var msg = { type: 'log', event: event, detail: String(detail || '').slice(0, 180) };
    var sent = false;
    try {
      if (live && live.ws && live.ws.readyState === 1) { live.ws.send(JSON.stringify(msg)); sent = true; }
    } catch (e) { /* 上报失败不影响推流 */ }
    if (!sent) {
      pendingReports.push(msg);
      if (pendingReports.length > 40) pendingReports.shift();
    }
    return line;
  }

  /** 重连后把断线期间攒的事件补报给服务端，让日志里能看到完整时间线。 */
  function flushReports() {
    if (!live || !live.ws || live.ws.readyState !== 1 || !pendingReports.length) return;
    var batch = pendingReports;
    pendingReports = [];
    batch.forEach(function (msg) {
      try { live.ws.send(JSON.stringify(msg)); } catch (e) { /* ignore */ }
    });
  }

  function formatClock(ts) {
    var d = new Date(ts);
    function p(n) { return (n < 10 ? '0' : '') + n; }
    return p(d.getHours()) + ':' + p(d.getMinutes()) + ':' + p(d.getSeconds());
  }
  var forceOutputHeight = 0;    // 编码实测跟不上时，下次开播强制用这个高度
  // 排查用：?liveHeight=720 强制编码高度；?liveCodec=avc1.4d4028 强制 codec
  var urlParams = new URLSearchParams(location.search);
  var debugHeight = Number(urlParams.get('liveHeight')) || 0;
  var autoDownscaled = false;   // 本次页面会话是否已自动降过档（避免来回跳）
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
  function recommendedBitrate(height, fps, max, providerId) {
    var rec;
    if (height >= 1080) {
      // YouTube Studio 对 1080p30 明确建议 6800 kbps（官方表 4500–9000）；B 站 1080p 建议 4000–6000
      // X 的 Live Studio 明确推荐 1080p30 → 9.0 Mbps；YouTube 是 6800；B 站 6000
      rec = fps >= 60 ? (providerId === 'bilibili' ? 8000 : 9000)
        : (providerId === 'bilibili' ? 6000 : (providerId === 'x' ? 9000 : 6800));
    } else if (height >= 720) rec = fps >= 60 ? 4000 : 2500;
    else rec = 1500;
    return Math.min(rec, max);
  }

  /**
   * 关键帧间隔（微秒）。默认 4 秒，宿主可用 `cfg.keyframeIntervalMs` 覆盖。
   * 太短（<2s）会把码率烧在关键帧上（实测关键帧是平均帧的 20 倍）；
   * 太长（>6s）观众加入 / 丢包恢复要等更久。
   */
  var KEYFRAME_INTERVAL_US = Math.max(1000, Number(cfg.keyframeIntervalMs) || 4000) * 1000;

  /** 平台官方建议区间（kbps）：YouTube Live 编码器设置表；B 站 1080p 建议 4000–6000。 */
  var BITRATE_RANGES = {
    youtube: {
      480: { 30: [500, 2000] },
      720: { 30: [1500, 4000], 60: [2250, 6000] },
      1080: { 30: [4500, 9000], 60: [4500, 9000] }
    },
    bilibili: {
      480: { 30: [500, 2000] },
      720: { 30: [1500, 4000], 60: [2250, 6000] },
      1080: { 30: [4000, 6000], 60: [4500, 8000] }
    },
    // X（Twitter）：Live Studio 推荐 1920×1080 / 30fps / 视频 9.0 Mbps / 音频 128 kbps；入口强制 RTMPS。
    x: {
      480: { 30: [500, 2000] },
      720: { 30: [1500, 4000], 60: [2250, 6000] },
      1080: { 30: [4500, 9000], 60: [4500, 9000] }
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
    return fallback;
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
  /**
   * 档位固定 1080p（主流平台都按 1080p 给画质档位）：
   * - 源比 1080 小（窗口模式）→ 等比放大到 1080p（细节不会增加，但平台能给到 1080 档）；
   * - 源比 1080 大 → 等比缩小，宽度封顶 1920；
   * - 唯一例外：浏览器没有 1080p 硬件编码器时，beginPush() 退回 720p 保证不卡。
   */
  function autoProfile(srcW, srcH, p, maxHeight) {
    var tier = Math.min(p.maxHeight, maxHeight || 1080);
    // 编码尺寸**固定 16:9**（1920×1080 / 1280×720 / 854×480），与源比例无关：
    // 平台只认标准分辨率，按源比例算宽度会推出 1670×1080 这种怪尺寸（平台不给 1080 档，
    // 画面还会被上下补黑边）。源不是 16:9 时由 encodeFrame 等比缩放 + 居中补黑边（OBS 同款做法）。
    var w = Math.round(tier * 16 / 9 / 2) * 2;
    if (w > 1920) w = 1920;
    if (w < 2) w = 2;
    var fps = 30;
    var range = recommendedRange(p, tier, fps);
    var target = recommendedBitrate(tier, fps, p.maxBitrateKbps, p.id);
    var bitrate = Math.max(range[0], Math.min(target, range[1]));
    return { width: w, height: tier, fps: fps, bitrateKbps: bitrate, minKbps: range[0], maxKbps: range[1] };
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
    var upscaled = !!size && srcH < profile.height - 8;
    autoSummary.textContent = profile.height + 'p · ' + profile.fps + 'fps · '
      + (profile.bitrateKbps / 1000).toFixed(1) + ' Mbps · 画面 ' + src
      + (upscaled ? '，放大到 ' + profile.width + '×' + profile.height : '')
      + (offRatio ? '（比例 ' + aspect.toFixed(2) + ':1）' : '');
    var tip = '固定按 ' + profile.height + 'p / ' + profile.width + '×' + profile.height
      + '（16:9，平台主流规格）推流';
    if (upscaled) {
      tip += '；当前画面只有 ' + src + '，会等比放大到 ' + profile.height
        + 'p（细节不会增加）。想更清晰就点工具栏「全屏」或按 F11 让画面铺满屏幕';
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

  /** 声音开关：非安全上下文（局域网 HTTP）拿不到标签页音轨。 */
  function syncAudio() {
    if (inputAudio) {
      inputAudio.disabled = !canTab;
      if (!canTab) inputAudio.checked = false;
    }
    if (modeHint) {
      var warn = canTab ? '' : '当前是局域网 HTTP：浏览器禁止标签页采集，只能推无声音画面；要声音请用 localhost 或 HTTPS';
      modeHint.textContent = warn;
      modeHint.hidden = !warn;
    }
  }

  function setMessage(text, isError) {
    message.textContent = text || '';
    message.classList.toggle('error', !!isError);
  }

  function openDialog() {
    if (live) return;
    refreshLimits();
    syncAudio();
    setMessage('');
    if (typeof dialog.showModal === 'function') dialog.showModal();
    else dialog.setAttribute('open', '');
    inputKey.focus();
  }

  function closeDialog() {
    if (typeof dialog.close === 'function') dialog.close();
    else dialog.removeAttribute('open');
    focusGame();
  }

  /* ------------------------------------------------- 直播访问凭据（点击即校验） */

  function setAuthMessage(text, isError) {
    if (!authMessage) return;
    authMessage.textContent = text || '';
    authMessage.classList.toggle('error', !!isError);
  }

  function openAuthDialog(reason) {
    if (!authDialog) {
      openDialog();
      setMessage(reason || t('auth.need'), true);
      return;
    }
    setAuthMessage(reason || '', !!reason);
    authInput.value = '';
    if (typeof authDialog.showModal === 'function') authDialog.showModal();
    else authDialog.setAttribute('open', '');
    authInput.focus();
  }

  function closeAuthDialog() {
    if (!authDialog) return;
    if (typeof authDialog.close === 'function') authDialog.close();
    else authDialog.removeAttribute('open');
    focusGame();
  }

  /**
   * 点击「直播」时先探测权限：没凭据 / 凭据失效就弹出输入框，验证通过后才进入开播弹窗。
   * 这样不会出现「填完密钥、点了开始直播才发现 401」的挫败感。
   */
  async function ensureAuthorizedAndOpen() {
    if (cfg.requireToken === false) { openDialog(); return; }
    if (!token) { openAuthDialog(t('auth.need')); return; }
    if (authorizedToken && authorizedToken === token) { openDialog(); return; }
    try {
      await api('/live/api/providers');
      authorizedToken = token;
      openDialog();
    } catch (e) {
      if (e && e.name === 'Unauthorized') {
        openAuthDialog(t('auth.need'));
      } else {
        openDialog();
        setMessage(errorText(e), true);
      }
    }
  }

  /* 推流中把顶部工具栏自动隐藏：鼠标 2.5 秒不动就淡出，动一下再出来。
     这是「播放壳」的工具栏（刷新/小窗/直播），不是我们的直播悬浮条。 */
  var barHideTimer = 0;

  function releaseFocusFrom(el) {
    if (el && el.contains && el.contains(document.activeElement) && document.activeElement.blur) {
      try { document.activeElement.blur(); } catch (e) { }
    }
    setTimeout(focusGame, 0);
  }

  var playBarEl = null;

  /**
   * 是否处于全屏（按可靠性从高到低）：
   * 1) 宿主提供 cfg.fullscreen.is()（支持 CSS 全屏）；
   * 2) 兼容旧宿主 window.__webmcPlay.isFull()；
   * 3) 浏览器真正的 fullscreenElement；
   * 4) 播放壳是否带 .full 类。
   */
  function isFullScreen() {
    try {
      if (cfg.fullscreen && typeof cfg.fullscreen.is === 'function') return !!cfg.fullscreen.is();
      if (window.__webmcPlay && typeof window.__webmcPlay.isFull === 'function') {
        return !!window.__webmcPlay.isFull();
      }
    } catch (e) { }
    if (document.fullscreenElement) return true;
    return !!(shell && shell.classList.contains('full'));
  }

  /** 把「全屏 / 推流中」同步到 body 的类上：样式只依赖这两个类，不依赖宿主类名。 */
  function syncBodyState() {
    var b = document.body;
    if (!b) return;
    b.classList.toggle('live-full', isFullScreen());
    b.classList.toggle('live-streaming', !!live);
  }

  function shellIsFull() {
    return isFullScreen();
  }

  /** 全屏时顶部工具栏盖住画面：2.5 秒不动鼠标就淡出；小窗时常显。与是否推流无关。 */
  function showPlayBar() {
    if (!playBarEl) return;
    clearTimeout(barHideTimer);
    if (!shellIsFull()) {
      playBarEl.classList.remove('live-show');
      return;
    }
    playBarEl.classList.add('live-show');
    barHideTimer = setTimeout(function () {
      // 淡出后按钮不可见，焦点必须还给游戏
      releaseFocusFrom(playBarEl);
      playBarEl.classList.remove('live-show');
    }, 2500);
  }

  var TOP_HOTZONE = 64;     // 顶部热区高度：进入这一带才唤出工具栏
  var TOP_COLD = 160;       // 离开这一带就立刻收起（不用等 2.5 秒）

  /**
   * 只有鼠标贴近屏幕顶部才唤出工具栏，其它位置移动一律不管 ——
   * 否则玩起来鼠标一动（转视角）工具栏就一直闪出来，全屏隐藏就白做了。
   * 监听要同时挂在顶层页面和游戏 iframe 上：全屏时鼠标几乎都在 iframe 里，
   * iframe 内的 pointermove 不会冒泡到父文档。
   */
  function maybeRevealBar(e) {
    if (!shellIsFull()) return;
    var y = typeof e.clientY === 'number' ? e.clientY : 9999;
    if (y <= TOP_HOTZONE) {
      showPlayBar();
    } else if (y > TOP_COLD) {
      clearTimeout(barHideTimer);
      if (playBarEl) playBarEl.classList.remove('live-show');
    }
  }

  function bindPlayBarPointer(doc) {
    if (!doc || doc.__webmcBarPointer) return;
    doc.__webmcBarPointer = 1;
    doc.addEventListener('pointermove', maybeRevealBar, { passive: true });
    doc.addEventListener('mousemove', maybeRevealBar, { passive: true });
  }

  function attachPlayBarAutoHide() {
    if (!playBarEl) {
      playBarEl = document.querySelector(cfg.barSelector || '.play-bar');
      if (!playBarEl) return;
      playBarEl.classList.add('live-bar');
      // 进退全屏时 shell 的 class 会变：跟着开始/停止隐藏计时
      if (shell && typeof MutationObserver === 'function') {
        new MutationObserver(function () { showPlayBar(); })
          .observe(shell, { attributes: true, attributeFilter: ['class'] });
      }
    }
    bindPlayBarPointer(document);
    try {
      bindPlayBarPointer(frame && (frame.contentDocument || (frame.contentWindow && frame.contentWindow.document)));
    } catch (e) { }
    showPlayBar();
  }

  function focusGame() {
    if (!frame) return;
    try { frame.contentWindow.focus(); } catch (e) { try { frame.focus(); } catch (e2) {} }
  }

  applyI18n();
  attachPlayBarAutoHide();
  syncBodyState();
  // 宿主可能用 CSS 全屏（不触发 fullscreenchange）：1 秒轮询兜底
  setInterval(syncBodyState, 1000);

  if (frame) frame.addEventListener('load', attachPlayBarAutoHide);

  // 窗口重新获得焦点（切回标签页/退出全屏动画结束）时，把键盘焦点还给游戏
  window.addEventListener('focus', function () {
    if (live) setTimeout(focusGame, 0);
  });

  // 7×24：标签页被切到后台/最小化时，游戏停止绘制 → 没有新帧 → 服务端 30 秒收不到数据会停播。
  // 这个没法在浏览器里"修"，只能提示用户保持窗口在前台（并用唤醒锁阻止系统休眠）。
  document.addEventListener('visibilitychange', function () {
    if (!live) return;
    if (document.hidden) {
      report('hidden', '标签页切到后台（游戏停止绘制，30s 无画面会中断推流）');
      setMessage('标签页已切到后台：游戏会停止绘制，30 秒内没有画面就会中断推流（长时间直播请保持窗口在前台）', true);
    } else {
      acquireWakeLock();
      report('visible', '回到前台');
      setMessage(t('msg.live') + formatDuration((Date.now() - (live.startedAt || Date.now()))) + ' · 已恢复前台', false);
    }
  });

  document.addEventListener('fullscreenchange', function () {
    syncBodyState();
    // 进/退全屏会改变焦点归属，键盘会落到外层文档上 → 游戏收不到按键
    setTimeout(focusGame, 0);
    if (live && !document.fullscreenElement) {
      console.info('[webmc-live] 已退出全屏（Esc）；画面会等比缩放并留黑边，档位不变，'
        + '想恢复满屏请点悬浮条「全屏」或按 F11');
    }
  });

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

    /**
     * 码率模式：**必须优先 `constant`（≈CBR）**。
     * WebCodecs 的默认是 `variable`：编码器按"画面复杂度"省码率，Minecraft 这种大面积平色/贴图的
     * 画面实测只跑出 1 Mbps 左右（YouTube 侧报「比特率 1066 Kbps 低于建议值 6800」）。
     * `constant` 会把码率钉在目标值上，平台才按 1080p 给档位。
     * 部分硬件编码器不支持 constant（isConfigSupported 会把 bitrateMode 改回 variable），此时照实记录。
     */
    async function findWith(rateMode) {
      var fallback = null;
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
            if (rateMode) config.bitrateMode = rateMode;
            try {
              var support = await VideoEncoder.isConfigSupported(config);
              if (!support || !support.supported) continue;
              var got = support.config || {};
              var hw = got.hardwareAcceleration || support.hardwareAcceleration || modes[m];
              // 浏览器可能把 constant 悄悄降级成 variable，照它给的写回配置里
              var candidate = {
                config: config, width: w, height: h, downgraded: h < height, hw: hw,
                rateMode: got.bitrateMode || rateMode || 'variable'
              };
              // 真·硬件编码直接返回；软编只记下来当兜底，继续找硬件（软编 1080p 通常跟不上）
              if (hw === 'prefer-hardware') return candidate;
              if (!fallback) fallback = candidate;
            } catch (e) { /* 换下一个 codec / 软编 / 分辨率 */ }
          }
        }
      }
      return fallback;
    }

    return (await findWith('constant')) || (await findWith(null));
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

  /* ------------------------------------------- 诊断浮层（只从按钮打开） */

  // 用户机器上不方便开 DevTools（一开就改变视口尺寸），所以把关键数据直接画在页面上。
  var diagPanel = document.getElementById('live-diag');
  var diagBody = document.getElementById('live-diag-body');
  var diagCopy = document.getElementById('live-diag-copy');
  var diagClose = document.getElementById('live-diag-close');

  /** 悬浮条提示：视口不够高（浏览器标签栏/共享提示条在吃空间）时告诉用户怎么升档。 */
  function updateFabTitle(tag, kbps) {
    if (!fab) return;
    var shortViewport = window.innerHeight < 864 && !document.fullscreenElement;
    fab.title = shortViewport
      ? '当前视口 ' + window.innerWidth + '×' + window.innerHeight
        + '，只能推 ' + (tag || '720p') + '。浏览器标签栏/共享提示条/任务栏占了高度，'
        + '点右侧「全屏」或按 F11 后可升到 1080p'
      : (tag ? '当前按 ' + tag + ' / ' + kbps + ' kbps 推流；游戏画面变大可自动升档' : '');
  }

  function diagPad(v, n) {
    v = String(v);
    while (v.length < (n || 10)) v += ' ';
    return v;
  }

  /**
   * 诊断文本。原则：**每一行都要能指向一个可执行的判断**，重复信息合并。
   *
   * 分组：画面来源（分辨率之争）/ 编码（黑屏、掉帧、码率）/ 服务端资源（泄漏）/ 事件时间线 / 环境。
   * 只在「有异常」时才出现的行：按源应推不一致、缩放了、编码队列堆积。
   */
  function buildDiagText() {
    var lines = [];
    var size = currentCanvasSize();
    var frame = document.querySelector(cfg.iframeSelector || '#game');
    var doc = null;
    try { doc = frame && (frame.contentDocument || frame.contentWindow.document); } catch (e) { }
    var canvas = doc && doc.querySelector('canvas');
    var rect = canvas && canvas.getBoundingClientRect ? canvas.getBoundingClientRect() : null;
    var track = live && live.stream ? live.stream.getVideoTracks()[0] : null;
    var settings = (track && track.getSettings) ? track.getSettings() : null;

    /* ---- 画面来源：分辨率的三个真相（视口 → canvas → 采集轨道 → 实际编码） ---- */
    lines.push(diagPad('视口', 8) + window.innerWidth + '×' + window.innerHeight
      + ' @' + (window.devicePixelRatio || 1) + 'x'
      + (document.fullscreenElement ? ' 全屏' : ' 窗口')
      + ' · 屏幕 ' + window.screen.width + '×' + window.screen.height
      + '（可用 ' + window.screen.availWidth + '×' + window.screen.availHeight + '）');
    lines.push(diagPad('canvas', 8) + (canvas ? canvas.width + '×' + canvas.height : '未找到')
      + (rect ? '（CSS ' + Math.round(rect.width) + '×' + Math.round(rect.height) + '）' : '')
      + ' · 采集轨道 ' + (settings && settings.width ? settings.width + '×' + settings.height : '—'));

    /* ---- 编码：唯一一份「配置 + 实测」---- */
    if (live && live.videoConfig) {
      lines.push(diagPad('编码', 8) + live.videoConfig.width + '×' + live.videoConfig.height
        + ' ' + live.videoConfig.codec + ' · ' + (live.hw || '?')
        + ' · 缩放画布 ' + (live.scaled ? '是' : '否'));
      lines.push(diagPad('码率', 8) + '目标 ' + (live.bitrateUsed || 0)
        + ' · 实测 ' + (live.measuredKbps == null ? '—' : live.measuredKbps) + ' kbps'
        + ' · 模式 ' + (live.rateMode || 'variable'));
      var enc0 = live.videoEncoder;
      var queue = enc0 && enc0.encodeQueueSize != null ? enc0.encodeQueueSize : '?';
      lines.push(diagPad('帧', 8) + '入 ' + (live.framesIn || 0) + '，出 ' + (live.videoOutputs || 0)
        + '（' + (live.outputFps || 0) + '/s）'
        + ' · 丢 ' + (live.framesIn ? Math.round((live.dropped || 0) * 100 / live.framesIn) : 0) + '%'
        + ' · 编码队列 ' + queue
        + (live.chunks ? ' · ' + (live.chunkBytes / live.chunks / 1024).toFixed(1) + ' KB/帧' : '')
        + (live.keyChunks
          ? ' · 关键帧 ' + live.keyChunks + ' 个（间隔 ' + Math.round(KEYFRAME_INTERVAL_US / 1e6) + 's）/'
            + Math.round((live.maxChunk || 0) / 1024) + ' KB 最大'
            + '（均值 ' + Math.round((live.chunkBytes / live.chunks) / 1024 * 10) / 10 + ' KB，比值 '
            + ((live.maxChunk || 0) / ((live.chunkBytes / live.chunks) || 1)).toFixed(0) + '×）'
          : '')
        + (live.tsNudged ? ' · 时间戳微调 ' + live.tsNudged : '')
        + (live.overFpsDropped ? ' · 超帧率丢 ' + live.overFpsDropped : '')
        + (live.maxJitterUs > 3000 ? ' · 采集抖动 ' + Math.round(live.maxJitterUs / 1000) + 'ms' : ''));
      lines.push(diagPad('亮度', 8) + '源 ' + (live.srcLum == null ? '?' : live.srcLum)
        + ' · 编码 ' + (live.outLum == null ? '?' : live.outLum) + '（0 = 全黑，画面/亮度都该 > 0）');
      lines.push(diagPad('上行', 8) + '已发 ' + Math.round((live.bytes || 0) / 1024) + ' KB'
        + ' · 待发 ' + Math.round((live.pendingBytes || 0) / 1024) + ' KB'
        + ' · WS ' + (live.ws ? Math.round(live.ws.bufferedAmount / 1024) : '?') + ' KB'
        + ' · 连接 ' + wsStateText(live.ws));
      // 只有真的不一致时提示（否则这行是纯噪音：按源应推恒等于实编码）
      if (size && !forceOutputHeight) {   // 自动降档是刻意行为，不算「不一致」
        var prof = autoProfile(size.width, size.height, limitsFor(selectedProviders()));
        if (prof.width !== live.videoConfig.width || prof.height !== live.videoConfig.height) {
          lines.push(diagPad('注意 按源', 8) + '应推 ' + prof.width + '×' + prof.height
            + '（' + prof.bitrateKbps + ' kbps），与实编码不一致 —— 中途改了窗口/分辨率？'
            + '停播重开会按新尺寸编码');
        }
      }
    } else {
      lines.push(diagPad('编码', 8) + '—（未开播）');
    }

    /* ---- 服务端资源（泄漏判断） ---- */
    lines.push(buildServerMetricsText());

    /* ---- 事件时间线（断线/重连取证） ---- */
    if (eventLog.length) {
      var recent = eventLog.slice(-6).map(function (e) {
        return formatClock(e.t) + ' ' + e.event + (e.detail ? ' ' + e.detail : '');
      });
      lines.push(diagPad('事件', 8) + recent[recent.length - 1]);
      for (var ei = recent.length - 2; ei >= 0; ei--) lines.push(diagPad('', 8) + recent[ei]);
    }

    /* ---- 环境（报 issue 时需要） ---- */
    lines.push(diagPad('前端', 8) + 'build ' + (cfg.build || '?')
      + (window.__webmcLiveServerBuild && window.__webmcLiveServerBuild !== cfg.build
        ? '（服务端已更新为 ' + window.__webmcLiveServerBuild + '，刷新后生效）' : ''));
    lines.push(diagPad('UA', 8) + (navigator.userAgent || '').slice(0, 110));
    return lines.join('\n');
  }

  function wsStateText(ws) {
    if (!ws) return '无';
    return ['连接中', '已连接', '关闭中', '已关闭'][ws.readyState] || String(ws.readyState);
  }


  // 服务端资源指标：只在诊断面板打开时拉，避免长跑时一直打接口。
  var serverMetrics = null;
  var serverMetricsAt = 0;
  var metricsBaseline = null;   // 第一次拿到的线程数，用来判断「是不是在涨」
  var metricsError = null;

  async function fetchServerMetrics() {
    if (!diagPanel || diagPanel.hidden) return;
    try {
      var m = await api('/live/api/metrics');
      if (!m || typeof m !== 'object') return;
      serverMetrics = m;
      serverMetricsAt = Date.now();
      if (!metricsBaseline && typeof m.threads === 'number') {
        metricsBaseline = { threads: m.threads, fds: m.openFds };
      }
      metricsError = null;
    } catch (e) { metricsError = errorText(e); /* 拿不到不影响推流 */ }
    refreshDiag();
  }
  setInterval(fetchServerMetrics, 3000);

  /** 服务端资源那一段：会话结束后这些数应该归零，涨起来就是泄漏。 */
  /**
   * 服务端资源：回答「服务是不是在漏资源」。
   * 会话结束后这些数都该归零；只有异常时才额外提示（正常时不要制造焦虑）。
   */
  function buildServerMetricsText() {
    if (!serverMetrics) {
      return diagPad('服务端', 8) + (metricsError ? '指标不可用（' + metricsError + '）' : '指标拉取中…');
    }
    var m = serverMetrics;
    var s = m.sessions || {};
    var lines = [];
    var threadDelta = metricsBaseline && typeof m.threads === 'number' && m.threads !== metricsBaseline.threads
      ? '（基线 ' + metricsBaseline.threads + '，较基线 +' + (m.threads - metricsBaseline.threads) + '）' : '';
    lines.push(diagPad('服务端', 8) + '已运行 ' + formatDuration((m.uptimeMs || 0))
      + ' · 指标 ' + (serverMetricsAt ? formatClock(serverMetricsAt) : '—'));
    lines.push(diagPad('JVM', 8) + '堆 ' + (m.heapUsedMb == null ? '?' : m.heapUsedMb) + '/'
      + (m.heapMaxMb == null ? '?' : m.heapMaxMb) + ' MB'
      + ' · 线程 ' + (m.threads == null ? '?' : m.threads) + threadDelta
      + ' · 会话线程 ' + (m.sessionThreads == null ? '?' : m.sessionThreads)
      + ' · fd ' + (m.openFds == null ? '—' : m.openFds)
      + (m.cpuCores == null ? '' : ' · CPU ' + m.cpuCores + ' 核'));
    lines.push(diagPad('会话表', 8) + '总数 ' + (s.total == null ? '?' : s.total)
      + ' · 活跃 ' + (s.active == null ? '?' : s.active)
      + ' · 同IP ' + (s.perIpEntries == null ? '?' : s.perIpEntries)
      + ' · nonce ' + (s.pendingNonces == null ? '?' : s.pendingNonces)
      + '（不播时应全 0）');
    lines.push(diagPad('队列', 8) + '待发 ' + Math.round((s.queuedBytes || 0) / 1024) + ' KB'
      + ' · 重新对齐 ' + (s.resyncs || 0) + ' 次'
      + ' · 重连失败 ' + (s.reconnectFailures || 0) + ' 次');
    if (m.logMb != null) {
      lines.push(diagPad('日志', 8) + m.logMb + ' MB / ' + (m.logFiles || 0) + ' 个文件'
        + (m.diskFreeMb == null ? '' : ' · 磁盘剩 ' + Math.round(m.diskFreeMb / 1024) + ' GB')
        + ' · ' + (m.logDir || '?'));
    }
    // 只在可疑时给一句判断，省得用户自己对照表格
    var warn = [];
    if (s.perIpEntries > 0 && (s.total || 0) === 0) warn.push('同IP 计数没归零（新直播会 429）');
    if ((m.sessionThreads || 0) > (s.active || 0) * 2) warn.push('会话线程多于活跃会话（泄漏）');
    if (metricsBaseline && typeof m.threads === 'number' && m.threads - metricsBaseline.threads >= 20) {
      warn.push('线程数持续上涨（泄漏）');
    }
    if (warn.length) lines.push(diagPad('注意 可疑', 8) + warn.join('；'));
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
  ['live-fab-diag', 'live-diag-open'].forEach(function (id) {
    var b = document.getElementById(id);
    if (b) b.addEventListener('click', function () { toggleDiag(); focusGame(); });
  });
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

  /* --------------------------------------------------------------- 推流 */

  // 上一次开播用的参数：弹窗里的密钥用完即清（不留 DOM），重开播要用这份副本。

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
    try {
      if (cfg.fullscreen && typeof cfg.fullscreen.set === 'function') {
        cfg.fullscreen.set(true);
        syncBodyState();
        return;
      }
    } catch (e) { }
    if (document.fullscreenElement) return;
    var host = window.__webmcPlay;
    try {
      if (host && typeof host.setFull === 'function') {
        // 宿主负责切 .full + 请求整页全屏 + 按钮文案，见 PlayPage.setFull()
        host.setFull(true);
        return;
      }
      // 退化路径：没有宿主 API 的页面（例如单独嵌入）
      var shellEl = document.querySelector(cfg.shellSelector || '#shell');
      if (shellEl) shellEl.classList.add('full');
      var p = document.documentElement.requestFullscreen ? document.documentElement.requestFullscreen() : null;
      if (p && p.catch) {
        p.catch(function (e) { if (!silent) console.warn('[webmc-live] fullscreen denied:', e && e.message); });
      }
    } catch (e) {
      if (!silent) console.warn('[webmc-live] fullscreen threw:', e && e.message);
    }
  }

  /**
   * 建推流会话（HTTP）。start() 与自动重连都走这里。
   * replace 用旧会话 id 顶掉它，否则会撞「同一来源的推流数已达上限」。
   */
  async function createSession(wantAudio) {
    var mainProvider = provider();
    var providers = selectedProviders();
    var p = limitsFor(providers);
    var key = inputKey.value.trim();
    if (!key) throw new Error(mainProvider.keyLabel + '不能为空');
    var extraTargets = [];
    if (providers.length > 1) {
      var key2 = inputKey2 ? inputKey2.value.trim() : '';
      if (!key2) throw new Error('第二个平台（' + providers[1].name + '）的密钥不能为空');
      extraTargets.push({ provider: providers[1].id, key: key2 });
    }
    var created = await api('/live/api/sessions', {
      method: 'POST',
      body: JSON.stringify({
        targets: [{ provider: mainProvider.id, key: key }].concat(extraTargets),
        // 自动降档后这里要报真实高度，别让平台/日志以为还是 1080p
        height: Math.min(p.maxHeight, forceOutputHeight || 1080),
        fps: 30,                                   // 帧率固定 30（60fps 要双倍码率，默认不冒险）
        bitrateKbps: p.maxBitrateKbps,
        audio: wantAudio,
        replace: pendingReplaceId
      })
    });
    pendingReplaceId = null;
    return created;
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
    setMessage(t('msg.creating'));

    startButton.disabled = true;
    var wantAudio = canTab && inputAudio.checked;
    var created = null;

    try {
      created = await createSession(wantAudio);
      setMessage(t('msg.capturing'));
      var canvasStream = await captureCanvasStream(30);
      var stream = canvasStream;

      if (wantAudio) {
        // 画面永远取 canvas（同源、干净、不需要选择框）；声音只能靠标签页采集拿到。
        setMessage(t('msg.pickTab'));
        var tabStream = await navigator.mediaDevices.getDisplayMedia({
          video: true,
          audio: true,
          preferCurrentTab: true,
          selfBrowserSurface: 'include',
          surfaceSwitching: 'exclude',
          systemAudio: 'exclude'
        });
        var tabAudio = tabStream.getAudioTracks();
        tabStream.getVideoTracks().forEach(function (t) { try { t.stop(); } catch (e) { } });
        if (!tabAudio.length) {
          setMessage(t('msg.noAudio'), true);
          wantAudio = false;
        } else {
          stream = new MediaStream([canvasStream.getVideoTracks()[0]].concat(tabAudio));
          stream.__size = canvasStream.__size;
        }
      }

      requestPageFullscreen(true);   // 选择框关掉后再补一次全屏（进不去就靠悬浮条按钮）
      await beginPush(created, stream, wantAudio);
    } catch (e) {
      console.error('[webmc-live] start failed:', e && e.message, e && e.stack);
      // 会话已经建好但没能开播（用户取消共享框 / 浏览器不支持编码 / 网络错）：
      // 立刻把名额还回去，否则 60 秒内再点「开始直播」会撞「同一来源的推流数已达上限」。
      if (created && created.id) {
        try { await api('/live/api/sessions/' + created.id, { method: 'DELETE' }); } catch (e2) { /* 尽力而为 */ }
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

    var p = provider();
    var auto = autoProfile(srcW, srcH, p, debugHeight || forceOutputHeight || 0);
    var encW = auto.width;
    var encH = auto.height;
    var bitrateUsed = auto.bitrateKbps;

    var picked = await pickVideo(encW, encH, auto.fps, bitrateUsed);
    if (!picked) {
      throw new Error('该浏览器无法编码 H.264（WebCodecs 全部分辨率均不支持）：请升级 Chrome/Edge；'
        + 'Windows N 版需先安装「媒体功能包」');
    }
    if (picked.hw !== 'prefer-hardware' && picked.height > 720) {
      var lowW = Math.round(picked.width * 720 / picked.height / 2) * 2;
      var low = await pickVideo(lowW, 720, auto.fps, 2500);
      if (low) {
        console.warn('[webmc-live] 1080p 只能用软件编码（' + picked.hw + '），改用 720p 保证流畅');
        setMessage('浏览器没有 1080p 硬件编码器，已改用 720p（软编 1080p 会掉帧卡成幻灯片）。', true);
        picked = low;
      }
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
    // 这一场推流的状态对象：ws 回调里用它判断「是不是我们自己拆的」
    var state = null;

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
      rateMode: (picked && picked.rateMode) || 'variable',
      hw: picked.hw || '?',
      scaled: false,
      framesIn: 0,
      videoOutputs: 0,
      outputFps: 0,
      auto: { minKbps: auto.minKbps, maxKbps: auto.maxKbps, targetKbps: auto.bitrateKbps, fps: auto.fps },
      lastReconfigureAt: 0,
      startedAt: Date.now(),
      bytes: 0,
      dropped: 0,
      resyncs: 0,
      lastOutputAt: 0,
      pending: [],
      pendingBytes: 0,
      videoSeqSent: false,
      audioSeqSent: false,
      metaSent: false,
      avcC: null,
      asc: null,
      lastKeyTs: -1e9,
      frameSecAt: 0,          // 当前这一秒的起点（帧率上限保护用）
      frameSecCount: 0,       // 这一秒已编码的帧数
      overFpsDropped: 0,      // 因为超过目标帧率而被丢弃的帧
      tsNudged: 0,            // 时间戳撞格后被 +1ms 微调的帧数（不丢帧）
      lastVideoTs: -1e9,      // 上一次写进 FLV 的视频时间戳（µs，网格对齐后），保证严格递增
      maxJitterUs: 0,         // 源 PTS 相对网格的最大偏差（诊断用：越大说明采集越抖）
      audioSamples: 0,        // 已编码音频采样数（音频 PTS 由它推导）
      stopReason: null,
      timer: 0
    };

    state = live;
    // 等服务端「平台连接成功」再开始发数据，避免连接期间把缓冲撑满
    var pumped = false;
    function startPump() {
      if (pumped) return;
      pumped = true;
      if (live.pumpTimeout) { clearTimeout(live.pumpTimeout); live.pumpTimeout = 0; }
      pump(videoConfig, audioConfig, encW, encH, auto.fps);
    }
    ws.onopen = function () {
      setMessage(t('msg.connecting'));
      flushReports();
      live.pumpTimeout = setTimeout(function () {
        if (!pumped) fail('平台连接超时（串流密钥错误或网络不通）');
      }, 20000);
    };
    ws.onmessage = function (event) {
      if (typeof event.data !== 'string') return;
      var stats;
      try { stats = JSON.parse(event.data); } catch (e) { return; }
      if (stats.type === 'build') {
        // 服务端升级过、而本页面还是旧 JS：提示刷新（不自动刷新 —— 正在推流时刷新会断流）
        window.__webmcLiveServerBuild = stats.build || window.__webmcLiveServerBuild;
        if (stats.build && cfg.build && stats.build !== cfg.build) {
          report('outdated', '页面 JS ' + cfg.build + ' / 服务端 ' + stats.build);
          setMessage('直播组件已更新（服务端重启过）。建议停播后刷新页面，新功能才会生效', true);
        }
        return;
      }
      if (stats.type === 'ready' || stats.state === 'live') startPump();
      onStats(stats);
    };
    ws.onerror = function () { if (!state || !state.detaching) onConnectionLost('与服务端的连接出错'); };
    ws.onclose = function () {
      if (!state || state.detaching || state !== live) return;
      onConnectionLost('推流连接已断开');
    };

    live.timer = setInterval(flush, 60);
    // 每 60 秒把编码侧统计报给服务端（落日志）：长跑后能回看趋势，而不是只看到「断了」。
    live.statsTimer = setInterval(function () {
      if (!live || live.state !== 'live' || !live.ws || live.ws.readyState !== 1) return;
      try {
        live.ws.send(JSON.stringify({
          type: 'stats',
          framesIn: live.framesIn || 0,
          framesOut: live.videoOutputs || 0,
          dropped: (live.dropped || 0) + (live.overFpsDropped || 0),
          kbps: live.measuredKbps || 0,
          keyframes: live.keyChunks || 0,
          jitterMs: Math.round((live.maxJitterUs || 0) / 1000),
          tsNudged: live.tsNudged || 0
        }));
      } catch (e) { /* 忽略 */ }
    }, 60000);
    fab.hidden = false;
    fabText.textContent = '正在连接…';
    button.classList.add('live-on');
    syncBodyState();
    // 顶部工具栏的「直播」按钮这时会被 display:none 收起来，
    // 如果它正好是焦点元素，焦点会掉到 body → 游戏收不到键盘。先还给游戏。
    releaseFocusFrom(button);
    attachPlayBarAutoHide();
    showPlayBar();
    updateFabTitle(encH + 'p', bitrateUsed);
    startButton.disabled = false;
    closeDialog();

    // 从这个时刻起，连接断开就走自动重连（不再直接停止）
    wantLive = true;
    resumeAttempt = 0;
    keepStream = stream;
    report('live', encH + 'p ' + bitrateUsed + 'kbps ' + (picked.hw || '?') + ' mode=' + ((picked && picked.rateMode) || 'variable'));
    acquireWakeLock();
    track.onended = function () { report('track-ended', 'video'); stop('您停止了屏幕共享'); };
    // 混合模式下画面来自 canvas，用户停止共享时只会结束音轨，也要跟着停。
    stream.getAudioTracks().forEach(function (t) {
      t.onended = function () { report('track-ended', 'audio'); stop('标签页音频共享已停止'); };
    });
  }

  function pump(videoConfig, audioConfig, width, height, fps) {
    var state = live;
    var videoBase = -1;
    var audioBase = -1;
    var frameUs = 1e6 / (fps || 30);   // 时间戳网格单位（30fps → 33333µs）

    /* ---- 视频编码器 ---- */
    function onVideoOutput(chunk, meta) {
      state.videoOutputs = (state.videoOutputs || 0) + 1;
      var nowTs = Date.now();
      state.lastOutputAt = nowTs;   // 卡住检测用：最后一次真的有编码输出是什么时候
      if (!state.outputWindowAt) { state.outputWindowAt = nowTs; state.outputWindowCount = 0; }
      state.outputWindowCount++;
      if (nowTs - state.outputWindowAt >= 1000) {
        state.outputFps = Math.round(state.outputWindowCount * 1000 / (nowTs - state.outputWindowAt));
        state.outputWindowAt = nowTs;
        state.outputWindowCount = 0;
      }
      if (meta && meta.decoderConfig) {
        state.decoderConfig = meta.decoderConfig;
        if (meta.decoderConfig.description) state.avcC = uint8(meta.decoderConfig.description);
      }
      var data = new Uint8Array(chunk.byteLength);
      chunk.copyTo(data);
      state.chunks = (state.chunks || 0) + 1;
      state.chunkBytes = (state.chunkBytes || 0) + data.length;
      if (data.length > (state.maxChunk || 0)) state.maxChunk = data.length;
      if (chunk.type === 'key') state.keyChunks = (state.keyChunks || 0) + 1;
      if (!state.avcC) {
        state.noConfig = (state.noConfig || 0) + 1;
        if (state.noConfig === 90) fail('编码器没有返回 AVC 配置，无法封装 FLV');
        return;
      }
      state.noConfig = 0;
      /**
       * FLV 时间戳 = 源帧 PTS 吸附到 1/fps 网格，并强制严格递增。
       *
       * 为什么必须做：canvas.captureStream 给的 PTS 有抖动（合成器节拍、掉帧补帧），
       * 直接透传会让平台看到「帧间隔忽长忽短」——YouTube 有缓冲能掩盖，X 的播放器直接就一顿一顿。
       * 吸附只消除亚帧抖动（不改变真实节奏），不会让音画越拉越远。
       */
      var tsUs = videoBase > 0 ? (chunk.timestamp - videoBase) : 0;
      // 吸附到 1/fps 网格（抹掉亚帧抖动），并保证**严格递增**。
      // 两帧撞到同一格时只往后挪 1ms：既不丢帧，也不会像「+1 整格」那样把时间轴撑大
      // （每撞一次 +33ms 会让视频慢慢落后音频，平台为了对齐音画会丢视频帧）。
      var grid = Math.round(tsUs / frameUs) * frameUs;
      var jitter = Math.abs(tsUs - grid);
      if (jitter > (state.maxJitterUs || 0)) state.maxJitterUs = jitter;
      if (grid <= state.lastVideoTs) {
        grid = state.lastVideoTs + 1000; // +1ms
        state.tsNudged = (state.tsNudged || 0) + 1;
      }
      state.lastVideoTs = grid;
      var ts = Math.max(0, Math.round(grid / 1000));
      if (!state.videoSeqSent) {
        state.videoSeqSent = true;
        state.pending.push(flvTag(9, 0, concat([new Uint8Array([0x17, 0, 0, 0, 0]), state.avcC])));
        maybeSendMetadata();
      }
      var key = chunk.type === 'key';
      state.pending.push(flvTag(9, ts, concat([new Uint8Array([key ? 0x17 : 0x27, 0x01, 0, 0, 0]), data])));
      state.pendingBytes += data.length;
      if (state.pendingBytes >= 16384) flush();
    }

    function createVideoEncoder(config) {
      state.decoderConfig = null;
      var enc = new VideoEncoder({
        output: onVideoOutput,
        error: function (e) { report('encoder-error', 'video: ' + e.message); fail('视频编码失败：' + e.message); }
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
          // 音频时间戳用「已编码采样数」推导，而不是采集时间戳：AAC 每帧固定 1024 采样，
          // 算出来的 PTS 天然等距且单调，平台的 muxer 不会因为抖动去重新对齐视频。
          state.audioSamples = (state.audioSamples || 0) + 1024;
          var audioRate = (state.audioConfig && state.audioConfig.sampleRate) || 48000;
          var ts = Math.round(state.audioSamples * 1000 / audioRate);
          if (!state.audioSeqSent) {
            state.audioSeqSent = true;
            state.pending.push(flvTag(8, 0, concat([new Uint8Array([0xAF, 0x00]), state.asc])));
            maybeSendMetadata();
          }
          state.pending.push(flvTag(8, ts, concat([new Uint8Array([0xAF, 0x01]), data])));
          state.pendingBytes += data.length;
          if (state.pendingBytes >= 16384) flush();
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

    // 每 500ms 采样一次：平均亮度 + 把「编码器实际收到的画面」画到诊断面板的缩略图里。
    // 这样"看着不暗但数据很暗"这类问题一眼就能看出来。
    var lumCanvas = null, lumCtx = null, lastLumAt = 0;
    var thumbCanvas = document.getElementById('live-diag-thumb');
    var thumbCtx = thumbCanvas ? thumbCanvas.getContext('2d') : null;
    function sampleLum(ctx, w, h) {
      try {
        var d = ctx.getImageData(0, 0, w, h).data;
        var sum = 0;
        for (var i = 0; i < d.length; i += 4) sum += d[i] + d[i + 1] + d[i + 2];
        return Math.round(sum / (d.length / 4) / 3);
      } catch (e) { return -1; }
    }
    function measureLum(source, scaled) {
      var now = Date.now();
      if (now - lastLumAt < 500) return;
      lastLumAt = now;
      if (!lumCanvas) {
        lumCanvas = new OffscreenCanvas(32, 18);
        lumCtx = lumCanvas.getContext('2d', { willReadFrequently: true });
      }
      try {
        lumCtx.drawImage(source, 0, 0, 32, 18);
        state.srcLum = sampleLum(lumCtx, 32, 18);
        if (scaled) {
          lumCtx.drawImage(scaled, 0, 0, 32, 18);
          state.outLum = sampleLum(lumCtx, 32, 18);
        } else {
          state.outLum = state.srcLum;
        }
        if (thumbCtx) {
          var tc = thumbCanvas, w = tc.width, h = tc.height;
          var src = scaled || source;
          var sw = src.width || src.displayWidth || w;
          var sh = src.height || src.displayHeight || h;
          var fit = Math.min(w / sw, h / sh);
          var dw = Math.round(sw * fit), dh = Math.round(sh * fit);
          var dx = Math.round((w - dw) / 2), dy = Math.round((h - dh) / 2);
          thumbCtx.fillStyle = '#000';
          thumbCtx.fillRect(0, 0, w, h);
          thumbCtx.drawImage(src, dx, dy, dw, dh);
        }
      } catch (e) { }
    }

    /**
     * 码率自适应：连续卡顿才降，持续稳定才升，范围限制在平台建议区间。
     * 开播前 10 秒是启动洪峰（关键帧+序列头），不参与判断。
     */
    var slowChecks = 0;
    var okChecks = 0;
    /** 每 3 秒：先看画面是否变大/变小（全屏切换），再决定是否调码率。 */
    function tick() {
      adaptBitrate();
    }
    /**
     * 编码跟不上（实测出片速率远低于 30fps）时，1080p 会让平台看到「几乎没画面」的流
     * （Studio 会提示比特率远低于建议值）。这里自动降一档 720p 重开，只做一次。
     */
    var lowFpsChecks = 0;
    function watchdogEncodeFps() {
      if (autoDownscaled || height <= 720) return;
      var elapsed = Date.now() - (state.startedAt || 0);
      if (elapsed < 10000) return;          // 启动洪峰不判断
      if (elapsed > 60000) return;          // 一分钟后就别折腾了
      var fps = state.outputFps || 0;
      if (fps < 12) {
        lowFpsChecks++;
      } else {
        lowFpsChecks = 0;
        return;
      }
      if (lowFpsChecks < 2) return;         // 连续两次（约 6 秒）
      autoDownscaled = true;
      forceOutputHeight = 720;
      var oldId = state.id;
      console.warn('[webmc-live] 编码跟不上（出片 ' + fps + '/s @' + height + 'p），自动降到 720p 重开');
      stop('编码跟不上，已降到 720p 重开');
      pendingReplaceId = oldId;
      start();
      setMessage('检测到 ' + height + 'p 编码跟不上（' + fps + ' fps），已自动降到 720p 重新开播。', true);
    }

    function adaptBitrate() {
      if (!state.videoEncoder || !state.auto) return;
      try { watchdogEncodeFps(); } catch (e) { }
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
      state.framesIn = (state.framesIn || 0) + 1;
      if (live !== state) { source.close(); return; }
      if (state.pendingBytes > 2 * 1024 * 1024) { // 上行跟不上，丢帧（不动关键帧节奏）
        state.dropped++;
        source.close();
        return;
      }
      // 编码器跟不上（队列堆积）时主动丢帧：否则延迟会一路涨，平台侧看起来像卡死
      var enc0 = state.videoEncoder;
      // 阈值别太小：1080p 软编排队 4~10 帧是常态，太激进会把出片率压下来，码率也跟着掉
      if (enc0 && enc0.encodeQueueSize > 12) {
        state.dropped++;
        state.encoderBacklog = (state.encoderBacklog || 0) + 1;
        source.close();
        return;
      }
      if (videoBase < 0) videoBase = timestamp;
      var rel = timestamp - videoBase;
      /**
       * 帧率上限保护：采集端偶尔会比目标帧率还快（合成器补帧、短时间内突然刷新）。
       * 这里只做「每秒不超过 fps 帧」的硬保护（+2 容差，避免秒边界误伤真实帧）。
       *
       * 注意：**不要按 1/fps 格子丢弃「同格子」的帧** —— 采集抖动实测 ±17~38ms，
       * 会把正常相邻的两帧挤进同一格；按格子丢会直接丢掉 15% 的真实帧
       * （实测 入 13015 → 出 11045，出片率从 26/s 掉到 20/s，画面明显更卡）。
       * 时间戳的单调性在 onVideoOutput 里用「+1ms」兜底，不需要在这里丢帧。
       */
      var nowMs = Date.now();
      if (nowMs - state.frameSecAt >= 1000) { state.frameSecAt = nowMs; state.frameSecCount = 0; }
      if (state.frameSecCount >= fps + 2) {
        state.overFpsDropped = (state.overFpsDropped || 0) + 1;
        source.close();
        return;
      }
      state.frameSecCount++;
      // rel 单位是微秒：2 000 000 µs = 2 秒一个关键帧（之前写成 2000 变成了 2ms → 每帧都是关键帧，
      // 码率全被关键帧吃掉，平台侧看起来像黑屏/花屏）
      // 关键帧间隔：2s → 4s。
      // 实测（720p / 目标 2500 kbps）：关键帧 158 KB、平均帧 7.9 KB，**关键帧是平均帧的 20 倍**，
      // 2 秒一个就等于把约 1/3 的码率烧在关键帧上 —— 既浪费又制造突发（弱缓冲的 X 每 2 秒卡一下）。
      // 拉到 4 秒后关键帧开销减半、突发间隔翻倍；代价是观众加入/丢包恢复最多多等 4 秒。
      var key = state.lastKeyTs < 0 || rel - state.lastKeyTs >= KEYFRAME_INTERVAL_US;
      if (key) state.lastKeyTs = rel;
      var target = source;
      try {
        // VideoFrame 没有 .width/.height（只有 displayWidth/codedWidth）：
        // 之前拿 undefined 比较，永远走缩放分支，又把 NaN 传给 drawImage → 画布全黑，
        // 编码出来就是黑屏、码率只有一两百 kbps。
        var sw = source.displayWidth || source.codedWidth || width;
        var sh = source.displayHeight || source.codedHeight || height;
        var needCanvas = sw !== width || sh !== height;
        state.scaled = needCanvas;
        try { measureLum(source, null); } catch (e) { }
        if (needCanvas) {
          if (!state.canvas) {
            state.canvas = new OffscreenCanvas(width, height);
            // 不能用 desynchronized: 这个画布要被 new VideoFrame() 读回，
            // desync 下读到的常常是空表面（编码出来全黑）
            state.ctx = state.canvas.getContext('2d', { alpha: false });
          }
          {
            // 源尺寸 ≠ 编码尺寸          } else {
            // 源尺寸 ≠ 编码尺寸（Esc 退出全屏 / 改窗口）时等比缩放 + 上下黑边，
            // 不要直接拉伸，否则画面会被压扁。
            var fit = Math.min(width / sw, height / sh);
            var fW = Math.max(2, Math.round(sw * fit));
            var fH = Math.max(2, Math.round(sh * fit));
            var fx = Math.round((width - fW) / 2);
            var fy = Math.round((height - fH) / 2);
            state.ctx.fillStyle = '#000';
            state.ctx.fillRect(0, 0, width, height);
            state.ctx.drawImage(source, fx, fy, fW, fH);
          }
          try { measureLum(state.canvas, state.canvas); } catch (e) { }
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

    state.tickTimer = setInterval(tick, 3000);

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
      // 服务端统计的发送码率 = 平台真实收到的码率（诊断面板要看这个）
      live.measuredKbps = stats.kbps;
      if (typeof stats.resyncs === 'number' && stats.resyncs !== live.resyncs) {
        report('resync', 'total=' + stats.resyncs + '（队列满，丢到关键帧重新对齐）');
        live.resyncs = stats.resyncs;
      }
      // 卡住检测：连续 5 秒没有编码输出，说明游戏停止绘制（后台/休眠）或编码器挂了
      if (live.state === 'live' && (live.outputFps || 0) === 0
        && Date.now() - (live.lastOutputAt || Date.now()) > 5000
        && Date.now() - (live.stallReportedAt || 0) > 60000) {
        live.stallReportedAt = Date.now();
        report('stall', '5s 无编码输出（游戏停止绘制？）');
      }
      fabText.textContent = (live.encodeTag ? live.encodeTag + ' · ' : '') + formatDuration(stats.uptimeMs) + ' · ' + stats.kbps + ' kbps';
      updateFabTitle(live.encodeTag, stats.kbps);
      // 某个平台断开时直接提示（服务端会自动重连，重连期间用户能看到原因）
      var downTargets = (stats.targets || []).filter(function (t) { return t && t.connected === false; });
      if (downTargets.length) {
        var names = downTargets.map(function (t) { return t.provider + '：' + (t.error || '已断开'); }).join('；');
        setMessage('注意：' + names + '（服务端正在自动重连）', true);
      } else {
        setMessage(t('msg.live') + formatDuration(stats.uptimeMs) + ' · ' + stats.kbps + ' kbps');
      }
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
    // 用户主动停止（或不可自愈的失败）：关掉自愈、放掉采集轨道
    wantLive = false;
    keepStream = null;
    resumeAttempt = 0;
    if (resumeTimer) { clearTimeout(resumeTimer); resumeTimer = 0; }
    releaseWakeLock();
    // 停播时把诊断浮层一起收起（它的用途就是排查推流）
    if (diagPanel) diagPanel.hidden = true;
    if (!live) return;
    if (live) report('stop', reason || '');
    var state = live;
    live = null;
    console.warn('[webmc-live] stop:', reason || '(no reason)', 'wsState=' + (state.ws && state.ws.readyState));
    try {
      if (state.ws && state.ws.readyState === 1 && reason) {
        state.ws.send(JSON.stringify({ type: 'stop', reason: reason }));
      }
    } catch (e) { }
    detachLive(state);
    state.stream.getTracks().forEach(function (track) { try { track.stop(); } catch (e) {} });
    fab.hidden = true;
    button.classList.remove('live-on');
    syncBodyState();
    releaseFocusFrom(null);
    showPlayBar();
    startButton.disabled = false;
    if (reason) setMessage(reason, false);
    focusGame();
  }

  /** 拆掉「推流管线」（WS/编码器/定时器），**保留采集轨道**（自动重连要用）。 */
  function detachLive(state) {
    if (!state) return;
    state.detaching = true;
    clearInterval(state.timer);
    if (state.tickTimer) { clearInterval(state.tickTimer); state.tickTimer = 0; }
    if (state.statsTimer) { clearInterval(state.statsTimer); state.statsTimer = 0; }
    if (state.pumpTimeout) clearTimeout(state.pumpTimeout);
    state.encoders.forEach(function (encoder) {
      try { encoder.flush(); } catch (e) { /* ignore */ }
      try { encoder.close(); } catch (e) { /* ignore */ }
    });
    try { state.ws && state.ws.close(); } catch (e) { /* ignore */ }
  }

  /**
   * 连接断了（WS 断开 / 出错）。
   * 7×24 的目标：**不结束直播**，而是保留采集轨道、退避后重建会话继续推。
   * 真正没法自愈的情况（画面轨道都没了）才回到弹窗让用户手动重开。
   */
  function onConnectionLost(reason) {
    var state = live;
    if (!state) return;
    report('ws-lost', reason);
    if (!wantLive) { stop(reason); return; }
    keepStream = state.stream;
    lastWantAudio = !!state.audioConfig;
    detachLive(state);
    live = null;
    syncBodyState();
    resumeAttempt += 1;
    var delay = Math.min(15000, 1000 * Math.pow(2, Math.min(resumeAttempt - 1, 4)));
    fab.hidden = false;
    fabText.textContent = '重连中…';
    setMessage('推流中断（' + reason + '），' + Math.round(delay / 1000) + ' 秒后自动重连（第 ' + resumeAttempt + ' 次）', true);
    if (resumeTimer) clearTimeout(resumeTimer);
    resumeTimer = setTimeout(function () { resumeTimer = 0; resumeOnce(); }, delay);
  }

  async function resumeOnce() {
    if (!wantLive) return;
    if (resumeAttempt > 20) {
      // 重试 20 次大约 20 分钟都接不上：别再让采集轨道挂着采（那才是真正的资源占用）
      report('reconnect-giveup', '连续 ' + resumeAttempt + ' 次失败');
      wantLive = false;
      keepStream = null;
      setMessage('连续重连失败，已停止推流并释放画面采集。请检查网络/密钥后重新开播', true);
      ensureDialogOpen();
      return;
    }
    var stream = keepStream;
    var videoTrack = stream && stream.getVideoTracks()[0];
    if (!stream || !videoTrack || videoTrack.readyState !== 'live') {
      // 采集断了（游戏 iframe 重载 / 用户停止共享）：没法自己恢复，交回用户
      wantLive = false;
      keepStream = null;
      setMessage('画面采集已中断，无法自动恢复，请点「开始直播」重新开播', true);
      ensureDialogOpen();
      return;
    }
    report('reconnect-attempt', '#' + resumeAttempt);
    try {
      setMessage('正在自动重连…（第 ' + resumeAttempt + ' 次尝试）');
      var created = await createSession(lastWantAudio);
      await beginPush(created, stream, lastWantAudio);
      report('reconnect-ok', 'session=' + created.id);
      setMessage('已自动重连，继续推流', false);
    } catch (e) {
      console.warn('[webmc-live] resume failed:', e && e.message);
      report('reconnect-fail', errorText(e));
      resumeAttempt += 1;
      var delay = Math.min(15000, 1000 * Math.pow(2, Math.min(resumeAttempt - 1, 4)));
      setMessage('重连失败（' + errorText(e) + '），' + Math.round(delay / 1000) + ' 秒后重试', true);
      if (resumeTimer) clearTimeout(resumeTimer);
      resumeTimer = setTimeout(function () { resumeTimer = 0; resumeOnce(); }, delay);
    }
  }

  /** 屏幕唤醒锁：7×24 挂着播时别让系统休眠（拿不到就算了）。 */
  async function acquireWakeLock() {
    try {
      if (!navigator.wakeLock || wakeLock) return;
      wakeLock = await navigator.wakeLock.request('screen');
      wakeLock.addEventListener('release', function () { wakeLock = null; });
    } catch (e) { /* 用户没允许 / 不支持 */ }
  }

  function releaseWakeLock() {
    try { if (wakeLock) wakeLock.release(); } catch (e) { /* ignore */ }
    wakeLock = null;
  }

  function errorText(e) {
    if (!e) return '未知错误';
    if (e.name === 'NotAllowedError') return '您取消了屏幕共享，未开始推流。';
    if (e.name === 'NotSupportedError') return '当前浏览器不支持所需的采集能力，请使用 Chrome / Edge。';
    return e.message || String(e);
  }

  async function api(path, options) {
    if (path.indexOf('/live') === 0) path = API_BASE + path.slice('/live'.length);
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

  var authCheckBusy = false;
  button.addEventListener('click', function () {
    if (live || authCheckBusy) return;
    authCheckBusy = true;
    ensureAuthorizedAndOpen().then(finishAuthCheck, finishAuthCheck);
    function finishAuthCheck() {
      authCheckBusy = false;
    }
  });
  if (authForm && authInput) {
    authForm.addEventListener('submit', async function (event) {
      event.preventDefault();
      var candidate = authInput.value.trim();
      if (!candidate) {
        setAuthMessage(t('auth.empty'), true);
        authInput.focus();
        return;
      }
      if (authSubmit) authSubmit.disabled = true;
      setAuthMessage(t('auth.checking'), false);
      var prev = token;
      token = candidate;
      try {
        await api('/live/api/providers');
        authorizedToken = candidate;
        storeToken(candidate);
        setAuthMessage('');
        closeAuthDialog();
        authInput.value = '';
        openDialog();
      } catch (e) {
        token = prev;
        if (e && e.name === 'Unauthorized') setAuthMessage(t('auth.invalid'), true);
        else setAuthMessage(errorText(e), true);
        authInput.focus();
      } finally {
        if (authSubmit) authSubmit.disabled = false;
      }
    });
  }
  var authClose = document.getElementById('live-auth-close');
  var authCancel = document.getElementById('live-auth-cancel');
  if (authClose) authClose.addEventListener('click', closeAuthDialog);
  if (authCancel) authCancel.addEventListener('click', closeAuthDialog);
  if (authDialog) authDialog.addEventListener('cancel', function (event) { event.preventDefault(); closeAuthDialog(); });
  document.getElementById('live-close').addEventListener('click', closeDialog);
  document.getElementById('live-cancel').addEventListener('click', closeDialog);
  selectProvider.addEventListener('change', refreshLimits);
  if (selectProvider2) selectProvider2.addEventListener('change', refreshLimits);
  form.addEventListener('submit', function (event) {
    event.preventDefault();
    // 用户手动开播 = 重新按 1080p 试（自动降档只针对本次会话）
    forceOutputHeight = 0;
    autoDownscaled = false;
    start();
  });
  document.getElementById('live-fab-stop').addEventListener('click', function () { stop('已停止直播'); });
  // 悬浮条只有「全屏」+「停止」。为什么全屏要用户自己点：
  // 屏幕共享的授权弹框会让浏览器退出全屏，而全屏请求只能落在用户点击手势里。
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
      encode: live.videoConfig ? { codec: live.videoConfig.codec, width: live.videoConfig.width, height: live.videoConfig.height, bitrate: live.videoConfig.bitrate } : null,
      rateMode: live.rateMode, measuredKbps: live.measuredKbps, bitrateUsed: live.bitrateUsed,
      tsNudged: live.tsNudged, overFpsDropped: live.overFpsDropped, maxJitterUs: live.maxJitterUs,
      framesIn: live.framesIn, dropped: live.dropped, outputFps: live.outputFps,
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
  syncAudio();
  button.hidden = false;
})();
