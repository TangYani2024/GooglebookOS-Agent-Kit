#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import { execFileSync } from 'node:child_process';

const PORT = Number(process.env.CANVAS_PORT || 7688);
const BASE_URL = `http://127.0.0.1:${PORT}`;
const ACTIVITY = 'org.gbos.canvas/.MainActivity';

function printHelp() {
  console.log(`用法:
  canvas-push <文件路径> [--type image|mindmap|mermaid|markdown|svg|html] [--title 标题] [--note 说明] [--focus] [--silent] [--pin]
  canvas-push --type mindmap --title "标题" [--content "内容"]  (不传文件与 --content 时从 stdin 读取)
  canvas-push open [itemId]      直接打开/拉起 Agent Canvas桌面窗口
  canvas-push list               列出最近推送记录`);
}

async function isServerUp() {
  try {
    const r = await fetch(`${BASE_URL}/api/health`, { signal: AbortSignal.timeout(800) });
    return r.ok;
  } catch {
    return false;
  }
}

async function ensureServerRunning() {
  if (await isServerUp()) return;
  try {
    execFileSync('/bin/sh', ['/start-canvas.sh'], { stdio: 'ignore' });
  } catch {}
  for (let i = 0; i < 15; i++) {
    if (await isServerUp()) return;
    await new Promise((r) => setTimeout(r, 200));
  }
  throw new Error(`无法连接到 Agent Canvas服务 (${BASE_URL})`);
}

function launchDesktopApp(itemId = '') {
  const extra = itemId ? ` --es item_id "${itemId.replace(/"/g, '')}"` : '';
  const cmd = `am start --user 10 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${ACTIVITY}${extra}`;
  execFileSync('/usr/local/bin/host-sh', [cmd], { stdio: 'pipe' });
}

function detectTypeFromExt(filePath) {
  const lower = filePath.toLowerCase();
  if (lower.endsWith('.mm.md') || lower.endsWith('.mindmap')) return 'mindmap';
  const ext = path.extname(lower);
  if (['.png', '.jpg', '.jpeg', '.webp', '.gif', '.bmp'].includes(ext)) return 'image';
  if (['.mmd', '.mermaid'].includes(ext)) return 'mermaid';
  if (ext === '.svg') return 'svg';
  if (['.html', '.htm'].includes(ext)) return 'html';
  return 'markdown';
}

function readStdinIfPiped() {
  if (process.stdin.isTTY) return null;
  return fs.readFileSync(0, 'utf-8');
}

async function main() {
  const args = process.argv.slice(2);
  if (!args.length || args.includes('-h') || args.includes('--help')) {
    printHelp();
    process.exit(0);
  }

  if (args[0] === 'open') {
    await ensureServerRunning();
    launchDesktopApp(args[1] || '');
    console.log('已打开 Agent Canvas桌面窗口');
    return;
  }

  if (args[0] === 'list') {
    await ensureServerRunning();
    const res = await fetch(`${BASE_URL}/api/items`);
    const data = await res.json();
    for (const it of (data.items || []).slice(0, 15)) {
      const t = new Date(it.createdAt).toLocaleString('zh-CN', { hour12: false });
      console.log(`${it.id}  [${it.type}]  ${it.title}  (${t})`);
    }
    return;
  }

  let fileArg = '';
  let type = '';
  let title = '';
  let note = '';
  let content = null;
  let forceFocus = false;
  let silent = false;
  let pinned = false;

  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (a === '--type' || a === '-t') type = args[++i] || '';
    else if (a === '--title') title = args[++i] || '';
    else if (a === '--note' || a === '-n') note = args[++i] || '';
    else if (a === '--content' || a === '-c') content = args[++i] ?? '';
    else if (a === '--focus' || a === '--open') forceFocus = true;
    else if (a === '--silent') silent = true;
    else if (a === '--pin') pinned = true;
    else if (!a.startsWith('-') && !fileArg) fileArg = a;
  }

  await ensureServerRunning();

  const payload = { silent, pinned };
  if (fileArg) {
    const abs = path.resolve(fileArg);
    if (!fs.existsSync(abs)) {
      console.error(`错误: 文件不存在 -> ${abs}`);
      process.exit(1);
    }
    payload.sourcePath = abs;
    payload.type = type || detectTypeFromExt(abs);
    payload.title = title || path.basename(abs, path.extname(abs));
  } else {
    const text = content !== null ? content : readStdinIfPiped();
    if (text === null || text === '') {
      console.error('错误: 请传入文件路径、--content 或通过管道传入内容');
      process.exit(1);
    }
    payload.content = text;
    payload.type = type || 'markdown';
    payload.title = title || `Agent 推送 (${payload.type})`;
  }
  if (note) payload.note = note;

  const res = await fetch(`${BASE_URL}/api/items`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
  const data = await res.json();
  if (!data.ok) {
    console.error(`推送失败: ${data.error || res.status}`);
    process.exit(1);
  }

  const shouldLaunch = !silent && (forceFocus || Number(data.visibleClients || 0) === 0);
  if (shouldLaunch) {
    launchDesktopApp(data.item.id);
    console.log(`已推送并弹出桌面窗口 [${data.item.type}] ${data.item.title} (id=${data.item.id})`);
  } else if (silent) {
    console.log(`已静默推入历史 [${data.item.type}] ${data.item.title} (id=${data.item.id})`);
  } else {
    console.log(`已实时推送到当前可见的 Agent Canvas窗口 [${data.item.type}] ${data.item.title} (id=${data.item.id})`);
  }
}

main().catch((err) => {
  console.error(err?.message || String(err));
  process.exit(1);
});
