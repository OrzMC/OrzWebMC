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
        embedSrc: String = "",
        live: LiveFragments = LiveFragments(),
    ): String {
        val shellClass = if (full) "play-shell full" else "play-shell"
        val sizeLabel = if (full) "小窗" else "全屏"
        return """
            <!doctype html>
            <html lang="zh-CN"><head>
            <meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
            <meta name="color-scheme" content="dark">
            <title>${esc(displayName(entry.info))} · OrzWebMC</title>
            ${Branding.FAVICON_LINKS}
            <style>
              :root{color-scheme:dark;--bg:#05060a;--line:#2a2e3a;--text:#f4f4f5;--muted:#9ca3af;--accent:#8b5cf6;--accent-soft:#c4b5fd;--pad:clamp(10px,2vw,22px)}
              *{box-sizing:border-box}
              html,body{height:100%;margin:0;background:var(--bg);color:var(--text);overflow:hidden;-webkit-text-size-adjust:100%}
              body{font:14px/1.45 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"Noto Sans SC",sans-serif}
              .play-root{display:flex;align-items:center;justify-content:center;height:100%;height:100dvh;padding:max(var(--pad),env(safe-area-inset-top)) max(var(--pad),env(safe-area-inset-right)) max(var(--pad),env(safe-area-inset-bottom)) max(var(--pad),env(safe-area-inset-left))}
              .play-shell{display:flex;flex-direction:column;gap:10px;width:100%;max-width:1180px;height:100%;max-height:820px;transition:max-width .2s ease,height .2s ease}
              .play-shell.full{position:fixed;inset:0;z-index:1;width:100vw;max-width:none;height:100vh;height:100dvh;max-height:none;gap:0;background:#000}
              .play-bar{display:flex;align-items:center;gap:8px;flex:0 0 auto;min-height:46px;padding:4px 8px 4px 5px;border:1px solid var(--line);border-radius:12px;background:rgba(17,19,26,.9);backdrop-filter:blur(12px)}
              .play-shell.full .play-bar{position:absolute;top:max(10px,env(safe-area-inset-top));left:50%;z-index:20;width:min(780px,calc(100% - 20px));transform:translateX(-50%);box-shadow:0 12px 40px rgba(0,0,0,.45);background:rgba(12,14,20,.88)}
              .back{display:grid;place-items:center;width:34px;height:34px;flex:0 0 auto;border-radius:9px;color:var(--muted);text-decoration:none;line-height:1}
              .back:hover{background:#232735;color:var(--text)}
              .icon{width:16px;height:16px;flex:0 0 auto;fill:none;stroke:currentColor;stroke-width:2;stroke-linecap:round;stroke-linejoin:round}
              .back .icon{width:18px;height:18px}
              .brand-icon{display:block;width:30px;height:30px;flex:0 0 auto}
              .titles{display:flex;flex-direction:column;min-width:0;flex:1 1 auto;padding:0 2px}
              .titles strong{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:13px;font-weight:650}
              .titles span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;color:var(--muted);font-size:11px}
              .actions{display:flex;align-items:center;gap:6px;flex:0 0 auto}
              .bar-button{display:inline-flex;align-items:center;justify-content:center;gap:5px;height:32px;padding:0 11px;border:1px solid #343949;border-radius:8px;background:#171a24;color:#d7dae2;font:inherit;font-size:12px;font-weight:650;cursor:pointer;transition:background .15s,border-color .15s,color .15s;-webkit-tap-highlight-color:transparent;touch-action:manipulation}
              .bar-button .icon{width:14px;height:14px}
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
              .share-popover{position:fixed;z-index:90;min-width:212px;padding:6px;border:1px solid rgba(255,255,255,.12);border-radius:13px;background:rgba(24,27,36,.97);color:var(--text);box-shadow:0 18px 50px rgba(0,0,0,.55),0 2px 8px rgba(0,0,0,.3);backdrop-filter:blur(18px);animation:share-pop .12s ease}
              .share-popover[hidden]{display:none}
              .share-popover:before{content:"";position:absolute;top:-5px;left:calc(var(--share-arrow-x,22px) - 5px);width:10px;height:10px;background:#181b24;border-left:1px solid rgba(255,255,255,.12);border-top:1px solid rgba(255,255,255,.12);transform:rotate(45deg);border-radius:2px 0 0 0}
              .share-popover.above:before{top:auto;bottom:-5px;transform:rotate(225deg);border-radius:0 2px 0 0}
              .share-item{display:flex;align-items:center;gap:10px;width:100%;height:36px;padding:0 10px;border:0;border-radius:8px;background:transparent;color:#e5e7eb;font:inherit;font-size:13px;font-weight:500;text-align:left;cursor:pointer;white-space:nowrap;transition:background .12s,color .12s}
              .share-item:hover,.share-item:focus-visible{background:rgba(255,255,255,.1);color:#fff;outline:none}
              .share-item .icon{width:16px;height:16px;color:#aeb6c8}
              .share-item:hover .icon,.share-item:focus-visible .icon{color:#fff}
              .share-item .icon-fill{fill:currentColor;stroke:none}
              .share-sep{height:1px;margin:5px 6px;background:rgba(255,255,255,.1)}
              .share-sep[hidden]{display:none}
              @keyframes share-pop{from{opacity:0;transform:translateY(-4px) scale(.98)}to{opacity:1;transform:none}}
              .toast{position:fixed;left:50%;bottom:max(24px,env(safe-area-inset-bottom));z-index:80;max-width:calc(100vw - 32px);padding:9px 14px;border:1px solid #343949;border-radius:10px;background:rgba(17,19,26,.96);color:#e5e7eb;font-size:12px;font-weight:600;box-shadow:0 12px 32px rgba(0,0,0,.45);opacity:0;visibility:hidden;transform:translate(-50%,12px);transition:opacity .2s ease,transform .2s ease,visibility .2s ease;pointer-events:none;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
              .toast.show{opacity:1;visibility:visible;transform:translate(-50%,0)}
              @media (max-width:640px){
                .play-bar{gap:6px;min-height:48px;padding:4px 6px 4px 4px}
                .brand-icon{display:none}
                .titles{padding:0}
                .titles span{display:none}
                .titles strong{font-size:12px}
                .back{width:38px;height:38px}
                .actions{gap:4px}
                .actions .bar-button{width:38px;height:38px;padding:0;font-size:0}
                .actions .bar-button span{display:none}
                .actions .bar-button .icon{width:17px;height:17px}
                .stage{border-radius:12px}
                .share-popover{width:min(230px,calc(100vw - 16px));min-width:0}
                .share-item{height:42px;font-size:14px}
              }
            </style>${live.styles}</head><body>
            <div class="play-root">
              <div id="shell" class="$shellClass">
                <header class="play-bar">
                  <a class="back" href="${esc(backHref)}" title="返回版本列表" aria-label="返回版本列表"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="m12 19-7-7 7-7"/><path d="M19 12H5"/></svg></a>
                  <img class="brand-icon" src="${Branding.SVG_PATH}" width="30" height="30" alt="OrzWebMC">
                  <div class="titles">
                    <strong>${esc(displayName(entry.info))}</strong>
                    <span>${esc(serverLabel)}</span>
                  </div>
                  <div class="actions">
                    <button id="reload" class="bar-button" type="button" title="重新加载客户端"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M21 12a9 9 0 1 1-2.64-6.36"/><path d="M21 3v6h-6"/></svg><span>刷新</span></button>
                    <button id="size" class="bar-button primary" type="button" aria-pressed="$full" title="切换全屏/小窗"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M8 3H5a2 2 0 0 0-2 2v3"/><path d="M21 8V5a2 2 0 0 0-2-2h-3"/><path d="M3 16v3a2 2 0 0 0 2 2h3"/><path d="M16 21h3a2 2 0 0 0 2-2v-3"/></svg><span id="size-label">$sizeLabel</span></button>${live.button}
                    <button id="share" class="bar-button" type="button" title="分享" aria-haspopup="menu" aria-expanded="false"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><circle cx="18" cy="5" r="3"/><circle cx="6" cy="12" r="3"/><circle cx="18" cy="19" r="3"/><line x1="8.59" y1="13.51" x2="15.42" y2="17.49"/><line x1="15.41" y1="6.51" x2="8.59" y2="10.49"/></svg><span>分享</span></button>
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
            <div id="share-popover" class="share-popover" role="menu" aria-label="分享方式" hidden>
              <button type="button" class="share-item" id="share-copy-link" role="menuitem"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71"/><path d="M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71"/></svg><span>复制链接</span></button>
              <button type="button" class="share-item" id="share-copy-embed" role="menuitem"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="m16 18 6-6-6-6"/><path d="m8 6-6 6 6 6"/></svg><span>复制嵌入代码</span></button>
              <div class="share-sep" role="separator"></div>
              <button type="button" class="share-item" data-platform="x" role="menuitem"><svg class="icon icon-fill" viewBox="0 0 24 24" aria-hidden="true"><path d="M18.9 2H22l-6.8 7.8L23 22h-6.2l-4.9-6.4L6.3 22H3.2l7.3-8.3L1.5 2h6.4l4.4 5.8L18.9 2Zm-1.1 18h1.7L7.1 3.9H5.3L17.8 20Z"/></svg><span>分享到 X</span></button>
              <button type="button" class="share-item" data-platform="telegram" role="menuitem"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="m22 2-7 20-4-9-9-4Z"/><path d="M22 2 11 13"/></svg><span>分享到 Telegram</span></button>
              <button type="button" class="share-item" data-platform="weibo" role="menuitem"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M7.9 20A9 9 0 1 0 4 16.1L2 22Z"/></svg><span>分享到微博</span></button>
              <button type="button" class="share-item" data-platform="qq" role="menuitem"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2"/><circle cx="9" cy="7" r="4"/><path d="M22 21v-2a4 4 0 0 0-3-3.87"/><path d="M16 3.13a4 4 0 0 1 0 7.75"/></svg><span>分享到 QQ</span></button>
              <div class="share-sep" id="share-native-sep" hidden role="separator"></div>
              <button type="button" class="share-item" id="share-native" hidden role="menuitem"><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><circle cx="18" cy="5" r="3"/><circle cx="6" cy="12" r="3"/><circle cx="18" cy="19" r="3"/><line x1="8.59" y1="13.51" x2="15.42" y2="17.49"/><line x1="15.41" y1="6.51" x2="8.59" y2="10.49"/></svg><span>系统分享</span></button>
            </div>
            <div id="toast" class="toast" role="status" aria-live="polite"></div>
            <script>
            (function(){
              var shell=document.getElementById('shell');
              var frame=document.getElementById('game');
              var loading=document.getElementById('loading');
              var elapsed=document.getElementById('elapsed');
              var sizeButton=document.getElementById('size');
              var sizeLabel=document.getElementById('size-label');
              var reloadButton=document.getElementById('reload');
              var shareButton=document.getElementById('share');
              var sharePopover=document.getElementById('share-popover');
              var toast=document.getElementById('toast');
              var started=0, ticker=0, toastTimer=0;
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
              function showToast(text){
                toast.textContent=text;
                toast.classList.add('show');
                clearTimeout(toastTimer);
                toastTimer=setTimeout(function(){toast.classList.remove('show');},2200);
              }
              function legacyCopy(text){
                return new Promise(function(resolve,reject){
                  try{
                    var area=document.createElement('textarea');
                    area.value=text;
                    area.setAttribute('readonly','');
                    area.style.position='fixed';
                    area.style.top='-1000px';
                    document.body.appendChild(area);
                    area.select();
                    var ok=document.execCommand('copy');
                    document.body.removeChild(area);
                    if(ok)resolve();else reject(new Error('copy failed'));
                  }catch(e){reject(e);}
                });
              }
              function copyText(text){
                if(navigator.clipboard&&navigator.clipboard.writeText){
                  return navigator.clipboard.writeText(text).catch(function(){return legacyCopy(text);});
                }
                return legacyCopy(text);
              }
              function embedSnippet(){
                var src=${js(embedSrc)};
                if(src.charAt(0)==='/')src=location.origin+src;
                var safe=src.replace(/&/g,'&amp;').replace(/"/g,'&quot;');
                return '<iframe src="'+safe+'" style="width:100%;aspect-ratio:16/9;border:0" allow="fullscreen; gamepad; pointer-lock; keyboard-map; keyboard-lock; clipboard-write; autoplay" allowfullscreen></iframe>';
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
                if(sizeLabel)sizeLabel.textContent=full?'小窗':'全屏';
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
                    if(sizeLabel)sizeLabel.textContent='全屏';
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
              var shareTitle=${js(displayName(entry.info))};
              var sharePinned=false, shareHoverTimer=0, shareCloseTimer=0;
              function positionSharePopover(){
                if(!sharePopover||sharePopover.hidden||!shareButton)return;
                var rect=shareButton.getBoundingClientRect();
                var pw=sharePopover.offsetWidth, ph=sharePopover.offsetHeight;
                var margin=10, gap=8;
                var left=Math.min(Math.max(margin,rect.right-pw),window.innerWidth-pw-margin);
                var top=rect.bottom+gap, above=false;
                if(top+ph>window.innerHeight-margin&&rect.top-ph-gap>margin){
                  top=rect.top-ph-gap; above=true;
                }
                var arrowX=Math.min(Math.max(rect.left+rect.width/2-left,18),pw-18);
                sharePopover.style.left=Math.round(left)+'px';
                sharePopover.style.top=Math.round(top)+'px';
                sharePopover.style.setProperty('--share-arrow-x',Math.round(arrowX)+'px');
                sharePopover.classList.toggle('above',above);
              }
              function openShare(pinned){
                if(!sharePopover)return;
                clearTimeout(shareCloseTimer);
                sharePopover.hidden=false;
                sharePinned=pinned!==false;
                positionSharePopover();
                if(shareButton)shareButton.setAttribute('aria-expanded','true');
              }
              function closeShare(){
                if(!sharePopover)return;
                sharePopover.hidden=true;
                sharePinned=false;
                if(shareButton)shareButton.setAttribute('aria-expanded','false');
              }
              function scheduleShareClose(delay){
                clearTimeout(shareCloseTimer);
                shareCloseTimer=setTimeout(function(){if(!sharePinned)closeShare();},delay||180);
              }
              function copyWithToast(text,okText){
                copyText(text).then(function(){showToast(okText);},function(){showToast('复制失败，请检查剪贴板权限');});
              }
              function socialShareUrl(platform){
                var url=encodeURIComponent(location.href);
                var title=encodeURIComponent(shareTitle+' · OrzMC');
                if(platform==='x')return 'https://twitter.com/intent/tweet?url='+url+'&text='+title;
                if(platform==='telegram')return 'https://t.me/share/url?url='+url+'&text='+title;
                if(platform==='weibo')return 'https://service.weibo.com/share/share.php?url='+url+'&title='+title;
                if(platform==='qq')return 'https://connect.qq.com/widget/shareqq/index.html?url='+url+'&title='+title;
                return '';
              }
              if(shareButton){
                shareButton.addEventListener('pointerenter',function(event){
                  if(event.pointerType==='touch')return;
                  clearTimeout(shareHoverTimer);
                  shareHoverTimer=setTimeout(function(){if(sharePopover&&sharePopover.hidden)openShare(false);},90);
                });
                shareButton.addEventListener('pointerleave',function(event){
                  if(event.pointerType==='touch')return;
                  clearTimeout(shareHoverTimer);
                  if(sharePopover&&!sharePopover.hidden)scheduleShareClose(180);
                });
                shareButton.addEventListener('click',function(event){
                  event.preventDefault();
                  clearTimeout(shareHoverTimer);
                  if(!sharePopover)return;
                  if(sharePopover.hidden)openShare(true);
                  else if(!sharePinned)sharePinned=true;
                  else closeShare();
                });
              }
              if(sharePopover){
                sharePopover.addEventListener('pointerenter',function(){clearTimeout(shareCloseTimer);});
                sharePopover.addEventListener('pointerleave',function(event){
                  if(event.pointerType==='touch')return;
                  scheduleShareClose(180);
                });
              }
              document.addEventListener('pointerdown',function(event){
                if(!sharePopover||sharePopover.hidden)return;
                if(sharePopover.contains(event.target))return;
                if(shareButton&&shareButton.contains(event.target))return;
                closeShare();
              });
              document.addEventListener('keydown',function(event){
                if(event.key==='Escape'&&sharePopover&&!sharePopover.hidden){
                  closeShare();
                  focusGame();
                }
              });
              window.addEventListener('resize',positionSharePopover);
              document.addEventListener('fullscreenchange',function(){
                setTimeout(function(){if(sharePopover&&!sharePopover.hidden)positionSharePopover();},0);
              });
              var copyLinkButton=document.getElementById('share-copy-link');
              if(copyLinkButton)copyLinkButton.addEventListener('click',function(){
                copyWithToast(location.href,'链接已复制到剪贴板');
                closeShare();
                focusGame();
              });
              var copyEmbedButton=document.getElementById('share-copy-embed');
              if(copyEmbedButton)copyEmbedButton.addEventListener('click',function(){
                copyWithToast(embedSnippet(),'嵌入代码已复制到剪贴板');
                closeShare();
                focusGame();
              });
              Array.prototype.forEach.call(document.querySelectorAll('[data-platform]'),function(btn){
                btn.addEventListener('click',function(){
                  var target=socialShareUrl(btn.getAttribute('data-platform'));
                  if(target)window.open(target,'_blank','noopener,noreferrer');
                  closeShare();
                  focusGame();
                });
              });
              var nativeShareButton=document.getElementById('share-native');
              var nativeShareSep=document.getElementById('share-native-sep');
              if(nativeShareButton&&navigator.share){
                nativeShareButton.hidden=false;
                if(nativeShareSep)nativeShareSep.hidden=false;
                nativeShareButton.addEventListener('click',function(){
                  closeShare();
                  focusGame();
                  navigator.share({title:shareTitle+' · OrzMC',url:location.href}).catch(function(){});
                });
              }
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
