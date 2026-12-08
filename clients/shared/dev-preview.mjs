import fs from 'node:fs/promises';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, '..', '..');
const DESKTOP_BOOT_HTML = path.join(REPO_ROOT, 'clients', 'desktop', 'dist', 'index.html');
const PORT = Number(process.env.PORT || 3000);
const HOST = process.env.HOST || '0.0.0.0';

const LANDING_HTML = `<!doctype html>
<html lang="zh-CN">
  <head>
    <meta charset="UTF-8" />
    <meta name="viewport" content="width=device-width, initial-scale=1.0" />
    <title>Nightcord Clients</title>
    <style>
      * { box-sizing: border-box; }
      html, body {
        margin: 0;
        padding: 0;
        min-height: 100%;
        background: #51476a;
        color: #efebf5;
        font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "Noto Sans SC", "Noto Sans JP", sans-serif;
      }
      .topbar {
        height: 28px;
        background: #3e365b;
        border-bottom: 1px solid #29203b;
        display: flex;
        align-items: center;
        justify-content: space-between;
        padding: 0 14px;
        font-size: 12px;
        color: #c5bed4;
      }
      .dots { display: flex; gap: 8px; }
      .dot { width: 11px; height: 11px; border-radius: 50%; }
      .wrap {
        max-width: 960px;
        margin: 0 auto;
        padding: 28px 20px 40px;
        display: grid;
        gap: 18px;
      }
      .panel {
        background: #3e365b;
        border: 1px solid #6b6483;
        border-radius: 10px;
        padding: 20px;
      }
      h1 { margin: 0 0 8px; font-size: 18px; color: #ffffff; }
      h2 { margin: 0 0 10px; font-size: 15px; color: #ffffff; }
      p { margin: 0; font-size: 13.5px; line-height: 1.65; color: #dcd7e5; }
      .grid {
        display: grid;
        grid-template-columns: repeat(auto-fit, minmax(260px, 1fr));
        gap: 14px;
      }
      .meta {
        font-size: 12.5px;
        color: #c5bed4;
        line-height: 1.75;
      }
      code {
        background: #2c2946;
        padding: 2px 6px;
        border-radius: 4px;
        color: #efebf5;
        font-size: 12px;
      }
      .preview-controls {
        display: flex;
        flex-wrap: wrap;
        gap: 8px;
        margin-bottom: 12px;
      }
      .btn {
        border: 1px solid #7d7694;
        background: #51476a;
        color: #ffffff;
        font-size: 12px;
        font-weight: 600;
        padding: 6px 12px;
        border-radius: 6px;
        cursor: pointer;
      }
      .btn:hover { background: #6b6483; }
      iframe {
        width: 100%;
        height: 360px;
        border: 1px solid #29203b;
        border-radius: 8px;
        background: #51476a;
      }
    </style>
  </head>
  <body>
    <header class="topbar">
      <span>25時、ナイトコードで。 — Client Workspace</span>
      <span class="dots" aria-hidden="true">
        <span class="dot" style="background: #45ddfd"></span>
        <span class="dot" style="background: #ffdd57"></span>
        <span class="dot" style="background: #fe55a8"></span>
      </span>
    </header>
    <main class="wrap">
      <section class="panel">
        <h1>Nightcord Android &amp; Windows x64 Clients</h1>
        <p>
          独立客户端工程，加载官方站点 <code>https://nightcord.esahhk.xyz/</code>，提供同源版本化离线缓存、SHA-256 校验、原子更新回滚及大文件/录音支持。
        </p>
      </section>
      <section class="grid">
        <div class="panel">
          <h2>Android (Capacitor 8)</h2>
          <div class="meta">
            <div>Application ID: <code>xyz.esahhk.nightcord</code></div>
            <div>交付物: Signed Release <code>APK</code> / <code>AAB</code></div>
            <div>工程路径: <code>clients/android/</code></div>
          </div>
        </div>
        <div class="panel">
          <h2>Windows x64 (Tauri 2 + WebView2)</h2>
          <div class="meta">
            <div>Identifier: <code>xyz.esahhk.nightcord</code></div>
            <div>交付物: NSIS <code>EXE</code> / WiX <code>MSI</code></div>
            <div>工程路径: <code>clients/desktop/</code></div>
          </div>
        </div>
      </section>
      <section class="panel">
        <h2>桌面端启动与离线校验界面预览</h2>
        <div class="preview-controls">
          <button type="button" class="btn" onclick="setPreviewState('checking')">正在检查更新</button>
          <button type="button" class="btn" onclick="setPreviewState('downloading')">正在下载更新</button>
          <button type="button" class="btn" onclick="setPreviewState('verifying')">正在验证资源</button>
          <button type="button" class="btn" onclick="setPreviewState('offline_cached')">离线本地版本</button>
          <button type="button" class="btn" onclick="setPreviewState('update_failed')">更新失败回滚</button>
          <button type="button" class="btn" onclick="setPreviewState('first_boot_offline')">首次启动需联网</button>
        </div>
        <iframe id="boot-frame" src="/boot-preview" title="Nightcord Windows Boot UI Preview"></iframe>
      </section>
    </main>
    <script>
      var SAMPLE_PROGRESS = {
        checking: { completed: 0, total: 0, percent: -1 },
        downloading: { completed: 5, total: 14, percent: 36 },
        verifying: { completed: 12, total: 14, percent: 94 },
        offline_cached: { completed: 14, total: 14, percent: 100 },
        update_failed: { completed: 14, total: 14, percent: 100 },
        first_boot_offline: { completed: 0, total: 0, percent: -1 }
      };
      function setPreviewState(state) {
        var frame = document.getElementById('boot-frame');
        if (frame && frame.contentWindow && typeof frame.contentWindow.__ncSetBootStatus === 'function') {
          frame.contentWindow.__ncSetBootStatus(state, SAMPLE_PROGRESS[state]);
        }
      }
    </script>
  </body>
</html>`;

const server = http.createServer(async (req, res) => {
  const urlPath = (req.url || '/').split('?')[0];
  res.setHeader('X-Content-Type-Options', 'nosniff');

  if (urlPath === '/healthz') {
    res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('ok');
    return;
  }

  if (urlPath === '/boot-preview') {
    try {
      const html = await fs.readFile(DESKTOP_BOOT_HTML, 'utf8');
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      res.end(html);
    } catch {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Desktop boot view not found');
    }
    return;
  }

  if (urlPath === '/' || urlPath === '/index.html') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    res.end(LANDING_HTML);
    return;
  }

  res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
  res.end('Not found');
});

server.listen(PORT, HOST, () => {
  console.log(`Nightcord client workspace preview listening on http://${HOST}:${PORT}`);
});
