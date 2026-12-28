package orzmc.webmc

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import orzmc.webmc.live.LiveRelay
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

@Serializable
internal data class VersionDto(
    val id: String,
    val name: String,
    val protocol: Int,
    val runtime: String,
    val notes: String,
    val playUrl: String,
    val embedUrl: String,
)

fun Application.module(cfg: Config) {
    install(ContentNegotiation) {
        json(Json { prettyPrint = true; ignoreUnknownKeys = true })
    }

    // 直播是独立可插拔模块：没配 token 就不注册任何路由、不占资源。
    val live = cfg.live?.let { LiveRelay(it) }
    // 宿主特有的资源指标：日志目录占用 + 磁盘余量（诊断面板会显示）。
    live?.metricsExtra = { LiveLogging.metrics() }
    live?.install(this)

    val registry = VersionRegistry(cfg.dataDir)
    val patcher = Patcher(cfg.cacheDir)

    routing {
        get("/") {
            val versions = registry.versions
            val token = call.request.queryParameters["token"].orEmpty()
            val server = call.request.queryParameters["server"].orEmpty()
            val defaultId = registry.defaultVersion(cfg.defaultVersion)?.info?.id
            val tokenInput = if (token.isNotBlank()) {
                "<input type=\"hidden\" name=\"token\" value=\"${esc(token)}\">"
            } else ""
            val options = versions.joinToString("") { v ->
                val selected = if (v.info.id == defaultId) " selected" else ""
                "<option value=\"${esc(v.info.id)}\"$selected>${esc(displayName(v.info))}</option>"
            }
            val serverValue = server.ifBlank { cfg.defaultServer.orEmpty() }
            val presets = cfg.serverPresets
            val hasPresets = presets.isNotEmpty()
            val serverOptions = presets.joinToString("") { item ->
                "<button type=\"button\" class=\"combo-option\" role=\"option\" data-value=\"${esc(item)}\">${esc(item)}</button>"
            }
            val comboButton = if (hasPresets) {
                "<button type=\"button\" class=\"combo-toggle\" id=\"server-toggle\" aria-label=\"选择常用服务器\" aria-expanded=\"false\"><svg class=\"icon\" viewBox=\"0 0 24 24\" aria-hidden=\"true\"><path d=\"m6 9 6 6 6-6\"/></svg></button>"
            } else ""
            val serverMenu = if (hasPresets) {
                "<div class=\"combo-menu\" id=\"server-menu\" role=\"listbox\" hidden>$serverOptions</div>"
            } else ""
            val comboClass = if (hasPresets) "combo has-menu" else "combo"
            val comboAttrs = if (hasPresets) {
                " role=\"combobox\" aria-autocomplete=\"list\" aria-expanded=\"false\" aria-controls=\"server-menu\""
            } else ""
            val emptyNote = if (versions.isEmpty()) "<p class=\"empty\">数据目录里还没有客户端版本。</p>" else ""
            val html = """
                <!doctype html>
                <html lang="zh-CN"><head>
                <meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                <meta name="color-scheme" content="dark">
                <title>OrzWebMC · Web 客户端</title>
                ${Branding.FAVICON_LINKS}
                <style>
                  :root{color-scheme:dark;--bg:#090a0e;--panel:#11131a;--line:#272b38;--text:#f4f4f5;--muted:#9ca3af;--accent:#8b5cf6;--accent-2:#6d28d9;--accent-soft:#c4b5fd}
                  *{box-sizing:border-box}
                  html,body{margin:0;min-height:100%;min-height:100dvh;background:var(--bg);color:var(--text);-webkit-text-size-adjust:100%}
                  body{font:15px/1.6 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"Noto Sans SC",sans-serif;background:radial-gradient(900px 520px at 18% -12%,rgba(109,40,217,.24),transparent 62%),radial-gradient(720px 420px at 102% -6%,rgba(59,130,246,.10),transparent 58%),var(--bg)}
                  a{color:var(--accent-soft);text-decoration:none}
                  .icon{width:16px;height:16px;flex:0 0 auto;fill:none;stroke:currentColor;stroke-width:2;stroke-linecap:round;stroke-linejoin:round}
                  .landing{width:min(820px,100%);margin:0 auto;padding:clamp(52px,11vh,120px) 22px 40px}
                  .hero{margin-bottom:26px}
                  .eyebrow{display:inline-flex;align-items:center;gap:8px;color:var(--accent-soft);font-size:12px;font-weight:700;letter-spacing:.14em;text-transform:uppercase}
                  .eyebrow img{display:block;width:42px;height:42px;flex:0 0 auto}
                  h1{font-size:clamp(34px,5.8vw,56px);line-height:1.04;letter-spacing:-.045em;margin:16px 0 12px}
                  .lead{margin:0;color:var(--muted);font-size:15px;line-height:1.6;white-space:nowrap}
                  .panel{margin-top:28px;background:linear-gradient(155deg,rgba(255,255,255,.065),rgba(255,255,255,.02));border:1px solid var(--line);border-radius:18px;padding:16px;box-shadow:0 28px 80px rgba(0,0,0,.32)}
                  .entry{display:flex;gap:10px;align-items:flex-end;flex-wrap:wrap}
                  .field{display:flex;flex:1 1 260px;flex-direction:column;gap:7px;min-width:0}
                  .field.version{flex:0 1 220px}
                  label{font-size:12px;color:#8b93a5;font-weight:600;letter-spacing:.02em}
                  input,select{width:100%;height:48px;padding:0 14px;border:1px solid #343949;border-radius:11px;background:#0e1016;color:var(--text);font:inherit;outline:none;transition:border-color .15s,box-shadow .15s,background .15s}
                  input:hover,select:hover{border-color:#454b5f}
                  input::placeholder{color:#646b7a}
                  input:focus,select:focus{border-color:var(--accent);background:#11131b;box-shadow:0 0 0 3px rgba(139,92,246,.18)}
                  select{appearance:none;background-image:linear-gradient(45deg,transparent 50%,#8b93a5 50%),linear-gradient(135deg,#8b93a5 50%,transparent 50%);background-position:calc(100% - 19px) 50%,calc(100% - 14px) 50%;background-size:5px 5px,5px 5px;background-repeat:no-repeat;padding-right:36px}
                  .combo{position:relative}
                  .combo.has-menu input{padding-right:46px}
                  .combo-toggle{position:absolute;top:4px;right:4px;display:grid;place-items:center;width:40px;height:40px;border:1px solid transparent;border-radius:8px;background:transparent;color:#8b93a5;cursor:pointer;transition:background .15s,color .15s}
                  .combo-toggle:hover{background:#1b1f2b;color:#fff}
                  .combo-toggle .icon{width:16px;height:16px;transition:transform .15s}
                  .combo-toggle[aria-expanded="true"] .icon{transform:rotate(180deg)}
                  .combo-menu{position:absolute;top:calc(100% + 6px);left:0;right:0;z-index:50;max-height:220px;overflow:auto;padding:5px;border:1px solid #343949;border-radius:11px;background:#151822;box-shadow:0 18px 44px rgba(0,0,0,.5);backdrop-filter:blur(12px)}
                  .combo-menu[hidden]{display:none}
                  .combo-option{display:flex;align-items:center;width:100%;padding:9px 10px;border:0;border-radius:7px;background:transparent;color:#d7dae2;font:inherit;font-size:13px;font-weight:500;text-align:left;cursor:pointer;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
                  .combo-option[hidden]{display:none}
                  .combo-option:hover,.combo-option.active{background:#232735;color:#fff}
                  button{cursor:pointer;font:inherit;font-weight:700}
                  .enter{display:inline-flex;align-items:center;justify-content:center;gap:7px;height:48px;padding:0 22px;border:1px solid var(--accent);border-radius:11px;background:linear-gradient(135deg,var(--accent),var(--accent-2));color:#fff;white-space:nowrap;transition:filter .15s,transform .15s,box-shadow .15s}
                  .enter:hover{filter:brightness(1.08);transform:translateY(-1px);box-shadow:0 12px 30px rgba(109,40,217,.32)}
                  .enter:active{transform:translateY(0)}
                  .enter:disabled{cursor:wait;filter:grayscale(.4);opacity:.65;transform:none;box-shadow:none}
                  .enter .icon{width:17px;height:17px}
                  .hint{margin:12px 2px 0;color:#7f8798;font-size:12px;line-height:1.5}
                  .empty{margin:12px 2px 0;color:#fca5a5;font-size:12px}
                  .footer{display:flex;align-items:center;gap:14px;flex-wrap:wrap;margin-top:30px;padding-top:14px;border-top:1px solid rgba(39,43,56,.7);color:#7f8798;font-size:12px}
                  .footer-label{color:#5f6778;font-size:10px;font-weight:700;letter-spacing:.08em;text-transform:uppercase}
                  .footer a{color:#9aa2b2;transition:color .15s}
                  .footer a:hover{color:var(--accent-soft)}
                  @media (max-width:640px){
                    .landing{padding:max(28px,env(safe-area-inset-top)) max(16px,env(safe-area-inset-right)) max(28px,env(safe-area-inset-bottom)) max(16px,env(safe-area-inset-left))}
                    .hero{margin-bottom:20px}
                    .eyebrow{font-size:11px}
                    .eyebrow img{width:34px;height:34px}
                    h1{font-size:clamp(30px,9vw,44px);margin:12px 0 10px}
                    .lead{white-space:normal;font-size:14px}
                    .panel{margin-top:20px;padding:14px;border-radius:16px}
                    input,select{height:50px;font-size:16px}
                    .combo-toggle{top:4px;width:42px;height:42px}
                    .combo-menu{max-height:min(240px,45vh);max-height:min(240px,45dvh)}
                    .combo-option{padding:11px 10px;font-size:15px}
                    .enter{height:50px;font-size:15px}
                    .entry{align-items:stretch}
                    .field.version{flex-basis:100%}
                    .enter{width:100%}
                    .hint{margin-top:10px}
                    .footer{margin-top:22px;gap:12px;padding-top:12px}
                  }
                </style></head><body>
                <main class="landing">
                  <header class="hero">
                    <div class="eyebrow"><img src="${Branding.SVG_PATH}" width="42" height="42" alt="">OrzWebMC · Self-hosted</div>
                    <h1>浏览器直接进服</h1>
                    <p class="lead">填服务器地址，选版本，立即进游戏。</p>
                  </header>
                  <section class="panel">
                    <form id="entry-form" class="entry" method="get" action="/play" autocomplete="off">
                      <div class="field">
                        <label for="server">服务器地址</label>
                        <div id="server-combo" class="$comboClass">
                          <input id="server" name="server" value="${esc(serverValue)}" placeholder="wss://example.com:443" spellcheck="false" autocomplete="off"$comboAttrs>
                          $comboButton$serverMenu
                        </div>
                      </div>
                      <div class="field version">
                        <label for="version">客户端版本</label>
                        <select id="version" name="version">$options</select>
                      </div>
                      $tokenInput
                      <button id="enter" class="enter" type="submit"><span>进入游戏</span><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M5 12h14"/><path d="m12 5 7 7-7 7"/></svg></button>
                    </form>
                    <p class="hint">留空服务器地址进入客户端菜单；首次加载约 10–60 秒。</p>
                    $emptyNote
                  </section>
                  <footer class="footer">
                    <span class="footer-label">API</span>
                    <a href="/api/versions">/api/versions</a>
                    <a href="/api/health">/api/health</a>
                  </footer>
                </main>
                <script>
                (function(){
                  var form=document.getElementById('entry-form');
                  var button=document.getElementById('enter');
                  if(form&&button){
                    form.addEventListener('submit',function(){button.disabled=true;button.textContent='正在打开…';});
                  }
                  var combo=document.getElementById('server-combo');
                  var input=document.getElementById('server');
                  var toggle=document.getElementById('server-toggle');
                  var menu=document.getElementById('server-menu');
                  if(!combo||!input||!menu)return;
                  var options=Array.prototype.slice.call(menu.querySelectorAll('.combo-option'));
                  if(!options.length)return;
                  var active=null;
                  function visibleOptions(){
                    return options.filter(function(btn){return !btn.hidden;});
                  }
                  function setActive(btn){
                    options.forEach(function(item){item.classList.toggle('active',item===btn);});
                    active=btn;
                    if(btn&&btn.scrollIntoView)btn.scrollIntoView({block:'nearest'});
                  }
                  function openMenu(useQuery){
                    var q=useQuery?(input.value||'').trim().toLowerCase():'';
                    options.forEach(function(btn){
                      var value=(btn.getAttribute('data-value')||'').toLowerCase();
                      btn.hidden=!!q&&value.indexOf(q)<0;
                    });
                    if(active&&active.hidden)setActive(null);
                    if(!visibleOptions().length){closeMenu();return;}
                    menu.hidden=false;
                    input.setAttribute('aria-expanded','true');
                    if(toggle)toggle.setAttribute('aria-expanded','true');
                  }
                  function closeMenu(){
                    menu.hidden=true;
                    setActive(null);
                    input.setAttribute('aria-expanded','false');
                    if(toggle)toggle.setAttribute('aria-expanded','false');
                  }
                  function choose(btn){
                    input.value=btn.getAttribute('data-value')||'';
                    closeMenu();
                    input.focus();
                  }
                  function moveActive(direction){
                    var list=visibleOptions();
                    if(!list.length)return;
                    var index=list.indexOf(active);
                    if(index<0)index=direction>0?0:list.length-1;
                    else index=(index+direction+list.length)%list.length;
                    setActive(list[index]);
                  }
                  input.addEventListener('focus',function(){if(menu.hidden)openMenu(false);});
                  input.addEventListener('click',function(){if(menu.hidden)openMenu(false);});
                  input.addEventListener('input',function(){active=null;openMenu(true);});
                  input.addEventListener('keydown',function(event){
                    if(event.key==='ArrowDown'||event.key==='ArrowUp'){
                      event.preventDefault();
                      if(menu.hidden)openMenu(false);
                      moveActive(event.key==='ArrowDown'?1:-1);
                    }else if(event.key==='Enter'){
                      if(!menu.hidden&&active){event.preventDefault();choose(active);}
                    }else if(event.key==='Escape'){
                      closeMenu();
                    }
                  });
                  if(toggle){
                    toggle.addEventListener('click',function(event){
                      event.preventDefault();
                      if(menu.hidden)openMenu(false);else closeMenu();
                      input.focus();
                    });
                  }
                  options.forEach(function(btn){
                    btn.addEventListener('click',function(){choose(btn);});
                  });
                  document.addEventListener('pointerdown',function(event){
                    if(menu.hidden)return;
                    if(combo.contains(event.target))return;
                    closeMenu();
                  });
                })();
                </script>
                </body></html>
            """.trimIndent()
            call.htmlHeaders(cfg)
            call.respondText(html, ContentType.Text.Html)
        }

        get("/play") {
            if (!call.tokenOk(cfg)) return@get
            val entry = registry.byId(call.versionParam(cfg, registry))
            if (entry == null) {
                call.respondText("Unknown version", status = HttpStatusCode.NotFound)
                return@get
            }
            val server = call.request.queryParameters["server"]
                ?: call.request.queryParameters["joinServer"].orEmpty()
            val token = call.request.queryParameters["token"].orEmpty()
            val full = call.request.queryParameters["full"] == "1"
            val rawQuery = buildString {
                append("version=").append(enc(entry.info.id))
                if (server.isNotBlank()) append("&server=").append(enc(server))
                if (token.isNotBlank()) append("&token=").append(enc(token))
            }
            val backHref = if (token.isNotBlank()) "/?token=${enc(token)}" else "/"
            val serverLabel = if (server.isBlank()) "未指定服务器 · 进入客户端菜单" else server
            val embedQuery = buildString {
                append("version=").append(enc(entry.info.id))
                if (server.isNotBlank()) append("&server=").append(enc(server))
                if (token.isNotBlank()) append("&token=").append(enc(token))
            }
            val embedSrc = cfg.publicBaseUrl.orEmpty().trimEnd('/') + "/embed?" + embedQuery
            val html = PlayPage.render(
                entry = entry,
                serverLabel = serverLabel,
                rawQuery = rawQuery,
                backHref = backHref,
                full = full,
                embedSrc = embedSrc,
                live = live?.takeIf { it.enabled }?.let { relay ->
                    PlayPage.LiveFragments(
                        button = relay.renderButtonHtml(),
                        dialog = relay.renderDialogHtml(),
                        styles = relay.renderStyles(),
                        script = relay.renderScript(),
                    )
                } ?: PlayPage.LiveFragments(),
            )
            call.htmlHeaders(cfg, "no-cache")
            call.respondText(html, ContentType.Text.Html)
        }

        // 真正的客户端 HTML：/play 外壳通过 iframe 引用；不直接给最终用户。
        get("/play/raw") {
            if (!call.tokenOk(cfg)) return@get
            val entry = registry.byId(call.versionParam(cfg, registry))
            if (entry == null) {
                call.respondText("Unknown version", status = HttpStatusCode.NotFound)
                return@get
            }
            val file = patcher.prepare(entry)
            call.htmlHeaders(cfg, "public, max-age=3600", allowSelf = true)
            call.response.header(HttpHeaders.ContentType, "text/html; charset=utf-8")
            call.respondFile(file.toFile())
        }

        get("/embed") {
            if (!call.tokenOk(cfg)) return@get
            val entry = registry.byId(call.versionParam(cfg, registry))
            if (entry == null) {
                call.respondText("Unknown version", status = HttpStatusCode.NotFound)
                return@get
            }
            val server = call.request.queryParameters["server"]
                ?: call.request.queryParameters["joinServer"].orEmpty()
            val token = call.request.queryParameters["token"].orEmpty()
            val q = buildString {
                append("version=").append(enc(entry.info.id))
                if (server.isNotBlank()) append("&server=").append(enc(server))
                if (token.isNotBlank()) append("&token=").append(enc(token))
                append("&embed=1")
            }
            val html = """
                <!doctype html><html lang="zh-CN"><head>
                <meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
                <meta name="color-scheme" content="dark">
                <title>${esc(entry.info.name)} · OrzWebMC Embed</title>
                ${Branding.FAVICON_LINKS}
                <style>
                  html,body{height:100%;height:100dvh;margin:0;background:#000;color:#eee;font:14px system-ui,sans-serif;-webkit-text-size-adjust:100%}
                  iframe{display:block;width:100%;height:100%;border:0}
                  .loading{position:fixed;inset:0;z-index:2;display:flex;align-items:center;justify-content:center;flex-wrap:wrap;gap:10px;padding:16px;text-align:center;background:#08090d;color:#9ca3af;transition:opacity .3s}
                  .loading.hidden{opacity:0;pointer-events:none}
                  .loading .brand-icon{width:36px;height:36px;flex:0 0 auto}
                  .spinner{width:22px;height:22px;border:2px solid #2b213e;border-top-color:#c4b5fd;border-radius:50%;animation:spin .9s linear infinite}
                  @keyframes spin{to{transform:rotate(360deg)}}
                </style>
                </head><body>
                <div id="loading" class="loading"><img class="brand-icon" src="${Branding.SVG_PATH}" width="36" height="36" alt=""><div class="spinner"></div><span>正在加载客户端…</span></div>
                <iframe id="game" data-src="/play/raw?${esc(q)}" allow="fullscreen; gamepad; pointer-lock; keyboard-map; keyboard-lock; clipboard-write; autoplay" allowfullscreen></iframe>
                <script>
                (function(){
                  var frame=document.getElementById('game');
                  var loading=document.getElementById('loading');
                  function focusGame(){try{frame.contentWindow.focus();}catch(e){try{frame.focus();}catch(e2){}}}
                  function setParam(k,v){var u=new URL(frame.getAttribute('data-src'),location.href);u.searchParams.set(k,v);frame.setAttribute('data-src',u.toString());loading.classList.remove('hidden');frame.src=u.toString();}
                  window.WebMC={
                    join:function(server){setParam('server',server);},
                    setVersion:function(v){setParam('version',v);},
                    reload:function(){loading.classList.remove('hidden');frame.src=frame.getAttribute('data-src');}
                  };
                  frame.addEventListener('load',function(){
                    loading.classList.add('hidden');
                    focusGame();
                    try{parent.postMessage({type:'webmc:ready',version:${js(entry.info.id)},server:${js(server)}},'*');}catch(e){}
                  });
                  frame.src=frame.getAttribute('data-src');
                })();
                </script></body></html>
            """.trimIndent()
            call.htmlHeaders(cfg)
            call.respondText(html, ContentType.Text.Html)
        }

        get("/api/versions") {
            call.response.header(HttpHeaders.AccessControlAllowOrigin, cfg.corsOrigin)
            val base = cfg.publicBaseUrl.orEmpty()
            call.respond(registry.versions.map { v ->
                VersionDto(
                    id = v.info.id,
                    name = v.info.name,
                    protocol = v.info.protocol,
                    runtime = v.info.runtime,
                    notes = v.info.notes,
                    playUrl = "$base/play?version=${enc(v.info.id)}",
                    embedUrl = "$base/embed?version=${enc(v.info.id)}",
                )
            })
        }

        get("/api/health") {
            val liveJson = if (live != null && live.enabled) {
                ""","live":{"enabled":true,"sessions":${live.sessions.activeCount()}}"""
            } else ""
            call.respondText(
                """{"status":"ok","versions":${registry.versions.size}$liveJson}""",
                ContentType.Application.Json,
            )
        }

        get("/client/{version}/{path...}") {
            if (!call.tokenOk(cfg)) return@get
            val entry = registry.byId(call.parameters["version"])
            if (entry == null) {
                call.respondText("Unknown version", status = HttpStatusCode.NotFound)
                return@get
            }
            val tail = call.parameters.getAll("path")?.joinToString("/")
                ?: call.parameters["path"]
                ?: ""
            if (tail.isBlank()) {
                call.respondText("Not found", status = HttpStatusCode.NotFound)
                return@get
            }
            val relative = Path.of(tail).normalize()
            if (relative.isAbsolute || relative.startsWith("..")) {
                call.respondText("Not found", status = HttpStatusCode.NotFound)
                return@get
            }
            val file = entry.dir.resolve(relative).normalize()
            if (!file.startsWith(entry.dir.normalize()) || !Files.isRegularFile(file)) {
                call.respondText("Not found", status = HttpStatusCode.NotFound)
                return@get
            }
            val ext = file.fileName.toString().substringAfterLast('.', "").lowercase()
            if (ext !in ALLOWED_EXT) {
                call.respondText("Not found", status = HttpStatusCode.NotFound)
                return@get
            }
            call.response.header(HttpHeaders.CacheControl, "public, max-age=31536000, immutable")
            call.respondFile(file.toFile())
        }

        // Only these fixed, packaged public assets are exposed; no data-dir or token lookup.
        get(Branding.SVG_PATH) {
            call.brandingHeaders()
            call.respondBytes(Branding.svg, ContentType.parse("image/svg+xml"))
        }
        get(Branding.PNG_PATH) {
            call.brandingHeaders()
            call.respondBytes(Branding.png, ContentType.Image.PNG)
        }
        get(Branding.ICO_PATH) {
            call.brandingHeaders()
            call.respondBytes(Branding.ico, ContentType.parse("image/x-icon"))
        }
    }
}

private fun ApplicationCall.brandingHeaders() {
    response.header(HttpHeaders.CacheControl, "public, max-age=86400")
    response.header("X-Content-Type-Options", "nosniff")
}

private fun ApplicationCall.versionParam(cfg: Config, registry: VersionRegistry): String? =
    request.queryParameters["version"]?.takeIf { it.isNotBlank() }
        ?: cfg.defaultVersion
        ?: registry.versions.lastOrNull()?.info?.id

private fun ApplicationCall.htmlHeaders(
    cfg: Config,
    cache: String? = null,
    allowSelf: Boolean = false,
) {
    val ancestors = cfg.frameAncestors.trim()
    val frameAncestors = if (allowSelf && ancestors != "*") "'self' $ancestors" else ancestors
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Referrer-Policy", "no-referrer")
    response.header("Content-Security-Policy", "frame-ancestors $frameAncestors")
    // 直播用 getDisplayMedia 采集当前标签页；被其它站点嵌入时需要同样的权限委派。
    response.header("Permissions-Policy", "display-capture=(self)")
    if (cache != null) response.header(HttpHeaders.CacheControl, cache)
}

private suspend fun ApplicationCall.tokenOk(cfg: Config): Boolean {
    val expected = cfg.accessToken ?: return true
    val provided = request.queryParameters["token"]
        ?: request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")?.trim()
    val ok = provided != null && MessageDigest.isEqual(
        provided.toByteArray(StandardCharsets.UTF_8),
        expected.toByteArray(StandardCharsets.UTF_8),
    )
    if (!ok) respondText("Missing or invalid token", status = HttpStatusCode.Unauthorized)
    return ok
}

private val ALLOWED_EXT = setOf(
    "html", "htm", "js", "mjs", "wasm", "epk", "json", "css", "png", "jpg", "jpeg", "gif", "svg",
    "webp", "ico", "woff", "woff2", "ttf", "otf", "ogg", "mp3", "wav", "dat", "bin", "txt",
)
