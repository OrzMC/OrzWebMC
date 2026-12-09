import fs from 'fs';
const F = 'live/src/main/resources/orzmc/webmc/live/live.js';
let s = fs.readFileSync(F, 'utf8');
function rep(a, b) { if (!s.includes(a)) throw new Error('miss: ' + a.slice(0, 70)); s = s.replace(a, b); }

// 1) 推流中自动隐藏顶部工具栏
rep(`  function focusGame() {`,
`  /* 推流中把顶部工具栏自动隐藏：鼠标 2.5 秒不动就淡出，动一下再出来。
     注意这是「播放壳」的工具栏（刷新/小窗/直播），不是我们的悬浮条。 */
  var barHideTimer = 0;

  function showPlayBar(bar) {
    if (!bar) return;
    bar.classList.add('live-show');
    clearTimeout(barHideTimer);
    barHideTimer = setTimeout(function () { bar.classList.remove('live-show'); }, 2500);
  }

  function attachPlayBarAutoHide() {
    var bar = document.querySelector('.play-bar');
    if (!bar) return;
    document.addEventListener('pointermove', function () {
      if (!live) return;
      showPlayBar(bar);
    }, { passive: true });
    if (live) showPlayBar(bar);
  }

  function focusGame() {`);

// 2) 开播时加 live-streaming 类（触发淡出）
rep(`    if (inputHidebar) {`, `    if (inputHidebar) {`);

rep(`    button.classList.add('live-on');`, `    button.classList.add('live-on');
    if (shell) shell.classList.add('live-streaming');
    attachPlayBarAutoHide();`);

// 3) 停播时移除
rep(`    button.classList.remove('live-on');`, `    button.classList.remove('live-on');
    if (shell) shell.classList.remove('live-streaming');
    var barEl = document.querySelector('.play-bar');
    if (barEl) barEl.classList.remove('live-show');
    clearTimeout(barHideTimer);`);

fs.writeFileSync(F, s);
console.log('ok');
