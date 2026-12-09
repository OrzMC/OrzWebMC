package orzmc.webmc

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.Json

/** 播放壳（`/play`）的 HTML。直播相关片段由 [orzmc.webmc.live.LiveRelay] 提供，未启用时为空串。 */
internal object PlayPage {

    /** 直播模块注入的片段；未启用直播时全部为空。 */
    data class LiveFragments(
        val button: String = "",
        val dialog: String = "",
        val styles: String = "",
        val script: String = "",
    )

    fun render(
        entry: VersionEntry,
        serverLabel: String,
        rawQuery: String,
        backHref: String,
        full: Boolean,
        live: LiveFragments = LiveFragments(),
    ): String {
        val shellClass = if (full) "play-shell full" else "play-shell"
        val sizeLabel = if (full) "小窗" else "全屏"
        return """
            <!doctype html>
            <html lang="zh-CN"><head>
            <meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
            <meta name="color-scheme" content="dark">
            <title>${esc(displayName(entry.info))} · OrzMC</title>
            <style>
              :root{color-scheme:dark;--bg:#05060a;--line:#2a2e3a;--text:#f4f4f5;--muted:#9ca3af;--accent:#8b5cf6;--accent-soft:#c4b5fd;--pad:clamp(10px,2vw,22px)}
              *{box-sizing:border-box}
              html,body{height:100%;margin:0;background:var(--bg);color:var(--text);overflow:hidden}
              body{font:14px/1.45 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"Noto Sans SC",sans-serif}
              .play-root{display:flex;align-items:center;justify-content:center;height:100%;padding:var(--pad)}
              .play-shell{display:flex;flex-direction:column;gap:10px;width:100%;max-width:1180px;height:calc(100vh - var(--pad) * 2);max-height:820px;transition:max-width .2s ease,height .2s ease}
              .play-shell.full{position:fixed;inset:0;z-index:1;width:100vw;max-width:none;height:100vh;max-height:none;gap:0;background:#000}
              .play-bar{display:flex;align-items:center;gap:8px;flex:0 0 auto;min-height:46px;padding:4px 8px 4px 5px;border:1px solid var(--line);border-radius:12px;background:rgba(17,19,26,.9);backdrop-filter:blur(12px)}
              .play-shell.full .play-bar{position:absolute;top:10px;left:50%;z-index:20;width:min(780px,calc(100% - 20px));transform:translateX(-50%);box-shadow:0 12px 40px rgba(0,0,0,.45);background:rgba(12,14,20,.88)}
              .back{display:grid;place-items:center;width:34px;height:34px;flex:0 0 auto;border-radius:9px;color:var(--muted);font-size:20px;line-height:1}
              .back:hover{background:#232735;color:var(--text)}
              .titles{display:flex;flex-direction:column;min-width:0;flex:1 1 auto;padding:0 2px}
              .titles strong{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:13px;font-weight:650}
              .titles span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;color:var(--muted);font-size:11px}
              .actions{display:flex;align-items:center;gap:6px;flex:0 0 auto}
              .bar-button{height:32px;padding:0 11px;border:1px solid #343949;border-radius:8px;background:#171a24;color:#d7dae2;font:inherit;font-size:12px;font-weight:650;cursor:pointer;transition:background .15s,border-color .15s,color .15s}
              .bar-button:hover{border-color:#4c3a76;background:#232735;color:#fff}
              .bar-button.primary{border-color:#5b3b9a;background:#2b1c4a;color:#ddd0ff}
              .stage{position:relative;flex:1 1 auto;min-height:0;overflow:hidden;border:1px solid var(--line);border-radius:14px;background:#000;box-shadow:0 24px 80px rgba(0,0,0,.42)}
              .play-shell.full .stage{position:absolute;inset:0;border:0;border-radius:0;box-shadow:none}
              .stage iframe{display:block;width:100%;height:100%;border:0;background:#000}
              .loading{position:absolute;inset:0;z-index:10;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:9px;padding:24px;text-align:center;background:radial-gradient(600px 300px at 50% 35%,rgba(109,40,217,.16),transparent 70%),#08090d;transition:opacity .3s ease,visibility .3s ease}
              .loading.hidden{opacity:0;visibility:hidden;pointer-events:none}
              .spinner{width:30px;height:30px;border:2px solid rgba(196,181,253,.18);border-top-color:var(--accent-soft);border-radius:50%;animation:spin .9s linear infinite}
              .loading h2{margin:2px 0 0;font-size:16px;letter-spacing:-.01em;font-weight:650}
              .loading p{margin:0;color:var(--muted);font-size:12px;max-width:460px}
              .loadbar{width:min(280px,65%);height:3px;margin-top:5px;border-radius:99px;background:#1c2030;overflow:hidden}
              .loadbar i{display:block;width:38%;height:100%;border-radius:inherit;background:linear-gradient(90deg,transparent,var(--accent-soft),transparent);animation:slide 1.4s ease-in-out infinite}
              .elapsed{color:#70788a;font-size:11px;font-variant-numeric:tabular-nums}
              @keyframes spin{to{transform:rotate(360deg)}}
              @keyframes slide{0%{transform:translateX(-130%)}100%{transform:translateX(360%)}}
              @media (max-width:640px){.play-bar{min-height:44px}.bar-button{padding:0 9px}.titles span{display:none}.play-shell{height:calc(100vh - var(--pad) * 2)}}
            </style>${live.styles}</head><body>
            <div class="play-root">
              <div id="shell" class="$shellClass">
                <header class="play-bar">
                  <a class="back" href="${esc(backHref)}" title="返回版本列表" aria-label="返回版本列表">←</a>
                  <div class="titles">
                    <strong>${esc(displayName(entry.info))}</strong>
                    <span>${esc(serverLabel)}</span>
                  </div>
                  <div class="actions">
                    <button id="reload" class="bar-button" type="button" title="重新加载客户端">刷新</button>
                    <button id="size" class="bar-button primary" type="button" aria-pressed="$full">$sizeLabel</button>${live.button}
                  </div>
                </header>
                <main class="stage">
                  <iframe id="game" title="${esc(entry.info.name)}" data-src="/play/raw?${esc(rawQuery)}"
                    allow="fullscreen; gamepad; pointer-lock; keyboard-map; keyboard-lock; clipboard-write; autoplay" allowfullscreen></iframe>
                  <div id="loading" class="loading" role="status" aria-live="polite">
                    <div class="spinner" aria-hidden="true"></div>
                    <h2>正在加载客户端</h2>
                    <p>首次加载可能需要 10–60 秒；客户端文件较大，请稍候。</p>
                    <div class="loadbar" aria-hidden="true"><i></i></div>
                    <span id="elapsed" class="elapsed">0 秒</span>
                  </div>
                </main>
              </div>
            </div>${live.dialog}
            <script>
            (function(){
              var shell=document.getElementById('shell');
              var frame=document.getElementById('game');
              var loading=document.getElementById('loading');
              var elapsed=document.getElementById('elapsed');
              var sizeButton=document.getElementById('size');
              var reloadButton=document.getElementById('reload');
              var started=0, ticker=0;
              function setLoading(on){
                loading.classList.toggle('hidden',!on);
                loading.setAttribute('aria-hidden',on?'false':'true');
              }
              // 键盘事件只发给文档焦点所在的 frame：工具条按钮被点过后焦点留在外层，
              // 这时按 / 或 WASD 客户端都收不到，所以每次操作完都把焦点还给客户端。
              function focusGame(){
                try{frame.contentWindow.focus();}catch(e){try{frame.focus();}catch(e2){}}
              }
              function updateElapsed(){
                var n=Math.floor((Date.now()-started)/1000);
                elapsed.textContent=n+' 秒';
                if(n>45){elapsed.textContent=n+' 秒 · 首次加载较慢，仍在等待…';}
              }
              function beginLoad(){
                started=Date.now();
                updateElapsed();
                clearInterval(ticker);
                ticker=setInterval(updateElapsed,1000);
                setLoading(true);
              }
              frame.addEventListener('load',function(){
                clearInterval(ticker);
                setTimeout(function(){setLoading(false);},350);
                focusGame();
              });
              beginLoad();
              frame.src=frame.getAttribute('data-src');
              // 全屏 = CSS 铺满 + 真全屏（Fullscreen API）：
              // 只有真全屏才能让浏览器把自己的标签栏/任务栏让出来，视口高度才会到 1080，
              // 游戏 canvas 跟着变大 → 推流才能升到 1080p，画面比例也才是 16:9。
              // 抽成 window.__webmcPlay.setFull()：直播间（live 模块）要用同一条路径，
              // 不再自己改宿主的 class / 按钮文案。
              // 游戏里 Esc 是"退出聊天/关闭菜单"，但浏览器把 Esc 保留成"退出全屏"，
              // 导致玩家一按 Esc 就掉出全屏。Keyboard Lock 能在全屏时把 Esc 交给页面，
              // 这样 Esc 只作用于游戏；要退出全屏请点「小窗」或按 F11。
              function lockEscForGame(){
                try{
                  if(navigator.keyboard&&navigator.keyboard.lock){
                    navigator.keyboard.lock(['Escape']).catch(function(e){
                      console.warn('[webmc-play] keyboard.lock(Escape) failed:',e&&e.message);
                    });
                  }
                }catch(e){console.warn('[webmc-play] keyboard.lock threw:',e&&e.message);}
              }
              function unlockEsc(){
                try{ if(navigator.keyboard&&navigator.keyboard.unlock){ navigator.keyboard.unlock(); } }catch(e){}
              }
              function setFull(full){
                full=!!full;
                shell.classList.toggle('full',full);
                sizeButton.textContent=full?'小窗':'全屏';
                sizeButton.setAttribute('aria-pressed',String(full));
                // 用 documentElement 而不是 shell：直播间悬浮条在 shell 外面，
                // 只让 shell 进全屏会把它们藏掉。整页全屏 = 相当于按 F11，视口高度才到 1080。
                try{
                  if(full&&document.documentElement.requestFullscreen){
                    document.documentElement.requestFullscreen().then(function(){
                      lockEscForGame();
                    }).catch(function(e){
                      console.warn('[webmc-play] requestFullscreen failed:',e&&e.message);
                    });
                  }else if(!full&&document.fullscreenElement){
                    unlockEsc();
                    document.exitFullscreen().catch(function(e){
                      console.warn('[webmc-play] exitFullscreen failed:',e&&e.message);
                    });
                  }else if(!full){
                    unlockEsc();
                  }
                }catch(e){console.warn('[webmc-play] fullscreen threw:',e&&e.message);}
                focusGame();
              }
              // 用户按 F11 等方式自行退出全屏时也要解锁 Esc
              // 同时把键盘焦点还给游戏：进/退全屏会让焦点落到外层文档，游戏收不到按键
              document.addEventListener('fullscreenchange',function(){
                if(!document.fullscreenElement){
                  unlockEsc();
                  // 浏览器自带的「退出全屏」（悬浮 X 按钮 / F11 / Esc）绕过了我们的按钮，
                  // 这里把页面的 .full 与按钮文案同步回来，否则会一直显示「小窗」。
                  if(shell.classList.contains('full')){
                    shell.classList.remove('full');
                    sizeButton.textContent='全屏';
                    sizeButton.setAttribute('aria-pressed','false');
                  }
                }
                if(document.activeElement&&document.activeElement.blur){ try{document.activeElement.blur();}catch(e){} }
                setTimeout(focusGame,0);
              });
              window.__webmcPlay={
                setFull:setFull,
                isFull:function(){return shell.classList.contains('full');}
              };
              sizeButton.addEventListener('click',function(){
                setFull(!shell.classList.contains('full'));
              });
              reloadButton.addEventListener('click',function(){
                beginLoad();
                frame.src=frame.getAttribute('data-src');
                focusGame();
              });
            })();
            </script>${live.script}
            </body></html>
        """.trimIndent()
    }
}

// ---- 共享的 HTML/URL 小工具（原来在 Routes.kt 的私有函数） ----

internal fun esc(s: String): String = s
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")

internal fun js(s: String): String = Json.encodeToString(kotlinx.serialization.serializer<String>(), s)

internal fun enc(s: String): String = URLEncoder.encode(s, StandardCharsets.UTF_8)

internal fun displayName(info: VersionInfo): String {
    val name = info.name.trim()
    return if (name.contains(info.id, ignoreCase = true)) name else "$name · ${info.id}"
}
