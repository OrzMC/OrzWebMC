import fs from 'fs';

// ---- ProviderCatalog.kt：更新 YouTube 取密钥描述 ----
const P = 'live/src/main/kotlin/orzmc/webmc/live/provider/ProviderCatalog.kt';
let p = fs.readFileSync(P, 'utf8');
const oldHint = `                    keyHint = "YouTube Studio → 直播 → 直播设置 → 串流密钥",`;
const newHint = `                    keyHint = "Studio → 创建 → 开始直播 → 复制「串流密钥」",`;
if (!p.includes(oldHint)) throw new Error('yt hint missing');
p = p.replace(oldHint, newHint);

const oldNote = `                    note = "YouTube 走 RTMPS（443）；需先在 Studio 里开启直播并等待串流状态。",`;
const newNote = `                    note = "新版 YouTube Studio：右上「创建」→「开始直播」，在右侧面板复制「串流密钥」" +
                        "（旧版「直播 → 直播设置」入口已下线）。推流网址不用填，服务端自动用 " +
                        "rtmps://a.rtmps.youtube.com:443/live2/<key>。",`;
if (!p.includes(oldNote)) throw new Error('yt note missing');
p = p.replace(oldNote, newNote);
fs.writeFileSync(P, p);

// ---- README ----
let r = fs.readFileSync('README.md', 'utf8');
const oldR = `2. YouTube：Studio → 直播 → 直播设置，复制「串流密钥」；`;
const newR = `2. YouTube：Studio → 创建 → 开始直播，在「串流」面板复制「串流密钥」；`;
if (!r.includes(oldR)) throw new Error('readme missing');
r = r.replace(oldR, newR);
fs.writeFileSync('README.md', r);

// ---- docs ----
let d = fs.readFileSync('docs/live-streaming.md', 'utf8');
const oldD = `| **直播码**（顶部下拉框 \`Default (RTMP …)\` + 复制按钮） | **就是串流密钥（Stream key）**，不再明文显示 | ✅ **只填这个** |`;
const newD = `| **串流密钥 / 直播码**（右侧「串流」面板里的复制按钮） | **Stream key**，新版界面不再明文显示 | ✅ **只填这个** |`;
if (!d.includes(oldD)) throw new Error('docs table missing');
d = d.replace(oldD, newD);

const oldD2 = `1. YouTube Studio → **创建 → 开始直播**（选「串流」）；
2. 顶部「直播码」下拉里选中一个（如 \`Default (RTMP)\`）；没有就点下拉里的 **「新建直播码 / 新建串流密钥」**；
3. 点「直播码」**右侧的复制图标**（刷新按钮右边那个叠方块按钮）→ 剪贴板里就是完整密钥，
   形如 \`abcd-1234-efgh-5678\`（4 组）；`;
const newD2 = `> ⚠️ 旧的「直播 → 直播设置」入口**已下线**，别再去那里找。

1. YouTube Studio → 右上 **「创建」→「开始直播」**（选「串流」）；
2. 右侧「串流」面板里就是 **「串流密钥」**（旧文案叫「直播码」）；没有就点下拉里的
   **「新建串流密钥 / 新建直播码」**；
3. 点密钥**右侧的复制图标** → 剪贴板里就是完整密钥，形如 \`abcd-1234-efgh-5678\`（4 组）；`;
if (!d.includes(oldD2)) throw new Error('docs steps missing');
d = d.replace(oldD2, newD2);

const oldD3 = `> 新版 Studio 不再显示明文密钥，只能复制；想换一把就点「新建直播码」，旧的可删除。
> 直播设置里的「视频流延迟」选**低延迟**即可（平台侧延迟，不影响推流参数）。`;
const newD3 = `> 新版 Studio 不再显示明文密钥，只能复制；想换一把就点「新建串流密钥」，旧的可删除。
> 「视频流延迟」选**低延迟**即可（平台侧参数，不影响推流）。`;
if (!d.includes(oldD3)) throw new Error('docs tail missing');
d = d.replace(oldD3, newD3);
fs.writeFileSync('docs/live-streaming.md', d);
console.log('ok');
