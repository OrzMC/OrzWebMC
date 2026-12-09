import fs from 'fs';

// ---------- CSS：全屏就自动隐藏，不再要求「推流中」 ----------
const C = 'live/src/main/resources/orzmc/webmc/live/live.css';
let c = fs.readFileSync(C, 'utf8');
const oldCss = `/* ---- 只有「全屏」时顶部工具栏才会盖住游戏：推流时几秒不动鼠标就淡出，动一下再出来。
       小窗状态下工具栏在画面上方、不遮挡游戏，保持常显。 ---- */
.play-shell.full.live-streaming .play-bar{opacity:0;pointer-events:none;transition:opacity .35s ease}
.play-shell.full.live-streaming .play-bar.live-show{opacity:1;pointer-events:auto}`;
const newCss = `/* ---- 全屏时顶部工具栏会盖住游戏：几秒不动鼠标就淡出，动一下再出来（与是否推流无关）。
       小窗状态下工具栏在画面上方、不遮挡游戏，保持常显。 ---- */
.play-shell.full .play-bar{opacity:0;pointer-events:none;transition:opacity .35s ease}
.play-shell.full .play-bar.live-show{opacity:1;pointer-events:auto}`;
if (!c.includes(oldCss)) throw new Error('css missing');
c = c.replace(oldCss, newCss);
fs.writeFileSync(C, c);

// ---------- JS：自动隐藏改成由「是否全屏」驱动 ----------
const F = 'live/src/main/resources/orzmc/webmc/live/live.js';
let s = fs.readFileSync(F, 'utf8');
function rep(a, b) { if (!s.includes(a)) throw new Error('miss: ' + JSON.stringify(a.slice(0, 70))); s = s.replace(a, b); }

rep(`  function showPlayBar(bar) {
    if (!bar) return;
    bar.classList.add('live-show');
    clearTimeout(barHideTimer);
    barHideTimer = setTimeout(function () {
      // 淡出后按钮不可见，焦点必须还给游戏
      releaseFocusFrom(bar);
      bar.classList.remove('live-show');
    }, 2500);
  }

  function attachPlayBarAutoHide() {
    var bar = document.querySelector('.play-bar');
    if (!bar) return;
    document.addEventListener('pointermove', function () {
      if (!live) return;
      showPlayBar(bar);
    }, { passive: true });
    if (live) showPlayBar(bar);
  }`,
`  var playBarEl = null;
  var playBarObserver = null;

  function shellIsFull() {
    return !!(shell && shell.classList.contains('full'));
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

  function attachPlayBarAutoHide() {
    if (playBarEl) return;
    playBarEl = document.querySelector('.play-bar');
    if (!playBarEl) return;
    document.addEventListener('pointermove', function () { showPlayBar(); }, { passive: true });
    // 进退全屏时 shell 的 class 会变：跟着开始/停止隐藏计时
    if (shell && typeof MutationObserver === 'function') {
      playBarObserver = new MutationObserver(function () { showPlayBar(); });
      playBarObserver.observe(shell, { attributes: true, attributeFilter: ['class'] });
    }
    showPlayBar();
  }`);

// 停播时不再强制清掉 live-show，交给 showPlayBar 按是否全屏决定
rep(`    if (shell) shell.classList.remove('live-streaming');
    releaseFocusFrom(null);
    var barEl = document.querySelector('.play-bar');
    if (barEl) barEl.classList.remove('live-show');
    clearTimeout(barHideTimer);`,
`    if (shell) shell.classList.remove('live-streaming');
    releaseFocusFrom(null);
    showPlayBar();`);

// 开播处保留调用（现在是幂等的）
rep(`    releaseFocusFrom(button);
    attachPlayBarAutoHide();`,
`    releaseFocusFrom(button);
    attachPlayBarAutoHide();
    showPlayBar();`);

// 初始化时就挂上（不必等开播）
rep(`  if (frame) {
    frame.addEventListener('load', attachFrameHotkeys);
    attachFrameHotkeys();
  }`, `  attachPlayBarAutoHide();
`);

fs.writeFileSync(F, s);
console.log('ok');
