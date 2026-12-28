# OrzWebMC 项目品牌

<img src="../src/main/resources/branding/icon.svg" width="128" height="128" alt="OrzWebMC 项目图标">

图标「浏览器 × 方块」用于识别自托管 Web 客户端入口服务，沿用网页的深色背景与紫色主题。采用独立 SVG 几何绘制，不复用游戏或第三方品牌标志。

## 唯一资源目录

`src/main/resources/branding/` 由 Gradle 打包进宿主 JAR，README 与 Web 从同一目录引用。

| 文件 | 用途 |
|---|---|
| `icon.svg` | 512 × 512 可编辑母版、文档及网页图标、现代浏览器 favicon |
| `icon.png` | 512 × 512 透明四角位图导出 |
| `favicon.ico` | 同图标的 16 / 32 / 48 像素多尺寸兼容 ICO |

首页、播放壳、外嵌加载态均使用统一图标。三个固定公开路径分别为 `/branding/icon.svg`、`/branding/icon.png` 和 `/favicon.ico`；不要求访问令牌，不修改 `/play/raw`、安装的客户端 HTML 或 `:live` 独立模块。

## 更新和导出

修改 SVG 后重新导出 PNG 与多尺寸 ICO（示例使用 Inkscape 和 Pillow）：

```sh
cd src/main/resources/branding
inkscape icon.svg --export-type=png --export-filename=icon.png --export-width=512 --export-height=512
python3 -c 'from PIL import Image; Image.open("icon.png").convert("RGBA").save("favicon.ico", sizes=[(16,16),(32,32),(48,48)], bitmap_format="png")'
```

保持 16/32/48 像素可识别，检查首页、播放页、嵌入页及亮暗标签栏。无需客户端或外部素材。
