package org.gbos.pilot;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class PilotAccessibilityService extends AccessibilityService {
    private static final String TAG = "AgentPilot";
    public static final int PORT = 7689;
    private static final int MAX_EVENTS = 80;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object eventLock = new Object();
    private final Deque<JSONObject> eventRing = new ArrayDeque<>(MAX_EVENTS);
    private volatile long lastEventTs = 0L;
    private volatile String lastEventPkg = "";
    private volatile String lastEventType = "";
    private volatile boolean connected = false;

    private final AtomicReference<NodeSnapshot> lastSnapshot =
            new AtomicReference<>(new NodeSnapshot(0L, new ArrayList<>()));

    private PilotHttpServer httpServer;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        connected = true;
        Log.i(TAG, "PilotAccessibilityService v2 (multi-display) connected, pid=" + Process.myPid());
        startServer();
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        connected = false;
        stopServer();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        connected = false;
        stopServer();
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
        Log.w(TAG, "PilotAccessibilityService interrupted");
    }

    private synchronized void startServer() {
        if (httpServer != null) return;
        try {
            httpServer = new PilotHttpServer(this, PORT);
            httpServer.start();
            Log.i(TAG, "HTTP bridge listening on 127.0.0.1:" + PORT);
        } catch (Exception e) {
            Log.e(TAG, "Failed to start HTTP server on port " + PORT, e);
            httpServer = null;
        }
    }

    private synchronized void stopServer() {
        if (httpServer != null) {
            httpServer.stop();
            httpServer = null;
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        long now = System.currentTimeMillis();
        String pkg = NodeSnapshot.safeStr(event.getPackageName());
        String typeName = eventTypeName(event.getEventType());
        lastEventTs = now;
        lastEventPkg = pkg;
        lastEventType = typeName;

        int et = event.getEventType();
        if (et == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || et == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
                || et == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                || et == AccessibilityEvent.TYPE_VIEW_FOCUSED) {
            JSONObject ev = new JSONObject();
            try {
                ev.put("ts", now);
                ev.put("type", typeName);
                ev.put("pkg", pkg);
                String cls = NodeSnapshot.shortClass(NodeSnapshot.safeStr(event.getClassName()));
                if (!cls.isEmpty()) ev.put("cls", cls);
                List<CharSequence> texts = event.getText();
                if (texts != null && !texts.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (CharSequence t : texts) {
                        if (t != null && t.length() > 0) {
                            if (sb.length() > 0) sb.append(" | ");
                            sb.append(t);
                        }
                    }
                    if (sb.length() > 0) ev.put("text", sb.toString());
                }
                String desc = NodeSnapshot.safeStr(event.getContentDescription());
                if (!desc.isEmpty()) ev.put("desc", desc);
            } catch (Exception ignored) {
            }
            synchronized (eventLock) {
                if (eventRing.size() >= MAX_EVENTS) eventRing.removeFirst();
                eventRing.addLast(ev);
                eventLock.notifyAll();
            }
        } else {
            synchronized (eventLock) {
                eventLock.notifyAll();
            }
        }
    }

    private static String eventTypeName(int et) {
        switch (et) {
            case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED: return "window_state";
            case AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED: return "window_content";
            case AccessibilityEvent.TYPE_WINDOWS_CHANGED: return "windows_changed";
            case AccessibilityEvent.TYPE_VIEW_FOCUSED: return "view_focused";
            case AccessibilityEvent.TYPE_VIEW_SCROLLED: return "view_scrolled";
            case AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED: return "notification_or_toast";
            default: return "type_" + et;
        }
    }

    public JSONObject handleHealth() throws Exception {
        List<NodeSnapshot.WinEntry> wins = safeGetWindows(-1);
        Set<Integer> dispIds = new LinkedHashSet<>();
        for (NodeSnapshot.WinEntry we : wins) dispIds.add(we.displayId);
        JSONArray dArr = new JSONArray();
        for (Integer d : dispIds) dArr.put(d);

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("service", "org.gbos.pilot/.PilotAccessibilityService");
        res.put("version", "2.1");
        res.put("connected", connected);
        res.put("pid", Process.myPid());
        res.put("port", PORT);
        res.put("displays", dArr);
        res.put("windowsCount", wins.size());
        res.put("lastEventTs", lastEventTs);
        res.put("lastEventPkg", lastEventPkg);
        res.put("lastEventType", lastEventType);
        res.put("snapshotNodes", lastSnapshot.get().allRecords.size());
        return res;
    }

    public JSONObject handleEvents(long sinceTs, int limit) throws Exception {
        JSONArray arr = new JSONArray();
        List<JSONObject> copy;
        synchronized (eventLock) {
            copy = new ArrayList<>(eventRing);
        }
        int start = Math.max(0, copy.size() - limit);
        for (int i = start; i < copy.size(); i++) {
            JSONObject ev = copy.get(i);
            if (ev.optLong("ts", 0L) >= sinceTs) {
                arr.put(ev);
            }
        }
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("events", arr);
        return res;
    }

    public JSONObject handleWindows(int displayFilter) throws Exception {
        List<NodeSnapshot.WinEntry> wins = safeGetWindows(displayFilter);
        JSONArray arr = new JSONArray();
        for (NodeSnapshot.WinEntry we : wins) {
            if (we == null || we.window == null) continue;
            arr.put(windowToJson(we));
        }
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("displayFilter", displayFilter);
        res.put("count", arr.length());
        res.put("windows", arr);
        return res;
    }

    private JSONObject windowToJson(NodeSnapshot.WinEntry we) throws Exception {
        AccessibilityWindowInfo w = we.window;
        JSONObject o = new JSONObject();
        o.put("displayId", we.displayId);
        o.put("id", w.getId());
        o.put("type", windowTypeName(w.getType()));
        o.put("title", NodeSnapshot.safeStr(w.getTitle()));
        AccessibilityNodeInfo root = w.getRoot();
        o.put("pkg", root != null ? NodeSnapshot.safeStr(root.getPackageName()) : "");
        o.put("layer", w.getLayer());
        o.put("active", w.isActive());
        o.put("focused", w.isFocused());
        Rect r = new Rect();
        w.getBoundsInScreen(r);
        JSONArray b = new JSONArray();
        b.put(r.left);
        b.put(r.top);
        b.put(r.right);
        b.put(r.bottom);
        o.put("bounds", b);
        return o;
    }

    private static String windowTypeName(int t) {
        switch (t) {
            case AccessibilityWindowInfo.TYPE_APPLICATION: return "application";
            case AccessibilityWindowInfo.TYPE_SYSTEM: return "system";
            case AccessibilityWindowInfo.TYPE_INPUT_METHOD: return "ime";
            case AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER: return "divider";
            case AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY: return "overlay";
            case 7: return "caption";
            default: return "type_" + t;
        }
    }

    public JSONObject handleTree(
            String pkgFilter,
            int winIdFilter,
            int displayFilter,
            boolean includeAll,
            boolean interactiveOnly,
            boolean includeSystem,
            int maxNodes
    ) throws Exception {
        long t0 = System.currentTimeMillis();
        List<NodeSnapshot.WinEntry> wins = safeGetWindows(displayFilter);
        List<NodeSnapshot.NodeRecord> allRecords = new ArrayList<>();
        JSONArray winArr = new JSONArray();
        int[] counter = new int[]{0};
        String pkgLower = pkgFilter == null ? "" : pkgFilter.toLowerCase(Locale.ROOT).trim();

        for (NodeSnapshot.WinEntry we : wins) {
            if (we == null || we.window == null) continue;
            AccessibilityWindowInfo w = we.window;
            if (winIdFilter >= 0 && w.getId() != winIdFilter) continue;
            int wtype = w.getType();
            if (!includeSystem && winIdFilter < 0 && pkgLower.isEmpty()
                    && wtype != AccessibilityWindowInfo.TYPE_APPLICATION
                    && wtype != AccessibilityWindowInfo.TYPE_SYSTEM) {
                continue;
            }
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) continue;
            String rootPkg = NodeSnapshot.safeStr(root.getPackageName());
            String title = NodeSnapshot.safeStr(w.getTitle());
            if (!pkgLower.isEmpty()) {
                if (!rootPkg.toLowerCase(Locale.ROOT).contains(pkgLower)
                        && !title.toLowerCase(Locale.ROOT).contains(pkgLower)) {
                    continue;
                }
            }
            if (!includeSystem && pkgLower.isEmpty() && winIdFilter < 0
                    && wtype == AccessibilityWindowInfo.TYPE_SYSTEM
                    && "com.android.systemui".equals(rootPkg)
                    && !title.toLowerCase(Locale.ROOT).contains("notification")
                    && !title.toLowerCase(Locale.ROOT).contains("quick")) {
                continue;
            }

            List<NodeSnapshot.NodeRecord> winRecords = new ArrayList<>();
            List<Integer> pathBuf = new ArrayList<>();
            collectNodes(root, we.displayId, w.getId(), rootPkg, pathBuf, winRecords, counter, includeAll, interactiveOnly, maxNodes, 0);

            if (!winRecords.isEmpty() || wtype == AccessibilityWindowInfo.TYPE_APPLICATION) {
                JSONObject wj = windowToJson(we);
                JSONArray nodesJson = new JSONArray();
                for (NodeSnapshot.NodeRecord nr : winRecords) {
                    nodesJson.put(nr.toJson());
                    allRecords.add(nr);
                }
                wj.put("nodesCount", winRecords.size());
                wj.put("nodes", nodesJson);
                winArr.put(wj);
            }
            if (counter[0] >= maxNodes) break;
        }

        long now = System.currentTimeMillis();
        lastSnapshot.set(new NodeSnapshot(now, allRecords));

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("displayFilter", displayFilter);
        res.put("snapshotTs", now);
        res.put("elapsedMs", now - t0);
        res.put("totalNodes", allRecords.size());
        res.put("windows", winArr);
        return res;
    }

    private void collectNodes(
            AccessibilityNodeInfo node,
            int displayId,
            int winId,
            String fallbackPkg,
            List<Integer> pathBuf,
            List<NodeSnapshot.NodeRecord> out,
            int[] counter,
            boolean includeAll,
            boolean interactiveOnly,
            int maxNodes,
            int depth
    ) {
        if (node == null || counter[0] >= maxNodes || depth > 40) return;

        boolean visible = node.isVisibleToUser();
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        boolean nonEmptyBounds = bounds.width() > 0 && bounds.height() > 0;

        String pkg = NodeSnapshot.safeStr(node.getPackageName());
        if (pkg.isEmpty()) pkg = fallbackPkg;
        String fullCls = NodeSnapshot.safeStr(node.getClassName());
        String fullId = NodeSnapshot.safeStr(node.getViewIdResourceName());
        String text = NodeSnapshot.safeStr(node.getText());
        String desc = NodeSnapshot.safeStr(node.getContentDescription());
        String hint = NodeSnapshot.safeStr(node.getHintText());
        String stateDesc = NodeSnapshot.safeStr(node.getStateDescription());

        boolean clickable = node.isClickable();
        boolean longClickable = node.isLongClickable();
        boolean editable = node.isEditable();
        boolean scrollable = node.isScrollable();
        boolean checkable = node.isCheckable();
        boolean checked = node.isChecked();
        boolean focusable = node.isFocusable();
        boolean focused = node.isFocused();
        boolean selected = node.isSelected();
        boolean password = node.isPassword();
        boolean enabled = node.isEnabled();

        boolean isInteractive = clickable || longClickable || editable || checkable || scrollable;
        boolean hasLabel = !text.isEmpty() || !desc.isEmpty() || !hint.isEmpty();

        boolean keep = visible && nonEmptyBounds && (
                includeAll
                || (interactiveOnly ? isInteractive : (isInteractive || hasLabel))
        );

        if (keep) {
            counter[0]++;
            int[] pathCopy = new int[pathBuf.size()];
            for (int i = 0; i < pathBuf.size(); i++) pathCopy[i] = pathBuf.get(i);
            out.add(new NodeSnapshot.NodeRecord(
                    counter[0], displayId, winId, pkg, fullCls, fullId,
                    text, desc, hint, stateDesc, bounds,
                    clickable, longClickable, editable, scrollable,
                    checkable, checked, focusable, focused, selected, password, enabled,
                    pathCopy
            ));
        }

        int cc = node.getChildCount();
        for (int i = 0; i < cc && counter[0] < maxNodes; i++) {
            AccessibilityNodeInfo ch = node.getChild(i);
            if (ch != null) {
                pathBuf.add(i);
                collectNodes(ch, displayId, winId, fallbackPkg, pathBuf, out, counter, includeAll, interactiveOnly, maxNodes, depth + 1);
                pathBuf.remove(pathBuf.size() - 1);
            }
        }
    }

    private static final class ResolvedTarget {
        final AccessibilityNodeInfo node;
        final Rect bounds;
        final int displayId;
        final String summary;

        ResolvedTarget(AccessibilityNodeInfo node, Rect bounds, int displayId, String summary) {
            this.node = node;
            this.bounds = bounds;
            this.displayId = displayId;
            this.summary = summary;
        }
    }

    private ResolvedTarget resolveTarget(JSONObject body) {
        int displayFilter = body.optInt("displayId", -1);
        List<NodeSnapshot.WinEntry> wins = safeGetWindows(displayFilter);
        int n = body.optInt("n", -1);
        if (n > 0) {
            NodeSnapshot snap = lastSnapshot.get();
            NodeSnapshot.NodeRecord rec = snap.byIndex.get(n);
            if (rec != null && (displayFilter < 0 || rec.displayId == displayFilter)) {
                List<NodeSnapshot.WinEntry> dWins = safeGetWindows(rec.displayId);
                AccessibilityNodeInfo live = NodeSnapshot.resolveLiveNode(dWins, rec);
                Rect r = new Rect(rec.bounds);
                if (live != null) live.getBoundsInScreen(r);
                String sum = "#" + n + " [d" + rec.displayId + "] " + rec.cls
                        + (rec.text.isEmpty() ? "" : " \"" + rec.text + "\"")
                        + (rec.desc.isEmpty() ? "" : " desc=\"" + rec.desc + "\"")
                        + (rec.id.isEmpty() ? "" : " id=" + rec.id);
                return new ResolvedTarget(live, r, rec.displayId, sum);
            }
            return null;
        }

        String pkg = body.optString("pkg", "").trim().toLowerCase(Locale.ROOT);
        String text = body.optString("text", "").trim();
        String textContains = body.optString("textContains", "").trim().toLowerCase(Locale.ROOT);
        String desc = body.optString("desc", "").trim().toLowerCase(Locale.ROOT);
        String id = body.optString("id", "").trim().toLowerCase(Locale.ROOT);
        String hint = body.optString("hint", "").trim().toLowerCase(Locale.ROOT);
        boolean wantEditable = body.optBoolean("editable", false);
        boolean wantFocused = body.optBoolean("focused", false);
        boolean wantScrollable = body.optBoolean("scrollable", false);
        int matchIndex = body.optInt("index", 0);

        boolean hasQuery = !text.isEmpty() || !textContains.isEmpty() || !desc.isEmpty()
                || !id.isEmpty() || !hint.isEmpty() || wantEditable || wantFocused || wantScrollable;
        if (!hasQuery) return null;

        List<ResolvedTarget> exactMatches = new ArrayList<>();
        List<ResolvedTarget> partialMatches = new ArrayList<>();
        for (NodeSnapshot.WinEntry we : wins) {
            if (we == null || we.window == null) continue;
            AccessibilityNodeInfo root = we.window.getRoot();
            if (root == null) continue;
            String rootPkg = NodeSnapshot.safeStr(root.getPackageName()).toLowerCase(Locale.ROOT);
            String title = NodeSnapshot.safeStr(we.window.getTitle()).toLowerCase(Locale.ROOT);
            if (!pkg.isEmpty() && !rootPkg.contains(pkg) && !title.contains(pkg)) continue;

            List<AccessibilityNodeInfo> stack = new ArrayList<>();
            stack.add(root);
            int visited = 0;
            while (!stack.isEmpty() && visited < 2000) {
                AccessibilityNodeInfo cur = stack.remove(stack.size() - 1);
                visited++;
                if (cur == null || !cur.isVisibleToUser()) continue;
                Rect r = new Rect();
                cur.getBoundsInScreen(r);
                if (r.width() <= 0 || r.height() <= 0) continue;

                boolean ok = true;
                boolean exact = true;
                String nt = NodeSnapshot.safeStr(cur.getText());
                String nd = NodeSnapshot.safeStr(cur.getContentDescription());
                String ni = NodeSnapshot.shortId(NodeSnapshot.safeStr(cur.getViewIdResourceName()));
                String nh = NodeSnapshot.safeStr(cur.getHintText());

                if (!text.isEmpty() && !nt.equalsIgnoreCase(text) && !nd.equalsIgnoreCase(text)) ok = false;
                if (ok && !textContains.isEmpty()) {
                    String ntl = nt.toLowerCase(Locale.ROOT);
                    String ndl = nd.toLowerCase(Locale.ROOT);
                    String nhl = nh.toLowerCase(Locale.ROOT);
                    if (!ntl.contains(textContains) && !ndl.contains(textContains) && !nhl.contains(textContains)) {
                        ok = false;
                    } else if (!ntl.equals(textContains) && !ndl.equals(textContains) && !nhl.equals(textContains)) {
                        exact = false;
                    }
                }
                if (ok && !desc.isEmpty()) {
                    String ndl = nd.toLowerCase(Locale.ROOT);
                    if (!ndl.contains(desc)) {
                        ok = false;
                    } else if (!ndl.equals(desc)) {
                        exact = false;
                    }
                }
                if (ok && !id.isEmpty()) {
                    String nil = ni.toLowerCase(Locale.ROOT);
                    if (!nil.contains(id)) {
                        ok = false;
                    } else if (!nil.equals(id)) {
                        exact = false;
                    }
                }
                if (ok && !hint.isEmpty()) {
                    String nhl = nh.toLowerCase(Locale.ROOT);
                    if (!nhl.contains(hint)) {
                        ok = false;
                    } else if (!nhl.equals(hint)) {
                        exact = false;
                    }
                }
                if (ok && wantEditable && !cur.isEditable()) ok = false;
                if (ok && wantFocused && !cur.isFocused()) ok = false;
                if (ok && wantScrollable && !cur.isScrollable()) ok = false;

                if (ok) {
                    String sum = "[d" + we.displayId + "] " + NodeSnapshot.shortClass(NodeSnapshot.safeStr(cur.getClassName()))
                            + (nt.isEmpty() ? "" : " \"" + nt + "\"")
                            + (nd.isEmpty() ? "" : " desc=\"" + nd + "\"")
                            + (ni.isEmpty() ? "" : " id=" + ni);
                    ResolvedTarget rt = new ResolvedTarget(cur, r, we.displayId, sum);
                    if (exact) {
                        exactMatches.add(rt);
                    } else {
                        partialMatches.add(rt);
                    }
                }

                int cc = cur.getChildCount();
                for (int i = cc - 1; i >= 0; i--) {
                    AccessibilityNodeInfo ch = cur.getChild(i);
                    if (ch != null) stack.add(ch);
                }
            }
        }
        if (matchIndex < 0) matchIndex = 0;
        if (matchIndex < exactMatches.size()) {
            return exactMatches.get(matchIndex);
        }
        int pIdx = matchIndex - exactMatches.size();
        if (pIdx < partialMatches.size()) {
            return partialMatches.get(pIdx);
        }
        return null;
    }

    public JSONObject handleAct(JSONObject body) throws Exception {
        String action = body.optString("action", "click").toLowerCase(Locale.ROOT);
        boolean fallbackTap = body.optBoolean("fallbackTap", true);
        JSONObject res = new JSONObject();

        if (action.startsWith("scroll_") && !body.has("n") && !body.has("text")
                && !body.has("textContains") && !body.has("id") && !body.has("desc")) {
            body.put("scrollable", true);
        }

        ResolvedTarget target = resolveTarget(body);
        if (target == null) {
            res.put("ok", false);
            res.put("error", "target_not_found");
            return res;
        }

        res.put("displayId", target.displayId);
        res.put("target", target.summary);
        JSONArray b = new JSONArray();
        b.put(target.bounds.left);
        b.put(target.bounds.top);
        b.put(target.bounds.right);
        b.put(target.bounds.bottom);
        res.put("bounds", b);

        boolean performed = false;
        String method = "none";

        switch (action) {
            case "click": {
                AccessibilityNodeInfo clickable = findAncestorClickable(target.node, false);
                if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    performed = true;
                    method = "a11y_click";
                } else if (fallbackTap && target.bounds.width() > 0 && target.bounds.height() > 0) {
                    performed = performTapGesture(target.bounds.centerX(), target.bounds.centerY(), 45, target.displayId);
                    method = "gesture_tap";
                }
                break;
            }
            case "long_click": {
                AccessibilityNodeInfo clickable = findAncestorClickable(target.node, true);
                if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
                    performed = true;
                    method = "a11y_long_click";
                } else if (fallbackTap && target.bounds.width() > 0 && target.bounds.height() > 0) {
                    performed = performTapGesture(target.bounds.centerX(), target.bounds.centerY(), 650, target.displayId);
                    method = "gesture_long_press";
                }
                break;
            }
            case "focus": {
                if (target.node != null) {
                    performed = target.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                    if (!performed) performed = target.node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    method = "a11y_focus";
                }
                break;
            }
            case "clear": {
                if (target.node != null) {
                    Bundle args = new Bundle();
                    args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "");
                    performed = target.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
                    method = "a11y_clear";
                }
                break;
            }
            case "scroll_down":
            case "scroll_up":
            case "scroll_left":
            case "scroll_right": {
                AccessibilityNodeInfo sc = findAncestorScrollable(target.node);
                if (sc != null) {
                    AccessibilityNodeInfo.AccessibilityAction a11yAct;
                    int legacyAct;
                    if ("scroll_down".equals(action)) {
                        a11yAct = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN;
                        legacyAct = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
                    } else if ("scroll_up".equals(action)) {
                        a11yAct = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP;
                        legacyAct = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
                    } else if ("scroll_right".equals(action)) {
                        a11yAct = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT;
                        legacyAct = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
                    } else {
                        a11yAct = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT;
                        legacyAct = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
                    }
                    performed = sc.performAction(a11yAct.getId());
                    if (!performed) performed = sc.performAction(legacyAct);
                    method = "a11y_scroll";
                }
                if (!performed && target.bounds.width() > 0 && target.bounds.height() > 0) {
                    Rect r = target.bounds;
                    int cx = r.centerX(), cy = r.centerY();
                    int dy = Math.max(120, (int) (r.height() * 0.35));
                    int dx = Math.max(120, (int) (r.width() * 0.35));
                    if ("scroll_down".equals(action)) {
                        performed = performSwipeGesture(cx, cy + dy / 2, cx, cy - dy / 2, 260, target.displayId);
                    } else if ("scroll_up".equals(action)) {
                        performed = performSwipeGesture(cx, cy - dy / 2, cx, cy + dy / 2, 260, target.displayId);
                    } else if ("scroll_right".equals(action)) {
                        performed = performSwipeGesture(cx + dx / 2, cy, cx - dx / 2, cy, 260, target.displayId);
                    } else {
                        performed = performSwipeGesture(cx - dx / 2, cy, cx + dx / 2, cy, 260, target.displayId);
                    }
                    method = "gesture_swipe";
                }
                break;
            }
            default:
                res.put("ok", false);
                res.put("error", "unknown_action:" + action);
                return res;
        }

        res.put("ok", performed);
        res.put("method", method);
        return res;
    }

    private static AccessibilityNodeInfo findAncestorClickable(AccessibilityNodeInfo node, boolean longClick) {
        AccessibilityNodeInfo cur = node;
        for (int i = 0; i < 5 && cur != null; i++) {
            if (longClick ? cur.isLongClickable() : cur.isClickable()) {
                return cur;
            }
            cur = cur.getParent();
        }
        return node;
    }

    private static AccessibilityNodeInfo findAncestorScrollable(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo cur = node;
        for (int i = 0; i < 6 && cur != null; i++) {
            if (cur.isScrollable()) return cur;
            cur = cur.getParent();
        }
        return null;
    }

    public JSONObject handleType(JSONObject body) throws Exception {
        String text = body.optString("text", "");
        String mode = body.optString("mode", "auto").toLowerCase(Locale.ROOT);
        boolean append = body.optBoolean("append", false);
        boolean submit = body.optBoolean("submit", false);
        boolean restoreClip = body.optBoolean("restoreClipboard", true);
        int displayFilter = body.optInt("displayId", -1);

        JSONObject res = new JSONObject();
        AccessibilityNodeInfo targetNode = null;
        Rect targetBounds = null;
        int resolvedDisplayId = displayFilter >= 0 ? displayFilter : 0;

        boolean hasSelector = body.has("n") || body.has("textFilter") || body.has("id")
                || body.has("hint") || body.has("desc");
        if (hasSelector) {
            JSONObject sel = new JSONObject();
            if (displayFilter >= 0) sel.put("displayId", displayFilter);
            if (body.has("n")) sel.put("n", body.getInt("n"));
            if (body.has("pkg")) sel.put("pkg", body.getString("pkg"));
            if (body.has("textFilter")) sel.put("textContains", body.getString("textFilter"));
            if (body.has("id")) sel.put("id", body.getString("id"));
            if (body.has("hint")) sel.put("hint", body.getString("hint"));
            if (body.has("desc")) sel.put("desc", body.getString("desc"));
            ResolvedTarget t = resolveTarget(sel);
            if (t != null) {
                targetNode = t.node;
                targetBounds = t.bounds;
                resolvedDisplayId = t.displayId;
            }
        } else if (displayFilter >= 0) {
            // Strictly stay on displayFilter: prefer focused editable, then any editable on that display
            JSONObject sel1 = new JSONObject();
            sel1.put("displayId", displayFilter);
            if (body.has("pkg")) sel1.put("pkg", body.getString("pkg"));
            sel1.put("editable", true);
            sel1.put("focused", true);
            ResolvedTarget t = resolveTarget(sel1);
            if (t == null) {
                JSONObject sel2 = new JSONObject();
                sel2.put("displayId", displayFilter);
                if (body.has("pkg")) sel2.put("pkg", body.getString("pkg"));
                sel2.put("editable", true);
                t = resolveTarget(sel2);
            }
            if (t != null) {
                targetNode = t.node;
                targetBounds = t.bounds;
                resolvedDisplayId = t.displayId;
            }
        } else {
            AccessibilityNodeInfo focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focused != null && focused.isVisibleToUser()) {
                targetNode = focused;
                targetBounds = new Rect();
                focused.getBoundsInScreen(targetBounds);
            } else {
                JSONObject sel = new JSONObject();
                if (body.has("pkg")) sel.put("pkg", body.getString("pkg"));
                sel.put("editable", true);
                ResolvedTarget t = resolveTarget(sel);
                if (t != null) {
                    targetNode = t.node;
                    targetBounds = t.bounds;
                    resolvedDisplayId = t.displayId;
                }
            }
        }

        if (targetNode != null) {
            targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }

        String finalText = text;
        if (append && targetNode != null) {
            String cur = NodeSnapshot.safeStr(targetNode.getText());
            String hint = NodeSnapshot.safeStr(targetNode.getHintText());
            if (!cur.isEmpty() && !cur.equals(hint)) {
                finalText = cur + text;
            }
        }

        boolean ok = false;
        String method = "none";
        boolean needCtrlV = false;

        if (!"paste".equals(mode) && targetNode != null && targetNode.isEditable()) {
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText);
            boolean setOk = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            if (setOk) {
                try { Thread.sleep(40); } catch (InterruptedException ignored) {}
                targetNode.refresh();
                String after = NodeSnapshot.safeStr(targetNode.getText());
                if (targetNode.isPassword() || after.contains(text) || finalText.isEmpty()) {
                    ok = true;
                    method = "a11y_set_text";
                }
            }
        }

        if (!ok) {
            ClipData oldClip = restoreClip ? getClipboardSafe() : null;
            boolean clipOk = setClipboardSafe(text);
            if (clipOk) {
                if (targetNode != null) {
                    if (!append && targetNode.isEditable()) {
                        String cur = NodeSnapshot.safeStr(targetNode.getText());
                        if (!cur.isEmpty()) {
                            Bundle selArgs = new Bundle();
                            selArgs.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0);
                            selArgs.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cur.length());
                            targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs);
                        }
                    }
                    ok = targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                    if (ok) {
                        method = "clipboard_a11y_paste";
                    } else {
                        needCtrlV = true;
                        method = "clipboard_staged_need_ctrl_v";
                    }
                } else {
                    needCtrlV = true;
                    method = "clipboard_staged_need_ctrl_v";
                }
                if (restoreClip && oldClip != null) {
                    final ClipData toRestore = oldClip;
                    mainHandler.postDelayed(() -> restoreClipboardSafe(toRestore), needCtrlV ? 1200 : 350);
                }
            }
        }

        boolean submitted = false;
        boolean needEnter = false;
        if (submit) {
            if (targetNode != null && !needCtrlV) {
                submitted = targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
            }
            if (!submitted) needEnter = true;
        }

        res.put("ok", ok || needCtrlV);
        res.put("displayId", resolvedDisplayId);
        res.put("method", method);
        res.put("needCtrlV", needCtrlV);
        res.put("submitted", submitted);
        res.put("needEnter", needEnter);
        if (targetBounds != null) {
            JSONArray b = new JSONArray();
            b.put(targetBounds.left);
            b.put(targetBounds.top);
            b.put(targetBounds.right);
            b.put(targetBounds.bottom);
            res.put("bounds", b);
        }
        return res;
    }

    public JSONObject handleClipboardGet() throws Exception {
        JSONObject res = new JSONObject();
        ClipData cd = getClipboardSafe();
        String txt = "";
        if (cd != null && cd.getItemCount() > 0) {
            CharSequence cs = cd.getItemAt(0).coerceToText(this);
            if (cs != null) txt = cs.toString();
        }
        res.put("ok", true);
        res.put("text", txt);
        return res;
    }

    public JSONObject handleClipboardSet(JSONObject body) throws Exception {
        String txt = body.optString("text", "");
        boolean ok = setClipboardSafe(txt);
        JSONObject res = new JSONObject();
        res.put("ok", ok);
        res.put("length", txt.length());
        return res;
    }

    private ClipData getClipboardSafe() {
        AtomicReference<ClipData> ref = new AtomicReference<>(null);
        CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip()) {
                    ref.set(cm.getPrimaryClip());
                }
            } catch (Throwable t) {
                Log.w(TAG, "getClipboardSafe failed: " + t.getMessage());
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(1500, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        return ref.get();
    }

    private boolean setClipboardSafe(String text) {
        AtomicBoolean ok = new AtomicBoolean(false);
        CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("gbos-pilot", text));
                    ok.set(true);
                }
            } catch (Throwable t) {
                Log.w(TAG, "setClipboardSafe failed: " + t.getMessage());
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(1500, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        return ok.get();
    }

    private void restoreClipboardSafe(ClipData oldClip) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && oldClip != null) {
                cm.setPrimaryClip(oldClip);
            }
        } catch (Throwable ignored) {
        }
    }

    public JSONObject handleGesture(JSONObject body) throws Exception {
        String kind = body.optString("kind", "tap").toLowerCase(Locale.ROOT);
        int displayId = body.optInt("displayId", 0);
        boolean ok;
        switch (kind) {
            case "tap":
                ok = performTapGesture(body.getInt("x"), body.getInt("y"), body.optInt("durationMs", 45), displayId);
                break;
            case "long_press":
                ok = performTapGesture(body.getInt("x"), body.getInt("y"), body.optInt("durationMs", 650), displayId);
                break;
            case "double_tap":
                ok = performTapGesture(body.getInt("x"), body.getInt("y"), 35, displayId);
                try { Thread.sleep(70); } catch (InterruptedException ignored) {}
                ok = ok && performTapGesture(body.getInt("x"), body.getInt("y"), 35, displayId);
                break;
            case "swipe":
                ok = performSwipeGesture(
                        body.getInt("x1"), body.getInt("y1"),
                        body.getInt("x2"), body.getInt("y2"),
                        body.optInt("durationMs", 280),
                        displayId
                );
                break;
            case "stroke": {
                JSONArray pts = body.optJSONArray("points");
                if (pts == null || pts.length() < 2) {
                    JSONObject err = new JSONObject();
                    err.put("ok", false);
                    err.put("error", "stroke_requires_at_least_2_points");
                    return err;
                }
                float[] xs = new float[pts.length()];
                float[] ys = new float[pts.length()];
                for (int i = 0; i < pts.length(); i++) {
                    JSONArray p = pts.getJSONArray(i);
                    xs[i] = (float) p.getDouble(0);
                    ys[i] = (float) p.getDouble(1);
                }
                boolean smooth = body.optBoolean("smooth", true);
                int dur = body.optInt("durationMs", 0);
                ok = performStrokeGesture(xs, ys, dur, smooth, displayId);
                break;
            }
            default:
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", "unknown_gesture:" + kind);
                return err;
        }
        JSONObject res = new JSONObject();
        res.put("ok", ok);
        res.put("kind", kind);
        res.put("displayId", displayId);
        return res;
    }

    private boolean performTapGesture(int x, int y, int durationMs, int displayId) {
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, Math.max(15, durationMs));
        GestureDescription.Builder b = new GestureDescription.Builder().setDisplayId(displayId).addStroke(stroke);
        return dispatchGestureSync(b.build(), durationMs + 1500);
    }

    private boolean performSwipeGesture(int x1, int y1, int x2, int y2, int durationMs, int displayId) {
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, Math.max(50, durationMs));
        GestureDescription.Builder b = new GestureDescription.Builder().setDisplayId(displayId).addStroke(stroke);
        return dispatchGestureSync(b.build(), durationMs + 2000);
    }

    private boolean performStrokeGesture(float[] xs, float[] ys, int durationMs, boolean smooth, int displayId) {
        int n = xs.length;
        Path path = new Path();
        path.moveTo(xs[0], ys[0]);
        double totalLen = 0.0;
        for (int i = 1; i < n; i++) {
            double dx = xs[i] - xs[i - 1];
            double dy = ys[i] - ys[i - 1];
            totalLen += Math.hypot(dx, dy);
        }
        if (smooth && n >= 3) {
            for (int i = 1; i < n - 1; i++) {
                float midX = (xs[i] + xs[i + 1]) * 0.5f;
                float midY = (ys[i] + ys[i + 1]) * 0.5f;
                path.quadTo(xs[i], ys[i], midX, midY);
            }
            path.lineTo(xs[n - 1], ys[n - 1]);
        } else {
            for (int i = 1; i < n; i++) {
                path.lineTo(xs[i], ys[i]);
            }
        }
        int dur = durationMs > 0 ? durationMs : (int) Math.max(120, Math.min(2500, totalLen * 0.75 + 80));
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, Math.max(50, dur));
        GestureDescription.Builder b = new GestureDescription.Builder().setDisplayId(displayId).addStroke(stroke);
        return dispatchGestureSync(b.build(), dur + 2500);
    }

    private boolean dispatchGestureSync(GestureDescription gd, long timeoutMs) {
        AtomicBoolean ok = new AtomicBoolean(false);
        CountDownLatch latch = new CountDownLatch(1);
        boolean dispatched = dispatchGesture(gd, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                ok.set(true);
                latch.countDown();
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                ok.set(false);
                latch.countDown();
            }
        }, mainHandler);
        if (!dispatched) return false;
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
        return ok.get();
    }

    public JSONObject handleGlobal(JSONObject body) throws Exception {
        String name = body.optString("action", "").toLowerCase(Locale.ROOT);
        int code;
        switch (name) {
            case "back": code = GLOBAL_ACTION_BACK; break;
            case "home": code = GLOBAL_ACTION_HOME; break;
            case "recents": code = GLOBAL_ACTION_RECENTS; break;
            case "notifications": code = GLOBAL_ACTION_NOTIFICATIONS; break;
            case "quick_settings": code = GLOBAL_ACTION_QUICK_SETTINGS; break;
            case "dismiss_notifications": code = GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE; break;
            case "all_apps": code = GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS; break;
            case "screenshot": code = GLOBAL_ACTION_TAKE_SCREENSHOT; break;
            case "lock_screen": code = GLOBAL_ACTION_LOCK_SCREEN; break;
            case "power_dialog": code = GLOBAL_ACTION_POWER_DIALOG; break;
            case "split_screen": code = GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN; break;
            default:
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", "unknown_global_action:" + name);
                return err;
        }
        boolean ok = performGlobalAction(code);
        JSONObject res = new JSONObject();
        res.put("ok", ok);
        res.put("action", name);
        return res;
    }

    public JSONObject handleWait(JSONObject body) throws Exception {
        long timeoutMs = Math.max(200, Math.min(60000, body.optLong("timeoutMs", 8000)));
        boolean gone = body.optBoolean("gone", false);
        long t0 = System.currentTimeMillis();
        long deadline = t0 + timeoutMs;

        while (true) {
            ResolvedTarget t = resolveTarget(body);
            boolean matched = (t != null);
            if ((gone && !matched) || (!gone && matched)) {
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("gone", gone);
                res.put("elapsedMs", System.currentTimeMillis() - t0);
                if (t != null) {
                    res.put("displayId", t.displayId);
                    res.put("target", t.summary);
                    JSONArray b = new JSONArray();
                    b.put(t.bounds.left);
                    b.put(t.bounds.top);
                    b.put(t.bounds.right);
                    b.put(t.bounds.bottom);
                    res.put("bounds", b);
                }
                return res;
            }
            long rem = deadline - System.currentTimeMillis();
            if (rem <= 0) {
                JSONObject res = new JSONObject();
                res.put("ok", false);
                res.put("error", "timeout");
                res.put("elapsedMs", System.currentTimeMillis() - t0);
                return res;
            }
            synchronized (eventLock) {
                try {
                    eventLock.wait(Math.min(rem, 250));
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }
        JSONObject res = new JSONObject();
        res.put("ok", false);
        res.put("error", "interrupted");
        return res;
    }

    private List<NodeSnapshot.WinEntry> safeGetWindows(int displayFilter) {
        List<NodeSnapshot.WinEntry> out = new ArrayList<>();
        try {
            SparseArray<List<AccessibilityWindowInfo>> all = getWindowsOnAllDisplays();
            if (all != null) {
                for (int i = 0; i < all.size(); i++) {
                    int did = all.keyAt(i);
                    if (displayFilter >= 0 && did != displayFilter) continue;
                    List<AccessibilityWindowInfo> wl = all.valueAt(i);
                    if (wl != null) {
                        for (AccessibilityWindowInfo w : wl) {
                            if (w != null) out.add(new NodeSnapshot.WinEntry(did, w));
                        }
                    }
                }
                return out;
            }
        } catch (Throwable t) {
            Log.w(TAG, "getWindowsOnAllDisplays failed: " + t.getMessage());
        }
        if (displayFilter < 0 || displayFilter == 0) {
            try {
                List<AccessibilityWindowInfo> list = getWindows();
                if (list != null) {
                    for (AccessibilityWindowInfo w : list) {
                        if (w != null) out.add(new NodeSnapshot.WinEntry(0, w));
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }
}
