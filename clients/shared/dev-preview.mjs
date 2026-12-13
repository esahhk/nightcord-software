import fs from 'node:fs/promises';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, '..', '..');
const DESKTOP_BOOT_HTML = path.join(REPO_ROOT, 'clients', 'desktop', 'dist', 'index.html');
const DESKTOP_UPDATE_HTML = path.join(REPO_ROOT, 'clients', 'desktop', 'dist', 'update.html');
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
        max-width: 980px;
        margin: 0 auto;
        padding: 24px 20px 40px;
        display: grid;
        gap: 16px;
      }
      .panel {
        background: #3e365b;
        border: 1px solid #6b6483;
        border-radius: 10px;
        padding: 18px 20px;
      }
      .hero {
        display: flex;
        align-items: center;
        gap: 14px;
      }
      .hero-icon { flex-shrink: 0; }
      h1 { margin: 0 0 6px; font-size: 18px; color: #ffffff; }
      h2 { margin: 0 0 10px; font-size: 15px; color: #ffffff; }
      p { margin: 0; font-size: 13.5px; line-height: 1.65; color: #dcd7e5; }
      .grid {
        display: grid;
        grid-template-columns: repeat(auto-fit, minmax(min(100%, 340px), 1fr));
        gap: 14px;
      }
      .meta {
        font-size: 12.5px;
        color: #c5bed4;
        line-height: 1.85;
      }
      code {
        background: #2c2946;
        padding: 2px 6px;
        border-radius: 4px;
        color: #efebf5;
        font-size: 12px;
        white-space: nowrap;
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
      .btn:hover,
      .btn.active {
        background: #6b6483;
        border-color: #45ddfd;
      }
      iframe {
        width: 100%;
        height: 390px;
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
      <section class="panel hero">
        <svg class="hero-icon" width="52" height="52" viewBox="0 0 100 100" aria-hidden="true">
          <rect x="0" y="0" width="100" height="100" rx="22" ry="22" fill="#8E4390" />
          <path fill-rule="evenodd" d="M 50 15.5 A 34.5 34.5 0 1 0 50 84.5 A 34.5 34.5 0 1 0 50 15.5 Z M 57.5 19.4 A 26 30.6 0 1 1 57.5 80.6 A 26 30.6 0 1 1 57.5 19.4 Z" fill="#FFFFFF" />
          <circle cx="49" cy="50" r="4.3" fill="#FFFFFF" />
          <circle cx="66" cy="50" r="4.3" fill="#FFFFFF" />
        </svg>
        <div>
          <h1>Nightcord Multi-Platform Clients</h1>
          <p>
            启动时优先核对官网 <code>/version.json</code> 与 <code>/app/update.json</code>（失败自动回退 GitHub）；一致时零站点请求直接从本地 SHA-256 验证缓存启动，不一致时在开屏加载条内完成更新并原子切换。
          </p>
        </div>
      </section>
      <section class="grid">
        <div class="panel">
          <h2>Android (Capacitor 8)</h2>
          <div class="meta">
            <div>Application ID: <code>xyz.esahhk.nightcord</code></div>
            <div>交付物: Signed <code>APK</code> / <code>AAB</code></div>
            <div>工程路径: <code>clients/android/</code></div>
          </div>
        </div>
        <div class="panel">
          <h2>iOS (Capacitor 8)</h2>
          <div class="meta">
            <div>Bundle ID: <code>xyz.esahhk.nightcord</code></div>
            <div>交付物: <code>IPA</code></div>
            <div>工程路径: <code>clients/ios/</code></div>
          </div>
        </div>
        <div class="panel">
          <h2>Windows x64 (Tauri 2)</h2>
          <div class="meta">
            <div>Identifier: <code>xyz.esahhk.nightcord</code></div>
            <div>交付物: NSIS <code>EXE</code> / WiX <code>MSI</code></div>
            <div>工程路径: <code>clients/desktop/</code></div>
          </div>
        </div>
        <div class="panel">
          <h2>Linux x64 (Tauri 2)</h2>
          <div class="meta">
            <div>Identifier: <code>xyz.esahhk.nightcord</code></div>
            <div>交付物: Portable <code>tar.gz</code></div>
            <div>工程路径: <code>clients/desktop/</code></div>
          </div>
        </div>
      </section>
      <section class="panel">
        <h2>启动加载与版本检查界面预览（桌面端与移动端统一规范）</h2>
        <div class="preview-controls">
          <button type="button" class="btn active" data-state="checking" onclick="setPreviewState('checking', this)">正在检查更新</button>
          <button type="button" class="btn" data-state="using_local" onclick="setPreviewState('using_local', this)">本地已是最新</button>
          <button type="button" class="btn" data-state="downloading" onclick="setPreviewState('downloading', this)">正在下载更新</button>
          <button type="button" class="btn" data-state="verifying" onclick="setPreviewState('verifying', this)">正在验证资源</button>
          <button type="button" class="btn" data-state="updated" onclick="setPreviewState('updated', this)">更新完成</button>
          <button type="button" class="btn" data-state="offline_cached" onclick="setPreviewState('offline_cached', this)">离线本地版本</button>
          <button type="button" class="btn" data-state="update_failed" onclick="setPreviewState('update_failed', this)">更新失败回滚</button>
          <button type="button" class="btn" data-state="first_boot_offline" onclick="setPreviewState('first_boot_offline', this)">首次启动需联网</button>
        </div>
        <iframe id="boot-frame" src="/boot-preview" title="Nightcord Boot UI Preview"></iframe>
      </section>
    </main>
    <script>
      var SAMPLE_PROGRESS = {
        checking: { completed: 0, total: 0, percent: -1 },
        using_local: { completed: 1, total: 1, percent: 100, remoteVersion: '2.7.1' },
        downloading: { completed: 5, total: 14, percent: 36, remoteVersion: '2.7.1' },
        verifying: { completed: 12, total: 14, percent: 94, remoteVersion: '2.7.1' },
        updated: { completed: 14, total: 14, percent: 100, remoteVersion: '2.7.1' },
        offline_cached: { completed: 14, total: 14, percent: 100, remoteVersion: '2.7.1' },
        update_failed: { completed: 14, total: 14, percent: 100, remoteVersion: '2.7.0' },
        first_boot_offline: { completed: 0, total: 0, percent: -1 }
      };
      function setPreviewState(state, btn) {
        var buttons = document.querySelectorAll('.preview-controls .btn');
        for (var i = 0; i < buttons.length; i++) {
          buttons[i].classList.remove('active');
        }
        if (btn) {
          btn.classList.add('active');
        }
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
      res.end('Boot view not found');
    }
    return;
  }

  if (urlPath === '/update-preview') {
    try {
      const html = await fs.readFile(DESKTOP_UPDATE_HTML, 'utf8');
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      res.end(html);
    } catch {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Update view not found');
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
