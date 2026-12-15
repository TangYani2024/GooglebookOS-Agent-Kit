import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { execFile } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const PORT = Number(process.env.CANVAS_PORT || 7688);
const HOST = '127.0.0.1';
const PUBLIC_DIR = path.join(__dirname, 'public');
const DATA_DIR = process.env.CANVAS_DATA_DIR || '/root/.gbos-canvas';
const ASSETS_DIR = path.join(DATA_DIR, 'assets');
const ITEMS_FILE = path.join(DATA_DIR, 'items.json');
const GALLERY_DIR = '/sdcard/Pictures/AgentCanvas';

fs.mkdirSync(ASSETS_DIR, { recursive: true });

const MIME_MAP = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.webp': 'image/webp',
  '.gif': 'image/gif',
  '.bmp': 'image/bmp',
  '.md': 'text/markdown; charset=utf-8',
  '.mmd': 'text/plain; charset=utf-8',
  '.txt': 'text/plain; charset=utf-8',
  '.woff2': 'font/woff2',
};

const EXT_FOR_TYPE = {
  image: '.png',
  mindmap: '.md',
  mermaid: '.mmd',
  markdown: '.md',
  svg: '.svg',
  html: '.html',
};

function loadItems() {
  try {
    if (!fs.existsSync(ITEMS_FILE)) return [];
    const raw = fs.readFileSync(ITEMS_FILE, 'utf-8');
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

let items = loadItems();

function saveItems() {
  const tmp = ITEMS_FILE + '.tmp';
  fs.writeFileSync(tmp, JSON.stringify(items, null, 2), 'utf-8');
  fs.renameSync(tmp, ITEMS_FILE);
}

// Track connected SSE clients and their foreground visibility
// clientId -> { res, visible, lastSeen }
const sseClients = new Map();

function getClientStats() {
  let clients = 0;
  let visibleClients = 0;
  for (const c of sseClients.values()) {
    clients++;
    if (c.visible) visibleClients++;
  }
  return { clients, visibleClients };
}

function broadcast(eventName, payload) {
  const data = `event: ${eventName}\ndata: ${JSON.stringify(payload)}\n\n`;
  for (const [id, client] of sseClients.entries()) {
    try {
      client.res.write(data);
    } catch {
      sseClients.delete(id);
    }
  }
}

setInterval(() => {
  for (const [id, client] of sseClients.entries()) {
    try {
      client.res.write(': ping\n\n');
    } catch {
      sseClients.delete(id);
    }
  }
}, 20000);

function sendJson(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
  });
  res.end(body);
}

function readBody(req, maxBytes = 64 * 1024 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on('data', (chunk) => {
      total += chunk.length;
      if (total > maxBytes) {
        reject(new Error('Payload too large'));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}

function safeFilename(name, fallbackExt = '.png') {
  const cleaned = String(name || 'agent_export')
    .replace(/[\\/:*?"<>|\r\n]+/g, '_')
    .replace(/\s+/g, '_')
    .slice(0, 80)
    .replace(/^_+|_+$/g, '') || 'agent_export';
  const ext = path.extname(cleaned);
  return ext ? cleaned : cleaned + fallbackExt;
}

function scanAndroidMedia(fileName) {
  return new Promise((resolve) => {
    const uri = `file:///storage/emulated/10/Pictures/AgentCanvas/${fileName}`;
    execFile(
      '/usr/local/bin/host-sh',
      [`am broadcast --user 10 -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "${uri}"`],
      { timeout: 5000 },
      () => resolve()
    );
  });
}

function readImageDimensionsQuick(filePath) {
  try {
    const fd = fs.openSync(filePath, 'r');
    const buf = Buffer.alloc(65536);
    const bytesRead = fs.readSync(fd, buf, 0, buf.length, 0);
    fs.closeSync(fd);
    const b = buf.subarray(0, bytesRead);

    // PNG
    if (b.length >= 24 && b[0] === 0x89 && b[1] === 0x50 && b[2] === 0x4e && b[3] === 0x47) {
      return { width: b.readUInt32BE(16), height: b.readUInt32BE(20) };
    }
    // GIF
    if (b.length >= 10 && b.subarray(0, 3).toString('ascii') === 'GIF') {
      return { width: b.readUInt16LE(6), height: b.readUInt16LE(8) };
    }
    // JPEG SOF0/SOF2
    if (b.length >= 4 && b[0] === 0xff && b[1] === 0xd8) {
      let i = 2;
      while (i + 9 < b.length) {
        if (b[i] !== 0xff) {
          i++;
          continue;
        }
        const marker = b[i + 1];
        if (marker === 0xd9 || marker === 0xda) break;
        const len = b.readUInt16BE(i + 2);
        if (
          (marker >= 0xc0 && marker <= 0xc3) ||
          (marker >= 0xc5 && marker <= 0xc7) ||
          (marker >= 0xc9 && marker <= 0xcb) ||
          (marker >= 0xcd && marker <= 0xcf)
        ) {
          return { height: b.readUInt16BE(i + 5), width: b.readUInt16BE(i + 7) };
        }
        if (len < 2) break;
        i += 2 + len;
      }
    }
    // WEBP VP8X / VP8 / VP8L
    if (b.length >= 30 && b.subarray(0, 4).toString('ascii') === 'RIFF' && b.subarray(8, 12).toString('ascii') === 'WEBP') {
      const chunk = b.subarray(12, 16).toString('ascii');
      if (chunk === 'VP8X') {
        const w = 1 + (b[24] | (b[25] << 8) | (b[26] << 16));
        const h = 1 + (b[27] | (b[28] << 8) | (b[29] << 16));
        return { width: w, height: h };
      }
      if (chunk === 'VP8 ' && b.length >= 30) {
        return { width: b.readUInt16LE(26) & 0x3fff, height: b.readUInt16LE(28) & 0x3fff };
      }
      if (chunk === 'VP8L' && b.length >= 25) {
        const bits = b.readUInt32LE(21);
        return { width: (bits & 0x3fff) + 1, height: ((bits >> 14) & 0x3fff) + 1 };
      }
    }
  } catch {}
  return null;
}

function serveStaticFile(res, filePath) {
  if (!fs.existsSync(filePath) || fs.statSync(filePath).isDirectory()) {
    res.writeHead(404);
    res.end('Not Found');
    return;
  }
  const ext = path.extname(filePath).toLowerCase();
  const mime = MIME_MAP[ext] || 'application/octet-stream';
  const stat = fs.statSync(filePath);
  res.writeHead(200, {
    'Content-Type': mime,
    'Content-Length': stat.size,
    'Cache-Control': filePath.includes('/vendor/') ? 'public, max-age=86400' : 'no-cache',
  });
  fs.createReadStream(filePath).pipe(res);
}

const server = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url || '/', `http://${HOST}:${PORT}`);
    const pathname = decodeURIComponent(url.pathname);

    // Health check
    if (req.method === 'GET' && pathname === '/api/health') {
      return sendJson(res, 200, {
        ok: true,
        port: PORT,
        count: items.length,
        ...getClientStats(),
      });
    }

    // SSE stream
    if (req.method === 'GET' && pathname === '/api/events') {
      const clientId = url.searchParams.get('clientId') || crypto.randomUUID();
      const visible = url.searchParams.get('visible') !== '0';
      res.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache, no-transform',
        Connection: 'keep-alive',
        'X-Accel-Buffering': 'no',
      });
      res.write(`event: connected\ndata: ${JSON.stringify({ clientId, count: items.length })}\n\n`);
      sseClients.set(clientId, { res, visible, lastSeen: Date.now() });
      req.on('close', () => {
        sseClients.delete(clientId);
      });
      return;
    }

    // Update client foreground visibility
    if (req.method === 'POST' && pathname === '/api/client-visibility') {
      const body = JSON.parse((await readBody(req)).toString('utf-8') || '{}');
      const client = sseClients.get(body.clientId);
      if (client) {
        client.visible = Boolean(body.visible);
        client.lastSeen = Date.now();
      }
      return sendJson(res, 200, { ok: true, ...getClientStats() });
    }

    // List items
    if (req.method === 'GET' && pathname === '/api/items') {
      const sorted = [...items].sort((a, b) => {
        if (Boolean(b.pinned) !== Boolean(a.pinned)) return b.pinned ? 1 : -1;
        return b.createdAt - a.createdAt;
      });
      return sendJson(res, 200, { ok: true, items: sorted });
    }

    // Get item detail
    if (req.method === 'GET' && pathname.startsWith('/api/items/')) {
      const id = pathname.slice('/api/items/'.length);
      const item = items.find((x) => x.id === id);
      if (!item) return sendJson(res, 404, { ok: false, error: 'Item not found' });

      const assetPath = path.join(ASSETS_DIR, path.basename(item.assetFile));
      let content = null;
      if (item.type !== 'image' && fs.existsSync(assetPath)) {
        content = fs.readFileSync(assetPath, 'utf-8');
      }
      return sendJson(res, 200, {
        ok: true,
        item: {
          ...item,
          assetUrl: `/assets/${encodeURIComponent(item.assetFile)}`,
          sandboxUrl: item.type === 'html' ? `/sandbox/${encodeURIComponent(item.id)}` : null,
          content,
        },
      });
    }

    // Create / push item
    if (req.method === 'POST' && pathname === '/api/items') {
      const body = JSON.parse((await readBody(req)).toString('utf-8') || '{}');
      const allowedTypes = new Set(['image', 'mindmap', 'mermaid', 'markdown', 'svg', 'html']);
      const type = allowedTypes.has(body.type) ? body.type : 'markdown';
      const id = 'itm_' + Date.now().toString(36) + '_' + crypto.randomBytes(3).toString('hex');
      const title = String(body.title || '').trim() || `Agent 推送 (${type})`;
      const note = String(body.note || '').trim();
      const meta = typeof body.meta === 'object' && body.meta ? { ...body.meta } : {};

      let assetFile = '';
      let mime = 'text/plain; charset=utf-8';

      if (body.sourcePath) {
        const src = path.resolve(String(body.sourcePath));
        if (!fs.existsSync(src)) {
          return sendJson(res, 400, { ok: false, error: `Source file not found: ${src}` });
        }
        const srcExt = path.extname(src).toLowerCase() || EXT_FOR_TYPE[type] || '.dat';
        assetFile = `${id}${srcExt}`;
        const dst = path.join(ASSETS_DIR, assetFile);
        fs.copyFileSync(src, dst);
        mime = MIME_MAP[srcExt] || 'application/octet-stream';
        const st = fs.statSync(dst);
        meta.size = st.size;
        meta.sourcePath = src;
        if (type === 'image') {
          const dims = readImageDimensionsQuick(dst);
          if (dims) {
            meta.width = dims.width;
            meta.height = dims.height;
          }
        }
      } else if (typeof body.content === 'string') {
        const ext = EXT_FOR_TYPE[type] || '.txt';
        assetFile = `${id}${ext}`;
        const dst = path.join(ASSETS_DIR, assetFile);
        fs.writeFileSync(dst, body.content, 'utf-8');
        mime = MIME_MAP[ext] || 'text/plain; charset=utf-8';
        meta.size = Buffer.byteLength(body.content, 'utf-8');
      } else {
        return sendJson(res, 400, { ok: false, error: 'Either sourcePath or content is required' });
      }

      const item = {
        id,
        type,
        title,
        note,
        createdAt: Date.now(),
        pinned: Boolean(body.pinned),
        assetFile,
        mime,
        meta,
      };
      items.unshift(item);
      // Keep up to 200 items, auto-pruning oldest unpinned items
      if (items.length > 200) {
        const kept = [];
        const dropped = [];
        for (const it of items) {
          if (kept.length < 200 || it.pinned) kept.push(it);
          else dropped.push(it);
        }
        items = kept;
        for (const d of dropped) {
          try {
            fs.unlinkSync(path.join(ASSETS_DIR, path.basename(d.assetFile)));
          } catch {}
        }
      }
      saveItems();

      const stats = getClientStats();
      broadcast('item_added', {
        item: {
          ...item,
          assetUrl: `/assets/${encodeURIComponent(item.assetFile)}`,
        },
        silent: Boolean(body.silent),
      });

      return sendJson(res, 200, { ok: true, item, ...stats });
    }

    // Update item (pin/rename)
    if (req.method === 'PATCH' && pathname.startsWith('/api/items/')) {
      const id = pathname.slice('/api/items/'.length);
      const item = items.find((x) => x.id === id);
      if (!item) return sendJson(res, 404, { ok: false, error: 'Item not found' });
      const body = JSON.parse((await readBody(req)).toString('utf-8') || '{}');
      if (typeof body.pinned === 'boolean') item.pinned = body.pinned;
      if (typeof body.title === 'string' && body.title.trim()) item.title = body.title.trim();
      saveItems();
      broadcast('item_updated', { item });
      return sendJson(res, 200, { ok: true, item });
    }

    // Delete item
    if (req.method === 'DELETE' && pathname.startsWith('/api/items/')) {
      const id = pathname.slice('/api/items/'.length);
      const idx = items.findIndex((x) => x.id === id);
      if (idx === -1) return sendJson(res, 404, { ok: false, error: 'Item not found' });
      const [removed] = items.splice(idx, 1);
      saveItems();
      try {
        fs.unlinkSync(path.join(ASSETS_DIR, path.basename(removed.assetFile)));
      } catch {}
      broadcast('item_deleted', { id });
      return sendJson(res, 200, { ok: true, id });
    }

    // Save existing image item to Android Gallery
    if (req.method === 'POST' && pathname.endsWith('/save-gallery') && pathname.startsWith('/api/items/')) {
      const id = pathname.slice('/api/items/'.length, -'/save-gallery'.length);
      const item = items.find((x) => x.id === id);
      if (!item) return sendJson(res, 404, { ok: false, error: 'Item not found' });
      const src = path.join(ASSETS_DIR, path.basename(item.assetFile));
      if (!fs.existsSync(src)) return sendJson(res, 404, { ok: false, error: 'Asset missing' });
      fs.mkdirSync(GALLERY_DIR, { recursive: true });
      const ext = path.extname(item.assetFile) || '.png';
      const outName = safeFilename(`${item.title}_${Date.now()}`, ext);
      const dst = path.join(GALLERY_DIR, outName);
      fs.copyFileSync(src, dst);
      await scanAndroidMedia(outName);
      return sendJson(res, 200, { ok: true, savedPath: dst, fileName: outName });
    }

    // Export rendered SVG/PNG from frontend to Android Gallery
    if (req.method === 'POST' && pathname === '/api/export-gallery') {
      const body = JSON.parse((await readBody(req)).toString('utf-8') || '{}');
      const dataUrl = String(body.dataUrl || '');
      const m = dataUrl.match(/^data:(image\/png|image\/jpeg|image\/svg\+xml);base64,(.+)$/);
      if (!m) return sendJson(res, 400, { ok: false, error: 'Invalid dataUrl' });
      const ext = m[1] === 'image/jpeg' ? '.jpg' : m[1] === 'image/svg+xml' ? '.svg' : '.png';
      fs.mkdirSync(GALLERY_DIR, { recursive: true });
      const outName = safeFilename(`${body.filename || 'agent_canvas'}_${Date.now()}`, ext);
      const dst = path.join(GALLERY_DIR, outName);
      fs.writeFileSync(dst, Buffer.from(m[2], 'base64'));
      await scanAndroidMedia(outName);
      return sendJson(res, 200, { ok: true, savedPath: dst, fileName: outName });
    }

    // Serve sandbox HTML item
    if (req.method === 'GET' && pathname.startsWith('/sandbox/')) {
      const id = pathname.slice('/sandbox/'.length);
      const item = items.find((x) => x.id === id);
      if (!item) {
        res.writeHead(404);
        res.end('Not Found');
        return;
      }
      const assetPath = path.join(ASSETS_DIR, path.basename(item.assetFile));
      return serveStaticFile(res, assetPath);
    }

    // Serve stored asset
    if (req.method === 'GET' && pathname.startsWith('/assets/')) {
      const base = path.basename(pathname.slice('/assets/'.length));
      const assetPath = path.join(ASSETS_DIR, base);
      return serveStaticFile(res, assetPath);
    }

    // Serve frontend static files
    if (req.method === 'GET' || req.method === 'HEAD') {
      const rel = pathname === '/' ? 'index.html' : pathname.replace(/^\/+/, '');
      const full = path.resolve(PUBLIC_DIR, rel);
      if (!full.startsWith(PUBLIC_DIR)) {
        res.writeHead(403);
        res.end('Forbidden');
        return;
      }
      return serveStaticFile(res, full);
    }

    sendJson(res, 404, { ok: false, error: 'Not Found' });
  } catch (err) {
    sendJson(res, 500, { ok: false, error: err?.message || String(err) });
  }
});

server.listen(PORT, HOST, () => {
  console.log(`[gbos-canvas] listening on http://${HOST}:${PORT}`);
});
