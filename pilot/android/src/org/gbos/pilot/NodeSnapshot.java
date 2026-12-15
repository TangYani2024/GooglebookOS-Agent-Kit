package org.gbos.pilot;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Lightweight, leak-free multi-display snapshot of interactive/meaningful UI nodes.
 */
public final class NodeSnapshot {

    public static final class WinEntry {
        public final int displayId;
        public final AccessibilityWindowInfo window;

        public WinEntry(int displayId, AccessibilityWindowInfo window) {
            this.displayId = displayId;
            this.window = window;
        }
    }

    public static final class NodeRecord {
        public final int index;
        public final int displayId;
        public final int windowId;
        public final String pkg;
        public final String cls;
        public final String fullCls;
        public final String id;
        public final String fullId;
        public final String text;
        public final String desc;
        public final String hint;
        public final String stateDesc;
        public final Rect bounds;
        public final int cx;
        public final int cy;
        public final boolean clickable;
        public final boolean longClickable;
        public final boolean editable;
        public final boolean scrollable;
        public final boolean checkable;
        public final boolean checked;
        public final boolean focusable;
        public final boolean focused;
        public final boolean selected;
        public final boolean password;
        public final boolean enabled;
        public final int[] childPath;

        public NodeRecord(
                int index,
                int displayId,
                int windowId,
                String pkg,
                String fullCls,
                String fullId,
                String text,
                String desc,
                String hint,
                String stateDesc,
                Rect bounds,
                boolean clickable,
                boolean longClickable,
                boolean editable,
                boolean scrollable,
                boolean checkable,
                boolean checked,
                boolean focusable,
                boolean focused,
                boolean selected,
                boolean password,
                boolean enabled,
                int[] childPath
        ) {
            this.index = index;
            this.displayId = displayId;
            this.windowId = windowId;
            this.pkg = pkg;
            this.fullCls = fullCls;
            this.cls = shortClass(fullCls);
            this.fullId = fullId;
            this.id = shortId(fullId);
            this.text = text;
            this.desc = desc;
            this.hint = hint;
            this.stateDesc = stateDesc;
            this.bounds = new Rect(bounds);
            this.cx = bounds.centerX();
            this.cy = bounds.centerY();
            this.clickable = clickable;
            this.longClickable = longClickable;
            this.editable = editable;
            this.scrollable = scrollable;
            this.checkable = checkable;
            this.checked = checked;
            this.focusable = focusable;
            this.focused = focused;
            this.selected = selected;
            this.password = password;
            this.enabled = enabled;
            this.childPath = childPath;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("n", index);
                o.put("displayId", displayId);
                o.put("winId", windowId);
                o.put("pkg", pkg);
                o.put("cls", cls);
                if (!id.isEmpty()) o.put("id", id);
                if (!text.isEmpty()) o.put("text", text);
                if (!desc.isEmpty()) o.put("desc", desc);
                if (!hint.isEmpty()) o.put("hint", hint);
                if (!stateDesc.isEmpty()) o.put("state", stateDesc);
                JSONArray b = new JSONArray();
                b.put(bounds.left);
                b.put(bounds.top);
                b.put(bounds.right);
                b.put(bounds.bottom);
                o.put("bounds", b);
                o.put("cx", cx);
                o.put("cy", cy);
                JSONArray flags = new JSONArray();
                if (clickable) flags.put("click");
                if (longClickable) flags.put("long");
                if (editable) flags.put("edit");
                if (scrollable) flags.put("scroll");
                if (checkable) flags.put("check");
                if (checked) flags.put("checked");
                if (focused) flags.put("focused");
                else if (focusable && (editable || clickable)) flags.put("focus");
                if (selected) flags.put("selected");
                if (password) flags.put("pw");
                if (!enabled) flags.put("disabled");
                o.put("flags", flags);
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    public final long timestampMs;
    public final Map<Integer, NodeRecord> byIndex;
    public final List<NodeRecord> allRecords;

    public NodeSnapshot(long timestampMs, List<NodeRecord> records) {
        this.timestampMs = timestampMs;
        this.allRecords = Collections.unmodifiableList(records);
        Map<Integer, NodeRecord> map = new HashMap<>(records.size() * 2 + 1);
        for (NodeRecord r : records) {
            map.put(r.index, r);
        }
        this.byIndex = Collections.unmodifiableMap(map);
    }

    public static String shortClass(String full) {
        if (full == null || full.isEmpty()) return "";
        int dot = full.lastIndexOf('.');
        return dot >= 0 && dot + 1 < full.length() ? full.substring(dot + 1) : full;
    }

    public static String shortId(String full) {
        if (full == null || full.isEmpty()) return "";
        int slash = full.indexOf(":id/");
        if (slash >= 0 && slash + 4 < full.length()) {
            return full.substring(slash + 4);
        }
        return full;
    }

    public static String safeStr(CharSequence cs) {
        if (cs == null) return "";
        return cs.toString().trim();
    }

    public static AccessibilityNodeInfo resolveLiveNode(
            List<WinEntry> windows,
            NodeRecord rec
    ) {
        if (windows == null || rec == null) return null;
        WinEntry targetWin = null;
        for (WinEntry we : windows) {
            if (we != null && we.window != null && we.displayId == rec.displayId && we.window.getId() == rec.windowId) {
                targetWin = we;
                break;
            }
        }
        if (targetWin != null) {
            AccessibilityNodeInfo root = targetWin.window.getRoot();
            if (root != null) {
                AccessibilityNodeInfo byPath = walkByPath(root, rec.childPath);
                if (byPath != null && looselyMatches(byPath, rec)) {
                    return byPath;
                }
                AccessibilityNodeInfo bySearch = findBestMatch(root, rec);
                if (bySearch != null) return bySearch;
            }
        }
        for (WinEntry we : windows) {
            if (we == null || we.window == null || we.displayId != rec.displayId) continue;
            AccessibilityNodeInfo root = we.window.getRoot();
            if (root == null) continue;
            String rootPkg = safeStr(root.getPackageName());
            if (!rec.pkg.isEmpty() && !rec.pkg.equals(rootPkg)) continue;
            AccessibilityNodeInfo bySearch = findBestMatch(root, rec);
            if (bySearch != null) return bySearch;
        }
        return null;
    }

    private static AccessibilityNodeInfo walkByPath(AccessibilityNodeInfo root, int[] path) {
        AccessibilityNodeInfo cur = root;
        for (int idx : path) {
            if (cur == null || idx < 0 || idx >= cur.getChildCount()) {
                return null;
            }
            cur = cur.getChild(idx);
        }
        return cur;
    }

    private static boolean looselyMatches(AccessibilityNodeInfo node, NodeRecord rec) {
        String cls = shortClass(safeStr(node.getClassName()));
        if (!rec.cls.isEmpty() && !rec.cls.equals(cls)) return false;
        String id = shortId(safeStr(node.getViewIdResourceName()));
        if (!rec.id.isEmpty() && !rec.id.equals(id)) return false;
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (Math.abs(r.centerX() - rec.cx) <= 80 && Math.abs(r.centerY() - rec.cy) <= 80) {
            return true;
        }
        String text = safeStr(node.getText());
        String desc = safeStr(node.getContentDescription());
        if (!rec.text.isEmpty() && rec.text.equals(text)) return true;
        if (!rec.desc.isEmpty() && rec.desc.equals(desc)) return true;
        return !rec.id.isEmpty() && rec.id.equals(id);
    }

    private static AccessibilityNodeInfo findBestMatch(AccessibilityNodeInfo root, NodeRecord rec) {
        List<AccessibilityNodeInfo> stack = new ArrayList<>();
        stack.add(root);
        AccessibilityNodeInfo best = null;
        int bestScore = 0;
        int visited = 0;
        while (!stack.isEmpty() && visited < 1500) {
            AccessibilityNodeInfo cur = stack.remove(stack.size() - 1);
            visited++;
            if (cur == null) continue;
            int score = 0;
            String id = shortId(safeStr(cur.getViewIdResourceName()));
            String text = safeStr(cur.getText());
            String desc = safeStr(cur.getContentDescription());
            String cls = shortClass(safeStr(cur.getClassName()));
            Rect r = new Rect();
            cur.getBoundsInScreen(r);
            if (!rec.id.isEmpty() && rec.id.equals(id)) score += 50;
            if (!rec.text.isEmpty() && rec.text.equals(text)) score += 40;
            if (!rec.desc.isEmpty() && rec.desc.equals(desc)) score += 40;
            if (!rec.cls.isEmpty() && rec.cls.equals(cls)) score += 10;
            int dist = Math.abs(r.centerX() - rec.cx) + Math.abs(r.centerY() - rec.cy);
            if (dist <= 10) score += 30;
            else if (dist <= 60) score += 15;
            if (score > bestScore && score >= 40) {
                bestScore = score;
                best = cur;
            }
            int cc = cur.getChildCount();
            for (int i = cc - 1; i >= 0; i--) {
                AccessibilityNodeInfo ch = cur.getChild(i);
                if (ch != null) stack.add(ch);
            }
        }
        return best;
    }
}
