(() => {
  const TYPE_LABELS = {
    image: '图片',
    mindmap: '思维导图',
    mermaid: '图表',
    markdown: '文档',
    svg: 'SVG',
    html: '网页',
  };

  const TYPE_SHORT = {
    image: 'IMG',
    mindmap: '导图',
    mermaid: '图表',
    markdown: 'MD',
    svg: 'SVG',
    html: 'HTML',
  };

  const state = {
    clientId: 'cli_' + Math.random().toString(36).slice(2, 10) + Date.now().toString(36),
    items: [],
    current: null,
    filter: 'all',
    theme: localStorage.getItem('agent_canvas_theme') || 'dark',
    autoFollow: localStorage.getItem('agent_canvas_autofollow') !== '0',
    showSource: false,
    checkerboard: false,
    mindmapTree: null,
    transform: { x: 0, y: 0, scale: 1, contentW: 0, contentH: 0 },
    dragging: false,
    dragStart: { x: 0, y: 0, tx: 0, ty: 0 },
    pinch: null,
    sidebarTouched: false,
  };

  // DOM refs
  const $ = (id) => document.getElementById(id);
  const elSidebar = $('sidebar');
  const elHistoryList = $('history-list');
  const elConnDot = $('conn-dot');
  const elItemTitle = $('item-title');
  const elTypeBadge = $('item-type-badge');
  const elEmptyState = $('empty-state');
  const elCanvasViewport = $('canvas-viewport');
  const elCanvasTransform = $('canvas-transform');
  const elDocViewport = $('doc-viewport');
  const elDocContent = $('doc-content');
  const elHtmlViewport = $('html-viewport');
  const elHtmlFrame = $('html-frame');
  const elInfoBar = $('info-bar');
  const elInfoMeta = $('info-meta');
  const elInfoNote = $('info-note');
  const elZoomControls = $('zoom-controls');
  const elZoomLabel = $('zoom-label');
  const elMindmapControls = $('mindmap-controls');
  const elBtnChecker = $('btn-checkerboard');
  const elBtnSource = $('btn-source');
  const elBtnCopy = $('btn-copy');
  const elBtnSaveGallery = $('btn-save-gallery');
  const elBtnAutoFollow = $('btn-autofollow');
  const elToast = $('toast');

  let toastTimer = null;
  function showToast(msg, duration = 2600) {
    elToast.textContent = msg;
    elToast.classList.remove('hidden');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => elToast.classList.add('hidden'), duration);
  }

  function applyTheme(theme) {
    state.theme = theme;
    localStorage.setItem('agent_canvas_theme', theme);
    document.documentElement.setAttribute('data-theme', theme);
    $('icon-sun').classList.toggle('hidden', theme === 'light');
    $('icon-moon').classList.toggle('hidden', theme === 'dark');
    if (window.mermaid) {
      window.mermaid.initialize({
        startOnLoad: false,
        theme: theme === 'dark' ? 'base' : 'default',
        themeVariables: theme === 'dark' ? {
          darkMode: true,
          background: '#111318',
          primaryColor: '#1a2438',
          primaryTextColor: '#e6edf3',
          primaryBorderColor: '#38bdf8',
          secondaryColor: '#1c2a2a',
          secondaryTextColor: '#e6edf3',
          secondaryBorderColor: '#34d399',
          tertiaryColor: '#231f38',
          tertiaryTextColor: '#e6edf3',
          tertiaryBorderColor: '#a78bfa',
          lineColor: '#38bdf8',
          edgeLabelBackground: '#161922',
          clusterBkg: '#161b26',
          clusterBorder: '#334155',
          fontSize: '15px',
        } : undefined,
        securityLevel: 'loose',
        fontFamily: '-apple-system, BlinkMacSystemFont, "Noto Sans CJK SC", sans-serif',
      });
    }
    if (state.current && !state.showSource) {
      if (state.current.type === 'mindmap') renderCurrentMindmap(false);
      else if (state.current.type === 'mermaid') renderCurrentMermaid(false);
    }
  }

  function formatTime(ts) {
    const diff = Math.max(0, Date.now() - ts);
    if (diff < 60000) return '刚刚';
    if (diff < 3600000) return `${Math.floor(diff / 60000)} 分钟前`;
    const d = new Date(ts);
    const pad = (n) => String(n).padStart(2, '0');
    const now = new Date();
    if (d.toDateString() === now.toDateString()) {
      return `${pad(d.getHours())}:${pad(d.getMinutes())}`;
    }
    return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
  }

  function formatBytes(bytes) {
    if (!bytes) return '';
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
  }

  function escapeHtml(str) {
    return String(str || '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  // ---------- Pan & Zoom Engine ----------
  function applyTransform() {
    const { x, y, scale } = state.transform;
    elCanvasTransform.style.transform = `translate3d(${x}px, ${y}px, 0) scale(${scale})`;
    elZoomLabel.textContent = `${Math.round(scale * 100)}%`;
  }

  function fitCanvasToViewport(padding = 36, maxInitialScale = 1.6) {
    const vw = elCanvasViewport.clientWidth;
    const vh = elCanvasViewport.clientHeight;
    const cw = state.transform.contentW;
    const ch = state.transform.contentH;
    if (!vw || !vh || !cw || !ch) return;
    const availW = Math.max(80, vw - padding * 2);
    const availH = Math.max(80, vh - padding * 2 - 28);
    const scale = Math.min(availW / cw, availH / ch, maxInitialScale);
    state.transform.scale = Math.max(0.08, scale);
    state.transform.x = (vw - cw * state.transform.scale) / 2;
    state.transform.y = (vh - ch * state.transform.scale) / 2 - 8;
    applyTransform();
  }

  function setCanvasScale(newScale, anchorX = null, anchorY = null) {
    const clamped = Math.min(8, Math.max(0.08, newScale));
    const vw = elCanvasViewport.clientWidth;
    const vh = elCanvasViewport.clientHeight;
    const ax = anchorX === null ? vw / 2 : anchorX;
    const ay = anchorY === null ? vh / 2 : anchorY;
    const oldScale = state.transform.scale;
    const ratio = clamped / oldScale;
    state.transform.x = ax - (ax - state.transform.x) * ratio;
    state.transform.y = ay - (ay - state.transform.y) * ratio;
    state.transform.scale = clamped;
    applyTransform();
  }

  // Pointer pan + wheel zoom + touch pinch
  elCanvasViewport.addEventListener('wheel', (e) => {
    e.preventDefault();
    const rect = elCanvasViewport.getBoundingClientRect();
    const ax = e.clientX - rect.left;
    const ay = e.clientY - rect.top;
    const factor = e.deltaY < 0 ? 1.14 : 1 / 1.14;
    setCanvasScale(state.transform.scale * factor, ax, ay);
  }, { passive: false });

  elCanvasViewport.addEventListener('mousedown', (e) => {
    if (e.button !== 0) return;
    if (e.target.closest('.mm-toggle') || e.target.closest('.mm-node')) return;
    state.dragging = true;
    elCanvasViewport.classList.add('dragging');
    state.dragStart = { x: e.clientX, y: e.clientY, tx: state.transform.x, ty: state.transform.y };
  });

  window.addEventListener('mousemove', (e) => {
    if (!state.dragging) return;
    state.transform.x = state.dragStart.tx + (e.clientX - state.dragStart.x);
    state.transform.y = state.dragStart.ty + (e.clientY - state.dragStart.y);
    applyTransform();
  });

  window.addEventListener('mouseup', () => {
    if (!state.dragging) return;
    state.dragging = false;
    elCanvasViewport.classList.remove('dragging');
  });

  elCanvasViewport.addEventListener('dblclick', (e) => {
    if (e.target.closest('.mm-toggle') || e.target.closest('.mm-node')) return;
    if (Math.abs(state.transform.scale - 1) < 0.08) {
      fitCanvasToViewport();
    } else {
      const rect = elCanvasViewport.getBoundingClientRect();
      setCanvasScale(1, e.clientX - rect.left, e.clientY - rect.top);
    }
  });

  // Touch drag & pinch zoom
  elCanvasViewport.addEventListener('touchstart', (e) => {
    if (e.touches.length === 1) {
      if (e.target.closest('.mm-toggle') || e.target.closest('.mm-node')) return;
      state.dragging = true;
      state.pinch = null;
      state.dragStart = {
        x: e.touches[0].clientX,
        y: e.touches[0].clientY,
        tx: state.transform.x,
        ty: state.transform.y,
      };
    } else if (e.touches.length === 2) {
      state.dragging = false;
      const dx = e.touches[1].clientX - e.touches[0].clientX;
      const dy = e.touches[1].clientY - e.touches[0].clientY;
      const rect = elCanvasViewport.getBoundingClientRect();
      state.pinch = {
        dist: Math.hypot(dx, dy) || 1,
        scale: state.transform.scale,
        cx: (e.touches[0].clientX + e.touches[1].clientX) / 2 - rect.left,
        cy: (e.touches[0].clientY + e.touches[1].clientY) / 2 - rect.top,
      };
    }
  }, { passive: true });

  elCanvasViewport.addEventListener('touchmove', (e) => {
    if (e.touches.length === 1 && state.dragging) {
      e.preventDefault();
      state.transform.x = state.dragStart.tx + (e.touches[0].clientX - state.dragStart.x);
      state.transform.y = state.dragStart.ty + (e.touches[0].clientY - state.dragStart.y);
      applyTransform();
    } else if (e.touches.length === 2 && state.pinch) {
      e.preventDefault();
      const dx = e.touches[1].clientX - e.touches[0].clientX;
      const dy = e.touches[1].clientY - e.touches[0].clientY;
      const dist = Math.hypot(dx, dy) || 1;
      setCanvasScale(state.pinch.scale * (dist / state.pinch.dist), state.pinch.cx, state.pinch.cy);
    }
  }, { passive: false });

  elCanvasViewport.addEventListener('touchend', () => {
    state.dragging = false;
    state.pinch = null;
  });

  // ---------- Interactive Mindmap Engine ----------
  const measureCanvas = document.createElement('canvas');
  const measureCtx = measureCanvas.getContext('2d');

  function cleanNodeText(text) {
    return String(text || '')
      .replace(/\*\*(.+?)\*\*/g, '$1')
      .replace(/__(.+?)__/g, '$1')
      .replace(/`([^`]+)`/g, '$1')
      .replace(/\[([^\]]+)\]\([^)]+\)/g, '$1')
      .trim();
  }

  function parseMarkdownToTree(mdText, fallbackTitle) {
    const lines = String(mdText || '').split(/\r?\n/);
    let root = null;
    let idCounter = 0;
    const makeNode = (text, depth) => ({
      id: `mm_${idCounter++}`,
      text: cleanNodeText(text) || '未命名节点',
      depth,
      children: [],
      collapsed: false,
      branchIdx: -1,
    });

    // Stack of { level, node } where heading levels are 1..6 and list levels are 10 + indentLevel
    const stack = [];

    for (const rawLine of lines) {
      if (!rawLine.trim()) continue;
      if (/^```/.test(rawLine.trim())) continue;

      const headingMatch = rawLine.match(/^(#{1,6})\s+(.+)$/);
      const listMatch = rawLine.match(/^(\s*)(?:[-*+]|\d+\.)\s+(.+)$/);

      let level = 0;
      let text = '';

      if (headingMatch) {
        level = headingMatch[1].length;
        text = headingMatch[2];
      } else if (listMatch) {
        const spaces = listMatch[1].replace(/\t/g, '  ').length;
        const indentRank = Math.floor(spaces / 2);
        // Place list items under the last heading level
        let baseHeadingLevel = 1;
        for (let i = stack.length - 1; i >= 0; i--) {
          if (stack[i].level < 10) {
            baseHeadingLevel = stack[i].level;
            break;
          }
        }
        level = 10 + baseHeadingLevel * 10 + indentRank;
        text = listMatch[2];
      } else {
        // Plain text line: treat as root if none, otherwise child of top
        if (!root) {
          root = makeNode(rawLine, 0);
          stack.push({ level: 1, node: root });
        } else {
          const parent = stack[stack.length - 1].node;
          parent.children.push(makeNode(rawLine, parent.depth + 1));
        }
        continue;
      }

      if (!root) {
        if (level === 1) {
          root = makeNode(text, 0);
          stack.push({ level: 1, node: root });
          continue;
        } else {
          root = makeNode(fallbackTitle || '思维导图', 0);
          stack.push({ level: 0, node: root });
        }
      }

      while (stack.length > 1 && stack[stack.length - 1].level >= level) {
        stack.pop();
      }
      const parent = stack[stack.length - 1].node;
      const node = makeNode(text, parent.depth + 1);
      parent.children.push(node);
      stack.push({ level, node });
    }

    if (!root) {
      root = makeNode(fallbackTitle || '思维导图', 0);
    }

    // Assign branch color index from top-level children
    root.children.forEach((child, idx) => {
      const assign = (n) => {
        n.branchIdx = idx;
        n.children.forEach(assign);
      };
      assign(child);
    });

    return root;
  }

  function wrapLines(text, maxWidth, fontSpec) {
    measureCtx.font = fontSpec;
    const words = [];
    // Split into CJK chars or latin tokens for natural wrapping
    const regex = /[\u4e00-\u9fff\u3000-\u303f\uff00-\uffef]|[^\s\u4e00-\u9fff]+|\s+/g;
    let m;
    while ((m = regex.exec(text)) !== null) words.push(m[0]);

    const lines = [];
    let current = '';
    for (const token of words) {
      const test = current + token;
      if (measureCtx.measureText(test).width <= maxWidth || !current) {
        current = test;
      } else {
        lines.push(current.trimEnd());
        current = token.trimStart();
      }
    }
    if (current) lines.push(current.trimEnd());
    let maxLineW = 0;
    for (const ln of lines) {
      maxLineW = Math.max(maxLineW, measureCtx.measureText(ln).width);
    }
    return { lines: lines.length ? lines : [''], maxLineW };
  }

  function countDescendants(node) {
    let count = 0;
    for (const c of node.children) count += 1 + countDescendants(c);
    return count;
  }

  function renderMindmapSVG(root, theme) {
    const isDark = theme === 'dark';
    const palettes = isDark
      ? [
          { stroke: '#38bdf8', fill: '#142433', border: '#2a5f85', text: '#e6edf3' },
          { stroke: '#34d399', fill: '#122923', border: '#246652', text: '#e6edf3' },
          { stroke: '#a78bfa', fill: '#211c36', border: '#54428e', text: '#e6edf3' },
          { stroke: '#fbbf24', fill: '#2c2414', border: '#755c22', text: '#e6edf3' },
          { stroke: '#fb7185', fill: '#2e1922', border: '#7a334a', text: '#e6edf3' },
          { stroke: '#2dd4bf', fill: '#12282a', border: '#236468', text: '#e6edf3' },
        ]
      : [
          { stroke: '#0284c7', fill: '#e0f2fe', border: '#7dd3fc', text: '#0c4a6e' },
          { stroke: '#059669', fill: '#d1fae5', border: '#6ee7b7', text: '#064e3b' },
          { stroke: '#7c3aed', fill: '#ede9fe', border: '#c4b5fd', text: '#4c1d95' },
          { stroke: '#d97706', fill: '#fef3c7', border: '#fcd34d', text: '#78350f' },
          { stroke: '#e11d48', fill: '#ffe4e6', border: '#fda4af', text: '#881337' },
          { stroke: '#0d9488', fill: '#ccfbf1', border: '#5eead4', text: '#134e4a' },
        ];

    const FONT_FAMILY = '-apple-system, BlinkMacSystemFont, "Segoe UI", "Noto Sans CJK SC", sans-serif';
    const H_GAP = 62;
    const V_GAP = 14;
    const PAD_OUTER = 44;

    // 1. Measure every visible node
    function measureNode(node) {
      const isRoot = node.depth === 0;
      const isL1 = node.depth === 1;
      const fontSize = isRoot ? 17 : isL1 ? 14.5 : 13;
      const fontWeight = isRoot ? 700 : isL1 ? 600 : 450;
      const padX = isRoot ? 22 : isL1 ? 16 : 13;
      const padY = isRoot ? 13 : isL1 ? 9 : 7;
      const maxTextW = isRoot ? 240 : isL1 ? 230 : 260;
      const lineHeight = Math.round(fontSize * 1.42);
      const fontSpec = `${fontWeight} ${fontSize}px ${FONT_FAMILY}`;
      const { lines, maxLineW } = wrapLines(node.text, maxTextW, fontSpec);

      node._fontSize = fontSize;
      node._fontWeight = fontWeight;
      node._lineHeight = lineHeight;
      node._lines = lines;
      node._padX = padX;
      node._padY = padY;
      node._w = Math.max(isRoot ? 110 : 72, Math.ceil(maxLineW + padX * 2 + (isRoot ? 0 : 4)));
      node._h = Math.max(isRoot ? 46 : 32, lines.length * lineHeight + padY * 2);

      const visChildren = node.collapsed ? [] : node.children;
      if (visChildren.length === 0) {
        node._subtreeH = node._h;
      } else {
        let sum = 0;
        for (let i = 0; i < visChildren.length; i++) {
          measureNode(visChildren[i]);
          sum += visChildren[i]._subtreeH;
          if (i > 0) sum += V_GAP;
        }
        node._subtreeH = Math.max(node._h, sum);
      }
    }

    measureNode(root);

    // 2. Assign x, y coordinates
    let maxX = 0;
    let maxY = 0;
    function layoutNode(node, x, topY) {
      node._x = x;
      node._y = topY + (node._subtreeH - node._h) / 2;
      maxX = Math.max(maxX, node._x + node._w + 30);
      maxY = Math.max(maxY, node._y + node._h);

      const visChildren = node.collapsed ? [] : node.children;
      if (visChildren.length > 0) {
        let totalChildrenH = 0;
        for (let i = 0; i < visChildren.length; i++) {
          totalChildrenH += visChildren[i]._subtreeH + (i > 0 ? V_GAP : 0);
        }
        let cy = topY + (node._subtreeH - totalChildrenH) / 2;
        for (const child of visChildren) {
          layoutNode(child, x + node._w + H_GAP, cy);
          cy += child._subtreeH + V_GAP;
        }
      }
    }

    layoutNode(root, PAD_OUTER, PAD_OUTER);

    const svgW = Math.ceil(maxX + PAD_OUTER);
    const svgH = Math.ceil(Math.max(maxY, root._subtreeH + PAD_OUTER) + PAD_OUTER);

    // 3. Build SVG markup
    const paths = [];
    const nodesSvg = [];

    function drawSubtree(node) {
      const pIdx = node.branchIdx >= 0 ? node.branchIdx % palettes.length : 0;
      const pal = palettes[pIdx];

      // Draw edges to visible children
      if (!node.collapsed) {
        for (const child of node.children) {
          const cPal = palettes[(child.branchIdx >= 0 ? child.branchIdx : 0) % palettes.length];
          const x1 = node._x + node._w;
          const y1 = node._y + node._h / 2;
          const x2 = child._x;
          const y2 = child._y + child._h / 2;
          const mx = x1 + (x2 - x1) * 0.52;
          const strokeW = node.depth === 0 ? 2.6 : 1.9;
          paths.push(
            `<path d="M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}" fill="none" stroke="${cPal.stroke}" stroke-opacity="${isDark ? 0.72 : 0.65}" stroke-width="${strokeW}" stroke-linecap="round" />`
          );
          drawSubtree(child);
        }
      }

      // Draw node box
      const isRoot = node.depth === 0;
      const isL1 = node.depth === 1;
      const rx = isRoot ? 16 : isL1 ? 11 : 8;
      const fill = isRoot
        ? 'url(#mmRootGrad)'
        : isL1
        ? pal.fill
        : isDark
        ? '#191e29'
        : '#ffffff';
      const stroke = isRoot ? 'none' : isL1 ? pal.border : isDark ? 'rgba(255,255,255,0.12)' : 'rgba(15,23,42,0.14)';
      const strokeW = isRoot ? 0 : isL1 ? 1.5 : 1;
      const textFill = isRoot ? '#ffffff' : isL1 ? pal.text : isDark ? '#dde5f0' : '#1e293b';

      let accentBar = '';
      if (node.depth >= 2) {
        accentBar = `<rect x="${node._x + 1}" y="${node._y + 5}" width="3.5" height="${Math.max(8, node._h - 10)}" rx="2" fill="${pal.stroke}" />`;
      }

      const textStartX = node._x + node._padX + (node.depth >= 2 ? 4 : 0);
      const firstLineY = node._y + node._padY + node._fontSize * 0.88;
      const textLinesSvg = node._lines
        .map(
          (ln, idx) =>
            `<text x="${textStartX}" y="${firstLineY + idx * node._lineHeight}" fill="${textFill}" font-size="${node._fontSize}" font-weight="${node._fontWeight}" font-family='${FONT_FAMILY}'>${escapeHtml(ln)}</text>`
        )
        .join('');

      // Collapse / expand badge if has children
      let toggleSvg = '';
      if (node.children.length > 0 && !isRoot) {
        const cx = node._x + node._w + 10;
        const cy = node._y + node._h / 2;
        if (node.collapsed) {
          const hiddenCount = countDescendants(node);
          toggleSvg = `
            <g class="mm-toggle" data-node-id="${node.id}">
              <circle cx="${cx}" cy="${cy}" r="10" fill="${pal.stroke}" />
              <text x="${cx}" y="${cy + 3.8}" text-anchor="middle" fill="#091119" font-size="10.5" font-weight="700" font-family='${FONT_FAMILY}'>${hiddenCount}</text>
            </g>`;
        } else {
          toggleSvg = `
            <g class="mm-toggle" data-node-id="${node.id}">
              <circle cx="${cx}" cy="${cy}" r="6.5" fill="${isDark ? '#111318' : '#ffffff'}" stroke="${pal.stroke}" stroke-width="1.6" />
              <line x1="${cx - 3}" y1="${cy}" x2="${cx + 3}" y2="${cy}" stroke="${pal.stroke}" stroke-width="1.5" stroke-linecap="round" />
            </g>`;
        }
      }

      nodesSvg.push(`
        <g class="mm-node" data-node-id="${node.id}">
          <rect class="mm-box" x="${node._x}" y="${node._y}" width="${node._w}" height="${node._h}" rx="${rx}" fill="${fill}" stroke="${stroke}" stroke-width="${strokeW}" ${isRoot ? 'filter="url(#mmRootShadow)"' : ''} />
          ${accentBar}
          ${textLinesSvg}
          ${toggleSvg}
        </g>`);
    }

    drawSubtree(root);

    const svgStr = `
      <svg xmlns="http://www.w3.org/2000/svg" width="${svgW}" height="${svgH}" viewBox="0 0 ${svgW} ${svgH}">
        <defs>
          <linearGradient id="mmRootGrad" x1="0%" y1="0%" x2="100%" y2="100%">
            <stop offset="0%" stop-color="#0ea5e9" />
            <stop offset="100%" stop-color="#6366f1" />
          </linearGradient>
          <filter id="mmRootShadow" x="-15%" y="-15%" width="130%" height="145%">
            <feDropShadow dx="0" dy="6" stdDeviation="8" flood-color="#38bdf8" flood-opacity="0.28" />
          </filter>
        </defs>
        <g class="mm-edges">${paths.join('')}</g>
        <g class="mm-nodes">${nodesSvg.join('')}</g>
      </svg>`;

    return { svgStr, width: svgW, height: svgH };
  }

  function findTreeNode(node, id) {
    if (!node) return null;
    if (node.id === id) return node;
    for (const c of node.children) {
      const found = findTreeNode(c, id);
      if (found) return found;
    }
    return null;
  }

  function renderCurrentMindmap(shouldFit = true) {
    if (!state.mindmapTree) return;
    const { svgStr, width, height } = renderMindmapSVG(state.mindmapTree, state.theme);
    elCanvasTransform.innerHTML = `<div class="svg-stage-wrap">${svgStr}</div>`;
    state.transform.contentW = width + 36;
    state.transform.contentH = height + 36;

    // Wire click-to-toggle
    elCanvasTransform.querySelectorAll('.mm-node, .mm-toggle').forEach((el) => {
      el.addEventListener('click', (e) => {
        e.stopPropagation();
        const id = el.getAttribute('data-node-id');
        const target = findTreeNode(state.mindmapTree, id);
        if (target && target.children.length > 0 && target.depth > 0) {
          target.collapsed = !target.collapsed;
          renderCurrentMindmap(false);
        }
      });
    });

    if (shouldFit) fitCanvasToViewport(32, 1.35);
    else applyTransform();
  }

  // ---------- Mermaid Renderer ----------
  let mermaidCounter = 0;
  async function renderCurrentMermaid(shouldFit = true) {
    if (!state.current) return;
    const src = state.current.content || '';
    try {
      const renderId = `mmd_${Date.now()}_${mermaidCounter++}`;
      const { svg } = await window.mermaid.render(renderId, src);
      elCanvasTransform.innerHTML = `<div class="svg-stage-wrap">${svg}</div>`;
      const svgEl = elCanvasTransform.querySelector('svg');
      if (svgEl) {
        svgEl.style.maxWidth = 'none';
        let w = 800;
        let h = 500;
        const vb = svgEl.getAttribute('viewBox');
        if (vb) {
          const parts = vb.trim().split(/[\s,]+/).map(Number);
          if (parts.length === 4 && parts[2] > 0 && parts[3] > 0) {
            w = parts[2];
            h = parts[3];
            svgEl.setAttribute('width', w);
            svgEl.setAttribute('height', h);
          }
        } else {
          const rect = svgEl.getBoundingClientRect();
          if (rect.width > 0 && rect.height > 0) {
            w = rect.width;
            h = rect.height;
          }
        }
        state.transform.contentW = w + 36;
        state.transform.contentH = h + 36;
        if (shouldFit) fitCanvasToViewport(36, 1.5);
        else applyTransform();
      }
    } catch (err) {
      elCanvasTransform.innerHTML = `<div class="svg-stage-wrap" style="color:#fb7185;padding:24px;max-width:600px;">
        <strong>Mermaid 渲染失败：</strong><br/><pre class="source-pre">${escapeHtml(err?.message || String(err))}</pre>
      </div>`;
      state.transform.contentW = 600;
      state.transform.contentH = 260;
      fitCanvasToViewport();
    }
  }

  // ---------- Markdown Renderer ----------
  async function renderCurrentMarkdown() {
    const raw = state.current.content || '';
    if (window.marked) {
      window.marked.setOptions({ gfm: true, breaks: true });
      elDocContent.innerHTML = window.marked.parse(raw);
    } else {
      elDocContent.innerHTML = `<pre class="source-pre">${escapeHtml(raw)}</pre>`;
    }

    // Also render fenced ```mermaid blocks embedded inside Markdown!
    const mermaidBlocks = elDocContent.querySelectorAll('pre code.language-mermaid');
    for (const codeEl of mermaidBlocks) {
      const pre = codeEl.parentElement;
      try {
        const renderId = `doc_mmd_${Date.now()}_${mermaidCounter++}`;
        const { svg } = await window.mermaid.render(renderId, codeEl.textContent || '');
        const wrap = document.createElement('div');
        wrap.style.cssText = 'display:flex;justify-content:center;overflow-x:auto;margin:16px 0;';
        wrap.innerHTML = svg;
        pre.replaceWith(wrap);
      } catch {}
    }
  }

  // ---------- Main Stage Switcher ----------
  function hideAllViewports() {
    elEmptyState.classList.add('hidden');
    elCanvasViewport.classList.add('hidden');
    elDocViewport.classList.add('hidden');
    elHtmlViewport.classList.add('hidden');
    elInfoBar.classList.add('hidden');
    elZoomControls.classList.add('hidden');
    elMindmapControls.classList.add('hidden');
    elBtnChecker.classList.add('hidden');
    elBtnSource.classList.add('hidden');
    elBtnCopy.classList.add('hidden');
    elBtnSaveGallery.classList.add('hidden');
  }

  async function displayCurrentItem() {
    const item = state.current;
    hideAllViewports();
    if (!item) {
      elTypeBadge.classList.add('hidden');
      elItemTitle.textContent = '等待 Agent 推送内容…';
      elEmptyState.classList.remove('hidden');
      return;
    }

    elTypeBadge.textContent = TYPE_LABELS[item.type] || item.type;
    elTypeBadge.classList.remove('hidden');
    elItemTitle.textContent = item.title;
    elBtnSource.classList.toggle('active', state.showSource);

    // Info bar
    const metaParts = [];
    if (item.meta?.width && item.meta?.height) metaParts.push(`${item.meta.width} × ${item.meta.height}`);
    if (item.meta?.size) metaParts.push(formatBytes(item.meta.size));
    metaParts.push(formatTime(item.createdAt));
    elInfoMeta.textContent = metaParts.join(' · ');
    elInfoNote.textContent = item.note || '';
    if (metaParts.length || item.note) elInfoBar.classList.remove('hidden');

    // Source code view mode for text items
    if (state.showSource && item.type !== 'image') {
      elBtnSource.classList.remove('hidden');
      elBtnCopy.classList.remove('hidden');
      elDocViewport.classList.remove('hidden');
      elDocContent.innerHTML = `<pre class="source-pre">${escapeHtml(item.content || '')}</pre>`;
      return;
    }

    if (item.type === 'image') {
      elZoomControls.classList.remove('hidden');
      elBtnChecker.classList.remove('hidden');
      elBtnSaveGallery.classList.remove('hidden');
      elCanvasViewport.classList.remove('hidden');
      elCanvasViewport.classList.toggle('checkerboard', state.checkerboard);
      elCanvasTransform.innerHTML = '';

      const img = document.createElement('img');
      img.className = 'canvas-image';
      img.alt = item.title;
      img.onload = () => {
        state.transform.contentW = img.naturalWidth || 800;
        state.transform.contentH = img.naturalHeight || 600;
        elInfoMeta.textContent = `${img.naturalWidth} × ${img.naturalHeight}${item.meta?.size ? ' · ' + formatBytes(item.meta.size) : ''} · ${formatTime(item.createdAt)}`;
        fitCanvasToViewport(28, 1.5);
      };
      img.src = item.assetUrl;
      elCanvasTransform.appendChild(img);
    } else if (item.type === 'mindmap') {
      elZoomControls.classList.remove('hidden');
      elMindmapControls.classList.remove('hidden');
      elBtnSource.classList.remove('hidden');
      elBtnCopy.classList.remove('hidden');
      elBtnSaveGallery.classList.remove('hidden');
      elCanvasViewport.classList.remove('hidden');
      elCanvasViewport.classList.remove('checkerboard');
      state.mindmapTree = parseMarkdownToTree(item.content || '', item.title);
      renderCurrentMindmap(true);
    } else if (item.type === 'mermaid') {
      elZoomControls.classList.remove('hidden');
      elBtnSource.classList.remove('hidden');
      elBtnCopy.classList.remove('hidden');
      elBtnSaveGallery.classList.remove('hidden');
      elCanvasViewport.classList.remove('hidden');
      elCanvasViewport.classList.remove('checkerboard');
      await renderCurrentMermaid(true);
    } else if (item.type === 'svg') {
      elZoomControls.classList.remove('hidden');
      elBtnChecker.classList.remove('hidden');
      elBtnSource.classList.remove('hidden');
      elBtnCopy.classList.remove('hidden');
      elBtnSaveGallery.classList.remove('hidden');
      elCanvasViewport.classList.remove('hidden');
      elCanvasViewport.classList.toggle('checkerboard', state.checkerboard);
      elCanvasTransform.innerHTML = `<div class="svg-stage-wrap">${item.content || ''}</div>`;
      const svgEl = elCanvasTransform.querySelector('svg');
      if (svgEl) {
        const vb = svgEl.getAttribute('viewBox');
        let w = parseFloat(svgEl.getAttribute('width')) || 512;
        let h = parseFloat(svgEl.getAttribute('height')) || 512;
        if (vb) {
          const p = vb.trim().split(/[\s,]+/).map(Number);
          if (p.length === 4 && p[2] > 0 && p[3] > 0) {
            w = p[2];
            h = p[3];
            svgEl.setAttribute('width', w);
            svgEl.setAttribute('height', h);
          }
        }
        state.transform.contentW = w + 36;
        state.transform.contentH = h + 36;
        fitCanvasToViewport(36, 2.0);
      }
    } else if (item.type === 'markdown') {
      elBtnSource.classList.remove('hidden');
      elBtnCopy.classList.remove('hidden');
      elDocViewport.classList.remove('hidden');
      elDocViewport.scrollTop = 0;
      await renderCurrentMarkdown();
    } else if (item.type === 'html') {
      elBtnSource.classList.remove('hidden');
      elBtnCopy.classList.remove('hidden');
      elHtmlViewport.classList.remove('hidden');
      elHtmlFrame.src = item.sandboxUrl || item.assetUrl;
    }
  }

  // ---------- History List ----------
  function getFilteredItems() {
    if (state.filter === 'all') return state.items;
    if (state.filter === 'mermaid') return state.items.filter((i) => i.type === 'mermaid' || i.type === 'svg');
    if (state.filter === 'markdown') return state.items.filter((i) => i.type === 'markdown' || i.type === 'html');
    return state.items.filter((i) => i.type === state.filter);
  }

  function renderHistoryList() {
    const list = getFilteredItems();
    if (!list.length) {
      elHistoryList.innerHTML = '<div class="history-empty">暂无相关推送记录</div>';
      return;
    }

    elHistoryList.innerHTML = list
      .map((item) => {
        const active = state.current && state.current.id === item.id;
        const thumb =
          item.type === 'image'
            ? `<div class="history-thumb"><img src="/assets/${encodeURIComponent(item.assetFile)}" loading="lazy" alt="" /></div>`
            : `<div class="history-thumb type-${item.type}">${TYPE_SHORT[item.type] || 'DOC'}</div>`;
        return `
          <div class="history-card ${active ? 'active' : ''}" data-id="${item.id}">
            ${thumb}
            <div class="history-info">
              <div class="history-card-title">${escapeHtml(item.title)}</div>
              <div class="history-card-sub">
                ${item.pinned ? '<span class="pin-tag">已置顶</span>' : ''}
                <span>${TYPE_LABELS[item.type] || item.type}</span>
                <span>·</span>
                <span>${formatTime(item.createdAt)}</span>
              </div>
            </div>
            <div class="history-actions">
              <button class="mini-btn btn-pin ${item.pinned ? 'pinned' : ''}" data-id="${item.id}" title="${item.pinned ? '取消置顶' : '置顶'}">
                <svg viewBox="0 0 24 24" width="13" height="13" fill="${item.pinned ? 'currentColor' : 'none'}" stroke="currentColor" stroke-width="2"><path d="M12 17v5M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16h14v-.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V7a1 1 0 0 1 1-1 2 2 0 0 0 0-4H8a2 2 0 0 0 0 4 1 1 0 0 1 1 1z"/></svg>
              </button>
              <button class="mini-btn danger btn-del" data-id="${item.id}" title="删除">
                <svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/><path d="M10 11v6M14 11v6"/></svg>
              </button>
            </div>
          </div>`;
      })
      .join('');

    elHistoryList.querySelectorAll('.history-card').forEach((card) => {
      card.addEventListener('click', () => openItem(card.dataset.id));
    });
    elHistoryList.querySelectorAll('.btn-pin').forEach((btn) => {
      btn.addEventListener('click', async (e) => {
        e.stopPropagation();
        const id = btn.dataset.id;
        const target = state.items.find((x) => x.id === id);
        if (!target) return;
        await fetch(`/api/items/${encodeURIComponent(id)}`, {
          method: 'PATCH',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ pinned: !target.pinned }),
        });
      });
    });
    elHistoryList.querySelectorAll('.btn-del').forEach((btn) => {
      btn.addEventListener('click', async (e) => {
        e.stopPropagation();
        const id = btn.dataset.id;
        await fetch(`/api/items/${encodeURIComponent(id)}`, { method: 'DELETE' });
      });
    });
  }

  // ---------- API & SSE ----------
  async function loadItems(selectFirst = false) {
    const res = await fetch('/api/items');
    const data = await res.json();
    if (data.ok) {
      state.items = data.items;
      renderHistoryList();
      if (selectFirst && !state.current && state.items.length > 0) {
        const urlId = new URLSearchParams(location.search).get('id');
        const targetId = urlId && state.items.some((x) => x.id === urlId) ? urlId : state.items[0].id;
        await openItem(targetId);
      }
    }
  }

  async function openItem(id) {
    if (!id) return;
    try {
      const res = await fetch(`/api/items/${encodeURIComponent(id)}`);
      const data = await res.json();
      if (!data.ok) return;
      state.current = data.item;
      state.showSource = false;
      renderHistoryList();
      await displayCurrentItem();
    } catch {}
  }

  // Exposed for Android MainActivity.onNewIntent
  window.openItem = (id) => {
    if (window.switchCanvasArea) window.switchCanvasArea('canvas');
    openItem(id);
  };
  window.agentShowToast = showToast;

  function reportVisibility(visible) {
    const payload = JSON.stringify({ clientId: state.clientId, visible });
    if (navigator.sendBeacon) {
      navigator.sendBeacon('/api/client-visibility', payload);
    } else {
      fetch('/api/client-visibility', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: payload,
      }).catch(() => {});
    }
  }

  let sse = null;
  function connectSSE() {
    if (sse) sse.close();
    const visible = document.visibilityState === 'visible' ? '1' : '0';
    sse = new EventSource(`/api/events?clientId=${encodeURIComponent(state.clientId)}&visible=${visible}`);

    sse.addEventListener('connected', () => {
      elConnDot.classList.remove('offline');
      elConnDot.title = '实时推送已连接';
      reportVisibility(document.visibilityState === 'visible');
    });

    sse.addEventListener('item_added', async (e) => {
      const { item, silent } = JSON.parse(e.data);
      state.items = [item, ...state.items.filter((x) => x.id !== item.id)];
      sortLocalItems();
      renderHistoryList();
      if (state.autoFollow && !silent) {
        await openItem(item.id);
        showToast(`新推送：${item.title}`);
      } else {
        showToast(`已收入历史：${item.title}`);
      }
    });

    sse.addEventListener('item_updated', (e) => {
      const { item } = JSON.parse(e.data);
      state.items = state.items.map((x) => (x.id === item.id ? item : x));
      sortLocalItems();
      renderHistoryList();
      if (state.current && state.current.id === item.id) {
        state.current = { ...state.current, ...item };
        elItemTitle.textContent = item.title;
      }
    });

    sse.addEventListener('item_deleted', async (e) => {
      const { id } = JSON.parse(e.data);
      state.items = state.items.filter((x) => x.id !== id);
      renderHistoryList();
      if (state.current && state.current.id === id) {
        state.current = null;
        if (state.items.length > 0) await openItem(state.items[0].id);
        else await displayCurrentItem();
      }
    });

    sse.onerror = () => {
      elConnDot.classList.add('offline');
      elConnDot.title = '连接中断，正在重连…';
    };
  }

  function sortLocalItems() {
    state.items.sort((a, b) => {
      if (Boolean(b.pinned) !== Boolean(a.pinned)) return b.pinned ? 1 : -1;
      return b.createdAt - a.createdAt;
    });
  }

  document.addEventListener('visibilitychange', () => {
    reportVisibility(document.visibilityState === 'visible');
  });
  window.addEventListener('focus', () => reportVisibility(true));
  window.addEventListener('blur', () => {
    // Keep visible=true if window is still visible side-by-side on desktop; only visibilityState hides it
    reportVisibility(document.visibilityState === 'visible');
  });

  // ---------- Save / Export to Android Gallery ----------
  async function exportCurrentSvgToGallery() {
    const svgEl = elCanvasTransform.querySelector('svg');
    if (!svgEl) return showToast('没有可导出的图形');

    const clone = svgEl.cloneNode(true);
    clone.setAttribute('xmlns', 'http://www.w3.org/2000/svg');
    let w = parseFloat(clone.getAttribute('width')) || 1200;
    let h = parseFloat(clone.getAttribute('height')) || 800;
    const vb = clone.getAttribute('viewBox');
    if (vb) {
      const p = vb.trim().split(/[\s,]+/).map(Number);
      if (p.length === 4 && p[2] > 0 && p[3] > 0) {
        w = p[2];
        h = p[3];
      }
    }
    clone.setAttribute('width', w);
    clone.setAttribute('height', h);

    // Add solid theme background rectangle for crisp gallery viewing
    const bgRect = document.createElementNS('http://www.w3.org/2000/svg', 'rect');
    bgRect.setAttribute('x', '0');
    bgRect.setAttribute('y', '0');
    bgRect.setAttribute('width', String(w));
    bgRect.setAttribute('height', String(h));
    bgRect.setAttribute('fill', state.theme === 'dark' ? '#111318' : '#f4f6fa');
    clone.insertBefore(bgRect, clone.firstChild);

    const xml = new XMLSerializer().serializeToString(clone);
    const svgDataUrl = 'data:image/svg+xml;base64,' + btoa(unescape(encodeURIComponent(xml)));

    // Try rasterizing to crisp 2x PNG
    try {
      const dataUrl = await new Promise((resolve, reject) => {
        const img = new Image();
        img.onload = () => {
          const scale = Math.min(2, 3600 / Math.max(w, h, 1));
          const canvas = document.createElement('canvas');
          canvas.width = Math.round(w * scale);
          canvas.height = Math.round(h * scale);
          const ctx = canvas.getContext('2d');
          ctx.fillStyle = state.theme === 'dark' ? '#111318' : '#f4f6fa';
          ctx.fillRect(0, 0, canvas.width, canvas.height);
          ctx.drawImage(img, 0, 0, canvas.width, canvas.height);
          resolve(canvas.toDataURL('image/png'));
        };
        img.onerror = reject;
        img.src = svgDataUrl;
      });
      const res = await fetch('/api/export-gallery', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ filename: state.current.title, dataUrl }),
      });
      const r = await res.json();
      if (r.ok) showToast(`已导出高清 PNG 到相册：Pictures/AgentCanvas/${r.fileName}`);
      else showToast(`导出失败：${r.error}`);
    } catch {
      // Fallback: save clean SVG directly
      const res = await fetch('/api/export-gallery', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ filename: state.current.title, dataUrl: svgDataUrl }),
      });
      const r = await res.json();
      if (r.ok) showToast(`已导出 SVG：Pictures/AgentCanvas/${r.fileName}`);
      else showToast(`导出失败：${r.error}`);
    }
  }

  // ---------- Toolbar Bindings ----------
  $('btn-sidebar').addEventListener('click', () => {
    state.sidebarTouched = true;
    elSidebar.classList.toggle('collapsed');
    if (state.current && ['image', 'mindmap', 'mermaid', 'svg'].includes(state.current.type) && !state.showSource) {
      setTimeout(() => fitCanvasToViewport(), 240);
    }
  });

  $('btn-zoom-in').addEventListener('click', () => setCanvasScale(state.transform.scale * 1.25));
  $('btn-zoom-out').addEventListener('click', () => setCanvasScale(state.transform.scale / 1.25));
  $('btn-zoom-fit').addEventListener('click', () => fitCanvasToViewport());
  $('btn-zoom-100').addEventListener('click', () => setCanvasScale(1));

  $('btn-mm-expand').addEventListener('click', () => {
    if (!state.mindmapTree) return;
    const walk = (n) => { n.collapsed = false; n.children.forEach(walk); };
    walk(state.mindmapTree);
    renderCurrentMindmap(true);
  });

  $('btn-mm-collapse').addEventListener('click', () => {
    if (!state.mindmapTree) return;
    const walk = (n) => {
      n.collapsed = n.depth >= 1 && n.children.length > 0;
      n.children.forEach(walk);
    };
    walk(state.mindmapTree);
    renderCurrentMindmap(true);
  });

  elBtnChecker.addEventListener('click', () => {
    state.checkerboard = !state.checkerboard;
    elBtnChecker.classList.toggle('active', state.checkerboard);
    elCanvasViewport.classList.toggle('checkerboard', state.checkerboard);
  });

  elBtnSource.addEventListener('click', () => {
    state.showSource = !state.showSource;
    displayCurrentItem();
  });

  elBtnCopy.addEventListener('click', async () => {
    if (!state.current || !state.current.content) return;
    try {
      if (window.AndroidHost && window.AndroidHost.copyText) {
        window.AndroidHost.copyText(state.current.content);
      } else {
        await navigator.clipboard.writeText(state.current.content);
      }
      showToast('已复制源码到剪贴板');
    } catch {
      showToast('复制失败，请手动选中复制');
    }
  });

  elBtnSaveGallery.addEventListener('click', async () => {
    if (!state.current) return;
    if (state.current.type === 'image') {
      const res = await fetch(`/api/items/${encodeURIComponent(state.current.id)}/save-gallery`, { method: 'POST' });
      const r = await res.json();
      if (r.ok) showToast(`已存到相册：Pictures/AgentCanvas/${r.fileName}`);
      else showToast(`保存失败：${r.error}`);
    } else {
      await exportCurrentSvgToGallery();
    }
  });

  elBtnAutoFollow.classList.toggle('active', state.autoFollow);
  elBtnAutoFollow.addEventListener('click', () => {
    state.autoFollow = !state.autoFollow;
    localStorage.setItem('agent_canvas_autofollow', state.autoFollow ? '1' : '0');
    elBtnAutoFollow.classList.toggle('active', state.autoFollow);
    elBtnAutoFollow.title = state.autoFollow ? '收到新推送时自动切到最新（已开启）' : '收到新推送时自动切到最新（已暂停）';
    showToast(state.autoFollow ? '已开启：新推送自动切换展示' : '已暂停自动切换（仍会收入历史）');
  });

  $('btn-theme').addEventListener('click', () => {
    applyTheme(state.theme === 'dark' ? 'light' : 'dark');
  });

  $('filter-pills').addEventListener('click', (e) => {
    const pill = e.target.closest('.pill');
    if (!pill) return;
    state.filter = pill.dataset.filter;
    document.querySelectorAll('.pill').forEach((p) => p.classList.toggle('active', p === pill));
    renderHistoryList();
  });

  // Keyboard shortcuts
  window.addEventListener('keydown', (e) => {
    if (e.target.tagName === 'INPUT' || e.target.tagName === 'TEXTAREA') return;
    if (e.key === '=' || e.key === '+') setCanvasScale(state.transform.scale * 1.2);
    else if (e.key === '-') setCanvasScale(state.transform.scale / 1.2);
    else if (e.key === '0') fitCanvasToViewport();
    else if (e.key === '1') setCanvasScale(1);
    else if (e.key === '[' || e.key === ']') {
      const list = getFilteredItems();
      if (!list.length || !state.current) return;
      const idx = list.findIndex((x) => x.id === state.current.id);
      const nextIdx = e.key === '[' ? Math.max(0, idx - 1) : Math.min(list.length - 1, idx + 1);
      if (nextIdx !== idx) openItem(list[nextIdx].id);
    }
  });

  // Auto-collapse sidebar on narrow split-screen windows unless user toggled it
  function syncResponsiveSidebar() {
    if (!state.sidebarTouched) {
      elSidebar.classList.toggle('collapsed', window.innerWidth < 860);
    }
  }
  window.addEventListener('resize', () => {
    syncResponsiveSidebar();
    if (state.current && ['image', 'mindmap', 'mermaid', 'svg'].includes(state.current.type) && !state.showSource) {
      fitCanvasToViewport();
    }
  });

  // Boot
  applyTheme(state.theme);
  syncResponsiveSidebar();
  connectSSE();
  loadItems(true);
})();
