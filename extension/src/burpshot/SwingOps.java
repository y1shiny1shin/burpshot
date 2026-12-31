package burpshot;

import burp.api.montoya.MontoyaApi;

import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.text.JTextComponent;
import java.awt.*;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

/**
 * All Swing / UI introspection and automation used by the BurpShot bridge.
 *
 * Key property: every capture is produced by asking Burp's own Swing component hierarchy to paint
 * itself (printAll) into an offscreen image. That renders the real, current UI regardless of
 * whether the Burp window is frontmost, covered by other windows, on another Space, or minimized.
 */
public final class SwingOps {
    private final MontoyaApi api;

    /** Last keyword-search hit offset per editor, so {@code next:true} can advance to the following match. */
    private final Map<JTextComponent, Integer> lastMatchOffset = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    public SwingOps(MontoyaApi api) {
        this.api = api;
    }

    // ------------------------------------------------------------------ EDT helpers

    public static <T> T edt(Callable<T> c) throws Exception {
        if (SwingUtilities.isEventDispatchThread()) return c.call();
        AtomicReference<T> ref = new AtomicReference<>();
        AtomicReference<Exception> err = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> {
            try { ref.set(c.call()); } catch (Exception e) { err.set(e); }
        });
        if (err.get() != null) throw err.get();
        return ref.get();
    }

    // ------------------------------------------------------------------ tab matching

    /** Logical tool name -> accepted (normalized) tab title fragments. */
    private static final String[][] TOOL_GROUPS = {
            {"dashboard", "仪表盘", "仪表板", "控制面板"},
            {"target", "目标"},
            {"proxy", "代理"},
            {"repeater", "重放器", "重放", "中继器"},
            {"intruder", "入侵者", "入侵", "攻击器"},
            {"collaborator", "协作者", "协作器"},
            {"logger", "日志", "记录器"},
            {"organizer", "组织者", "组织器", "整理器"},
            {"extensions", "扩展", "插件"},
            {"settings", "设置"},
            {"ai", "burpai", "人工智能"},
            {"burpshot"},
    };

    /** Sub-tab aliases (Proxy sub-tabs and similar). */
    private static final String[][] SUBTAB_GROUPS = {
            {"httphistory", "http历史记录", "http历史"},
            {"websocket历史记录", "websocketshistory", "websocket历史"},
            {"intercept", "拦截"},
            {"matchandreplace", "匹配和替换"},
    };

    /** Lowercase and strip whitespace / punctuation so "Repeater(重放器)" -> "repeater重放器". */
    public static String norm(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        String lower = s.toLowerCase(Locale.ROOT);
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (Character.isLetterOrDigit(c)) b.append(c);
        }
        return b.toString();
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 0x7f) return false;
        return true;
    }

    private static Set<String> aliasCandidates(String q) {
        Set<String> out = new LinkedHashSet<>();
        out.add(q);
        for (String[][] groups : new String[][][]{TOOL_GROUPS, SUBTAB_GROUPS}) {
            for (String[] g : groups) {
                boolean hit = false;
                for (String m : g) {
                    String mn = norm(m);
                    if (mn.isEmpty()) continue;
                    if (q.equals(mn) || q.contains(mn) || (q.length() >= 2 && mn.contains(q))) { hit = true; break; }
                }
                if (hit) for (String m : g) out.add(norm(m));
            }
        }
        return out;
    }

    private static boolean isKnownToolTitle(String title) {
        String tn = norm(title);
        if (tn.isEmpty()) return false;
        for (String[] g : TOOL_GROUPS) {
            for (String m : g) {
                String mn = norm(m);
                if (mn.length() >= 2 && tn.contains(mn)) return true;
            }
        }
        return false;
    }

    public static int matchTabIndex(JTabbedPane tp, String query) {
        if (tp == null || query == null) return -1;
        int n = tp.getTabCount();
        String q = norm(query);
        if (q.isEmpty()) return -1;
        for (int i = 0; i < n; i++) if (norm(tp.getTitleAt(i)).equals(q)) return i;
        Set<String> cands = aliasCandidates(q);
        for (int i = 0; i < n; i++) if (cands.contains(norm(tp.getTitleAt(i)))) return i;
        for (int i = 0; i < n; i++) {
            String tn = norm(tp.getTitleAt(i));
            for (String c : cands) {
                if (c.length() >= 3 && tn.contains(c)) return i;
                if (tn.length() >= 2 && !isAscii(tn) && c.contains(tn)) return i;
                if (tn.length() >= 3 && c.contains(tn)) return i;
            }
        }
        return -1;
    }

    public static List<String> titles(JTabbedPane tp) {
        List<String> t = new ArrayList<>();
        if (tp != null) for (int i = 0; i < tp.getTabCount(); i++) t.add(tp.getTitleAt(i));
        return t;
    }

    // ------------------------------------------------------------------ component walking

    public static List<Component> allComponents(Component root) {
        List<Component> out = new ArrayList<>();
        if (root == null) return out;
        ArrayDeque<Component> q = new ArrayDeque<>();
        q.add(root);
        int guard = 0;
        while (!q.isEmpty() && guard++ < 200000) {
            Component c = q.poll();
            out.add(c);
            if (c instanceof Container) {
                for (Component k : ((Container) c).getComponents()) if (k != null) q.add(k);
            }
        }
        return out;
    }

    public static <T extends Component> List<T> find(Component root, Class<T> type) {
        List<T> out = new ArrayList<>();
        for (Component c : allComponents(root)) if (type.isInstance(c)) out.add(type.cast(c));
        return out;
    }

    private static boolean hasAncestorOfType(Component c, Class<?> type, Component stopAt) {
        for (Component p = c.getParent(); p != null && p != stopAt; p = p.getParent()) {
            if (type.isInstance(p)) return true;
        }
        return false;
    }

    private Frame frameOnEdt() {
        return api.userInterface().swingUtils().suiteFrame();
    }

    private static Component rootOf(Frame f) {
        if (f instanceof RootPaneContainer) return ((RootPaneContainer) f).getRootPane();
        return f;
    }

    /** Locates Burp's main (top level) tool JTabbedPane. Must be called on the EDT. */
    private JTabbedPane locateMainTabsOnEdt() {
        Frame f = frameOnEdt();
        if (f == null) return null;
        Component root = rootOf(f);
        List<JTabbedPane> panes = find(root, JTabbedPane.class);
        if (panes.isEmpty()) return null;
        JTabbedPane bestTool = null;
        long bestToolArea = -1;
        JTabbedPane bestAny = null;
        long bestAnyArea = -1;
        for (JTabbedPane tp : panes) {
            if (hasAncestorOfType(tp, JTabbedPane.class, root)) continue; // nested inside another tab pane
            long area = (long) Math.max(1, tp.getWidth()) * Math.max(1, tp.getHeight());
            int known = 0;
            for (int i = 0; i < tp.getTabCount(); i++) if (isKnownToolTitle(tp.getTitleAt(i))) known++;
            if (tp.getTabCount() > 0 && known >= 2 && area > bestToolArea) { bestTool = tp; bestToolArea = area; }
            if (tp.getTabCount() > 0 && area > bestAnyArea) { bestAny = tp; bestAnyArea = area; }
        }
        if (bestTool != null) return bestTool;
        // Fallback: the largest top-level tabbed pane covering most of the frame.
        if (bestAny != null) {
            long rootArea = (long) Math.max(1, root.getWidth()) * Math.max(1, root.getHeight());
            if (bestAnyArea >= rootArea / 2) return bestAny;
        }
        return null;
    }

    /** Locates the Proxy tool's sub-tab strip (Intercept / HTTP history / ...). Must be on EDT. */
    private JTabbedPane locateProxyTabsOnEdt() {
        JTabbedPane main = locateMainTabsOnEdt();
        if (main == null) return null;
        int idx = matchTabIndex(main, "proxy");
        if (idx < 0) return null;
        Component panel = main.getComponentAt(idx);
        if (panel == null) return null;
        if (panel instanceof JTabbedPane) return (JTabbedPane) panel;
        long panelArea = (long) Math.max(1, panel.getWidth()) * Math.max(1, panel.getHeight());
        JTabbedPane best = null;
        long bestArea = -1;
        for (JTabbedPane tp : find(panel, JTabbedPane.class)) {
            if (hasAncestorOfType(tp, JTabbedPane.class, panel)) continue;
            long area = (long) Math.max(1, tp.getWidth()) * Math.max(1, tp.getHeight());
            if (panelArea > 1 && area < panelArea / 2) continue;
            if (area > bestArea) { best = tp; bestArea = area; }
        }
        return best;
    }

    public String selectProxySubTab(String query) throws Exception {
        String sel = edt(() -> {
            JTabbedPane pt = locateProxyTabsOnEdt();
            if (pt == null) throw new IllegalStateException("Proxy sub-tab pane not found");
            int idx = matchTabIndex(pt, query);
            if (idx < 0) throw new IllegalArgumentException("Unknown Proxy sub-tab '" + query + "'. Available: " + titles(pt));
            if (pt.getSelectedIndex() != idx) pt.setSelectedIndex(idx);
            return pt.getTitleAt(pt.getSelectedIndex());
        });
        Thread.sleep(260);
        return sel;
    }

    /** Visible JTable with the largest area inside the currently selected Proxy sub-tab. Must be on EDT. */
    private JTable visibleHistoryTableOnEdt() {
        JTabbedPane pt = locateProxyTabsOnEdt();
        if (pt == null) return null;
        Component tab = pt.getComponentAt(pt.getSelectedIndex());
        if (tab == null) return null;
        JTable best = null;
        long bestArea = -1;
        for (JTable t : find(tab, JTable.class)) {
            if (!t.isShowing() || t.getRowCount() <= 0) continue;
            long area = (long) Math.max(1, t.getWidth()) * Math.max(1, t.getHeight());
            if (area > bestArea) { best = t; bestArea = area; }
        }
        return best;
    }

    public List<String> proxyTabTitles() throws Exception {
        return edt(() -> titles(locateProxyTabsOnEdt()));
    }

    /** Debug: dump columns + first rows of the visible HTTP history table. */
    public Map<String, Object> historyTableDump(int maxRows) throws Exception {
        return edt(() -> {
            Map<String, Object> out = new LinkedHashMap<>();
            JTable t = visibleHistoryTableOnEdt();
            if (t == null) { out.put("ok", false); out.put("error", "No visible HTTP history table with rows (is the Proxy > HTTP history sub-tab selected?)"); return out; }
            out.put("ok", true);
            List<String> cols = new ArrayList<>();
            for (int c = 0; c < t.getColumnCount(); c++) cols.add(t.getColumnName(c));
            out.put("columns", cols);
            out.put("row_count", t.getRowCount());
            List<List<String>> rows = new ArrayList<>();
            int lim = Math.min(t.getRowCount(), Math.max(0, maxRows));
            for (int r = 0; r < lim; r++) {
                List<String> row = new ArrayList<>();
                for (int c = 0; c < t.getColumnCount(); c++) {
                    Object v = t.getValueAt(r, c);
                    row.add(v == null ? "" : String.valueOf(v));
                }
                rows.add(row);
            }
            out.put("rows", rows);
            return out;
        });
    }

    /** Selects the HTTP history row that matches the given API history item. Returns row info. */
    public Map<String, Object> selectHistoryRow(String url, String method) throws Exception {
        return edt(() -> {
            Map<String, Object> out = new LinkedHashMap<>();
            JTable t = visibleHistoryTableOnEdt();
            if (t == null) { out.put("ok", false); out.put("error", "No visible HTTP history table with rows"); return out; }
            int nCols = t.getColumnCount(), nRows = t.getRowCount();
            List<String> cols = new ArrayList<>();
            for (int c = 0; c < nCols; c++) cols.add(t.getColumnName(c).toLowerCase(Locale.ROOT));
            String pathAndQuery = url;
            try {
                java.net.URI u = java.net.URI.create(url);
                pathAndQuery = (u.getRawPath() == null ? "/" : u.getRawPath()) + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
            } catch (Exception ignored) {}
            int found = -1;
            for (int r = nRows - 1; r >= 0 && found < 0; r--) {
                boolean urlHit = false, methodOk = method == null;
                for (int c = 0; c < nCols; c++) {
                    Object v = t.getValueAt(r, c);
                    if (v == null) continue;
                    String sv = String.valueOf(v);
                    String col = c < cols.size() ? cols.get(c) : "";
                    if (col.contains("method") || col.contains("方法")) {
                        if (sv.trim().equalsIgnoreCase(method)) methodOk = true;
                        continue;
                    }
                    if (sv.contains(pathAndQuery) && pathAndQuery.length() > 1) urlHit = true;
                }
                if (urlHit && methodOk) found = r;
            }
            if (found < 0) {
                out.put("ok", false);
                out.put("error", "No visible row in HTTP history matches this item (it may be hidden by Burp's HTTP history view filter, or not yet shown)");
                out.put("row_count", nRows);
                out.put("columns", cols);
                return out;
            }
            t.setRowSelectionInterval(found, found);
            Rectangle cr = t.getCellRect(found, 0, true);
            t.scrollRectToVisible(cr);
            // Burp's history viewer reacts to real mouse clicks on the row; replay one on the row.
            cr = t.getCellRect(found, 0, true);
            int mx = Math.max(2, Math.min(t.getWidth() - 2, cr.x + Math.min(30, Math.max(4, cr.width / 4))));
            int my = Math.max(2, Math.min(t.getHeight() - 2, cr.y + cr.height / 2));
            long now = System.currentTimeMillis();
            int mask = java.awt.event.InputEvent.BUTTON1_DOWN_MASK;
            t.dispatchEvent(new java.awt.event.MouseEvent(t, java.awt.event.MouseEvent.MOUSE_PRESSED, now, mask, mx, my, 1, false, java.awt.event.MouseEvent.BUTTON1));
            t.dispatchEvent(new java.awt.event.MouseEvent(t, java.awt.event.MouseEvent.MOUSE_RELEASED, now + 25, 0, mx, my, 1, false, java.awt.event.MouseEvent.BUTTON1));
            t.dispatchEvent(new java.awt.event.MouseEvent(t, java.awt.event.MouseEvent.MOUSE_CLICKED, now + 35, 0, mx, my, 1, false, java.awt.event.MouseEvent.BUTTON1));
            out.put("ok", true);
            out.put("row", found);
            out.put("row_count", nRows);
            out.put("clicked_x", mx);
            out.put("clicked_y", my);
            return out;
        });
    }

    /** Locates the Repeater tool's inner tab strip (one tab per Repeater tab). Must be on EDT. */
    private JTabbedPane locateRepeaterTabsOnEdt() {
        JTabbedPane main = locateMainTabsOnEdt();
        if (main == null) return null;
        int ridx = matchTabIndex(main, "repeater");
        if (ridx < 0) return null;
        Component panel = main.getComponentAt(ridx);
        if (panel == null) return null;
        if (panel instanceof JTabbedPane) return (JTabbedPane) panel;
        List<JTabbedPane> inner = find(panel, JTabbedPane.class);
        JTabbedPane best = null;
        long bestArea = -1;
        long panelArea = (long) Math.max(1, panel.getWidth()) * Math.max(1, panel.getHeight());
        for (JTabbedPane tp : inner) {
            if (hasAncestorOfType(tp, JTabbedPane.class, panel)) continue;
            long area = (long) Math.max(1, tp.getWidth()) * Math.max(1, tp.getHeight());
            // the Repeater tab strip spans (nearly) the whole Repeater panel
            if (panelArea > 1 && area < panelArea / 2) continue;
            if (area > bestArea) { best = tp; bestArea = area; }
        }
        return best;
    }

    private Component repeaterPanelOnEdt() {
        JTabbedPane main = locateMainTabsOnEdt();
        if (main == null) return null;
        int ridx = matchTabIndex(main, "repeater");
        return ridx >= 0 ? main.getComponentAt(ridx) : null;
    }

    // ------------------------------------------------------------------ public operations

    public Map<String, Object> frameInfo() throws Exception {
        return edt(() -> {
            Frame f = frameOnEdt();
            Map<String, Object> m = new LinkedHashMap<>();
            if (f == null) { m.put("available", false); return m; }
            m.put("available", true);
            m.put("title", f.getTitle());
            m.put("class", f.getClass().getName());
            m.put("x", f.getX()); m.put("y", f.getY());
            m.put("width", f.getWidth()); m.put("height", f.getHeight());
            m.put("visible", f.isVisible());
            m.put("showing", f.isShowing());
            m.put("iconified", (f.getExtendedState() & Frame.ICONIFIED) != 0);
            m.put("active", f.isActive());
            Component root = rootOf(f);
            m.put("content_width", root.getWidth());
            m.put("content_height", root.getHeight());
            return m;
        });
    }

    public Map<String, Object> toolTabsInfo() throws Exception {
        return edt(() -> {
            JTabbedPane tp = locateMainTabsOnEdt();
            Map<String, Object> out = new LinkedHashMap<>();
            if (tp == null) {
                out.put("ok", false);
                out.put("error", "Could not locate Burp main tool tab pane (JTabbedPane)");
                return out;
            }
            out.put("ok", true);
            out.put("titles", titles(tp));
            out.put("selected", tp.getSelectedIndex());
            out.put("selected_title", tp.getSelectedIndex() >= 0 ? tp.getTitleAt(tp.getSelectedIndex()) : null);
            return out;
        });
    }

    public String currentTool() throws Exception {
        return edt(() -> {
            JTabbedPane tp = locateMainTabsOnEdt();
            if (tp == null || tp.getSelectedIndex() < 0) return null;
            return tp.getTitleAt(tp.getSelectedIndex());
        });
    }

    public String selectTool(String query) throws Exception {
        String sel = edt(() -> {
            JTabbedPane tp = locateMainTabsOnEdt();
            if (tp == null) throw new IllegalStateException("Could not locate Burp main tool tab pane");
            int idx = matchTabIndex(tp, query);
            if (idx < 0) throw new IllegalArgumentException("Unknown tool tab '" + query + "'. Available: " + titles(tp));
            if (tp.getSelectedIndex() != idx) tp.setSelectedIndex(idx);
            return tp.getTitleAt(tp.getSelectedIndex());
        });
        Thread.sleep(220); // allow Burp to install / lay out the selected tool panel
        return sel;
    }

    public Map<String, Object> repeaterTabsInfo() throws Exception {
        return edt(() -> {
            Map<String, Object> out = new LinkedHashMap<>();
            JTabbedPane rtp = locateRepeaterTabsOnEdt();
            if (rtp == null) {
                out.put("ok", false);
                out.put("titles", new ArrayList<String>());
                out.put("error", "Could not locate the Repeater tab strip (not a JTabbedPane)");
                return out;
            }
            out.put("ok", true);
            out.put("titles", titles(rtp));
            out.put("selected", rtp.getSelectedIndex());
            out.put("selected_title", rtp.getSelectedIndex() >= 0 ? rtp.getTitleAt(rtp.getSelectedIndex()) : null);
            return out;
        });
    }

    private static int matchRepeaterTabIndex(JTabbedPane rtp, String name) {
        if (rtp == null || name == null) return -1;
        String q = name.trim();
        if (q.isEmpty()) return -1;
        int n = rtp.getTabCount();
        for (int i = n - 1; i >= 0; i--) if (rtp.getTitleAt(i).equals(q)) return i;
        for (int i = n - 1; i >= 0; i--) if (rtp.getTitleAt(i).equalsIgnoreCase(q)) return i;
        for (int i = n - 1; i >= 0; i--) if (rtp.getTitleAt(i).startsWith(q)) return i;
        for (int i = n - 1; i >= 0; i--) if (rtp.getTitleAt(i).contains(q)) return i;
        return -1;
    }

    public String selectRepeaterTab(String name) throws Exception {
        String res = edt(() -> {
            JTabbedPane rtp = locateRepeaterTabsOnEdt();
            if (rtp == null) throw new IllegalStateException("Could not locate the Repeater tab strip");
            int idx = matchRepeaterTabIndex(rtp, name);
            if (idx < 0) throw new IllegalArgumentException("Repeater tab '" + name + "' not found. Open tabs: " + titles(rtp));
            rtp.setSelectedIndex(idx);
            return rtp.getTitleAt(rtp.getSelectedIndex());
        });
        Thread.sleep(160);
        return res;
    }

    /** Removes an existing Repeater tab with exactly this title (used to replace a tab). */
    public boolean closeRepeaterTabExact(String name) throws Exception {
        boolean closed = edt(() -> {
            JTabbedPane rtp = locateRepeaterTabsOnEdt();
            if (rtp == null) return false;
            for (int i = rtp.getTabCount() - 1; i >= 0; i--) {
                if (rtp.getTitleAt(i).equals(name)) { rtp.removeTabAt(i); return true; }
            }
            return false;
        });
        if (closed) Thread.sleep(120);
        return closed;
    }

    /**
     * Finds the "Send" button of the currently visible Repeater tab and clicks it (on the EDT).
     * Handles both real AbstractButtons and Burp's flat custom buttons (a JPanel + JLabel with
     * mouse listeners). Returns a description of what was clicked.
     */
    public String clickRepeaterSend() throws Exception {
        return edt(() -> {
            Component panel = repeaterPanelOnEdt();
            if (panel == null) throw new IllegalStateException("Repeater panel not found");
            // 1) A real AbstractButton labelled Send / 发送
            AbstractButton btn = findSendButtonOnEdt(panel);
            if (btn != null) {
                btn.doClick(0);
                return "button:" + btn.getText();
            }
            // 2) Custom-drawn button: visible JLabel whose text is exactly Send / 发送
            Component label = findSendLabelOnEdt(panel);
            if (label != null) {
                Component target = label;
                for (Component c = label; c != null && c != panel; c = c.getParent()) {
                    if (c instanceof AbstractButton) { target = c; break; }
                    if (c.getMouseListeners().length > 0 || c.getMouseMotionListeners().length > 0) { target = c; break; }
                }
                if (!target.isEnabled()) {
                    throw new IllegalStateException("Send control is currently disabled");
                }
                clickComponentOnEdt(target);
                return "custom:" + target.getClass().getName() + ":" + labelText(label);
            }
            throw new IllegalStateException("Send button not found in the visible Repeater panel. Visible controls: " + describeControlsOnEdt(panel));
        });
    }

    private static AbstractButton findSendButtonOnEdt(Component scope) {
        List<AbstractButton> buttons = find(scope, AbstractButton.class);
        // pass 1: exact label match
        for (AbstractButton b : buttons) {
            if (!b.isShowing() || !b.isEnabled()) continue;
            if (isSendText(norm(b.getText()))) return b;
        }
        // pass 2: action command / tooltip
        for (AbstractButton b : buttons) {
            if (!b.isShowing() || !b.isEnabled()) continue;
            String cmd = norm(b.getActionCommand());
            String tip = norm(b.getToolTipText());
            if (cmd.equals("send") || cmd.equals("发送")) return b;
            if ((tip.contains("send") && !tip.contains("group") && !tip.contains("sequence")) || (tip.contains("发送") && !tip.contains("组") && !tip.contains("序列"))) return b;
        }
        return null;
    }

    private static boolean isSendText(String t) {
        if (t == null || t.isEmpty()) return false;
        if (t.contains("group") || t.contains("sequence") || t.contains("组") || t.contains("序列") || t.contains("全部") || t.contains("all")) return false;
        return t.equals("send") || t.equals("发送") || t.equals("sendrequest") || t.equals("发送请求")
                || (t.startsWith("send") && t.length() <= 8) || (t.startsWith("发送") && t.length() <= 6);
    }

    private static String labelText(Component c) {
        if (c instanceof JLabel) return ((JLabel) c).getText();
        if (c instanceof AbstractButton) return ((AbstractButton) c).getText();
        if (c instanceof JTextComponent) return ((JTextComponent) c).getText();
        return "";
    }

    /** Finds a visible JLabel-ish component under scope whose label is Send / 发送. */
    private static Component findSendLabelOnEdt(Component scope) {
        for (Component c : allComponents(scope)) {
            if (!c.isShowing() || !c.isVisible()) continue;
            if (!(c instanceof JLabel)) continue;
            if (isSendText(norm(((JLabel) c).getText()))) return c;
        }
        return null;
    }

    private static void clickComponentOnEdt(Component c) {
        int w = Math.max(1, c.getWidth()), h = Math.max(1, c.getHeight());
        int x = w / 2, y = h / 2;
        long now = System.currentTimeMillis();
        int mask = java.awt.event.InputEvent.BUTTON1_DOWN_MASK;
        java.awt.event.MouseEvent press = new java.awt.event.MouseEvent(c, java.awt.event.MouseEvent.MOUSE_PRESSED, now, mask, x, y, 1, false, java.awt.event.MouseEvent.BUTTON1);
        java.awt.event.MouseEvent release = new java.awt.event.MouseEvent(c, java.awt.event.MouseEvent.MOUSE_RELEASED, now + 30, 0, x, y, 1, false, java.awt.event.MouseEvent.BUTTON1);
        java.awt.event.MouseEvent click = new java.awt.event.MouseEvent(c, java.awt.event.MouseEvent.MOUSE_CLICKED, now + 45, 0, x, y, 1, false, java.awt.event.MouseEvent.BUTTON1);
        c.dispatchEvent(press);
        c.dispatchEvent(release);
        c.dispatchEvent(click);
    }

    private static String describeControlsOnEdt(Component scope) {
        StringBuilder sb = new StringBuilder();
        for (Component c : allComponents(scope)) {
            if (!c.isShowing()) continue;
            String text = null;
            if (c instanceof AbstractButton) text = ((AbstractButton) c).getText();
            else if (c instanceof JLabel) text = ((JLabel) c).getText();
            if (text == null || text.trim().isEmpty()) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append('"').append(text.trim()).append("\"(").append(c.getClass().getSimpleName()).append(')');
            if (sb.length() > 700) { sb.append(" …"); break; }
        }
        return sb.toString();
    }

    /**
     * Clicks a visible control matched by tab title / button text / tooltip / label text.
     * Priority: showing JTabbedPane tab title == query, then AbstractButton (text or tooltip contains),
     * then JLabel (text == query, or tooltip contains tipQuery) with a clickable ancestor.
     */
    public String clickControl(String query, String tipQuery) throws Exception {
        String res = edt(() -> {
            Frame f = frameOnEdt();
            if (f == null) throw new IllegalStateException("Burp main frame not available");
            Component root = rootOf(f);
            String q = norm(query == null ? "" : query);
            String tq = norm(tipQuery == null ? "" : tipQuery);
            if (!q.isEmpty()) {
                for (JTabbedPane tp : find(root, JTabbedPane.class)) {
                    if (!tp.isShowing()) continue;
                    for (int i = 0; i < tp.getTabCount(); i++) {
                        if (norm(tp.getTitleAt(i)).equals(q)) {
                            tp.setSelectedIndex(i);
                            return "tab:" + tp.getTitleAt(i);
                        }
                    }
                }
            }
            for (AbstractButton b : find(root, AbstractButton.class)) {
                if (!b.isShowing() || !b.isEnabled()) continue;
                String tip = norm(b.getToolTipText());
                String text = norm(b.getText());
                if ((!tq.isEmpty() && tip.contains(tq)) || (!q.isEmpty() && (text.equals(q) || tip.contains(q)))) {
                    b.doClick(0);
                    return "button:" + b.getText() + " tip=" + b.getToolTipText();
                }
            }
            if (!q.isEmpty() || !tq.isEmpty()) {
                for (Component c : allComponents(root)) {
                    if (!c.isShowing() || !c.isVisible() || !(c instanceof JLabel)) continue;
                    String text = norm(((JLabel) c).getText());
                    String tip = norm(((JLabel) c).getToolTipText());
                    if ((!q.isEmpty() && text.equals(q)) || (!tq.isEmpty() && tip.contains(tq))) {
                        Component target = c;
                        for (Component a = c; a != null && a != root; a = a.getParent()) {
                            if (a instanceof AbstractButton) { target = a; break; }
                            if (a.getMouseListeners().length > 0 || a.getMouseMotionListeners().length > 0) { target = a; break; }
                        }
                        clickComponentOnEdt(target);
                        return "label:" + ((JLabel) c).getText() + " target=" + target.getClass().getName();
                    }
                }
            }
            throw new IllegalArgumentException("No visible control matched query='" + query + "' tip='" + tipQuery + "'");
        });
        Thread.sleep(250);
        return res;
    }

    /** Returns the text of the visible HTTP response editor inside scope, or null if none yet. */
    public String currentRepeaterResponseText() throws Exception {
        return edt(() -> findResponseTextOnEdt(repeaterPanelOnEdt()));
    }

    private static String findResponseTextOnEdt(Component scope) {
        if (scope == null) return null;
        String best = null;
        for (JTextComponent tc : find(scope, JTextComponent.class)) {
            if (!tc.isShowing()) continue;
            String t;
            try { t = tc.getText(); } catch (Exception e) { continue; }
            if (t == null) continue;
            String tt = t.trim();
            if (tt.startsWith("HTTP/") && tt.length() > 8) {
                if (best == null || t.length() > best.length()) best = t;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ Repeater editor scrolling

    private static final class EditorRef {
        JTextArea ta;
        JViewport vp;
    }

    private static JTextArea pickRepeaterEditorOnEdt(Component panel, String pane) {
        List<JTextArea> cands = new ArrayList<>();
        for (JTextArea ta : find(panel, JTextArea.class)) {
            if (!ta.isShowing()) continue;
            if (ta.getWidth() < 150 || ta.getHeight() < 100) continue;
            if ((long) ta.getWidth() * ta.getHeight() < 20000) continue;
            JScrollPane sp = (JScrollPane) SwingUtilities.getAncestorOfClass(JScrollPane.class, ta);
            if (sp == null || sp.getViewport() == null) continue;
            cands.add(ta);
        }
        if (cands.isEmpty()) {
            throw new IllegalStateException("未找到可见的 Repeater 文本编辑器（请确认 Repeater 标签页已打开，且处于 美化/Raw 文本视图）");
        }
        JTextArea req = null, resp = null;
        for (JTextArea ta : cands) {
            long area = (long) ta.getWidth() * ta.getHeight();
            if (ta.isEditable()) {
                if (req == null || area > (long) req.getWidth() * req.getHeight()) req = ta;
            } else {
                if (resp == null || area > (long) resp.getWidth() * resp.getHeight()) resp = ta;
            }
        }
        JTextArea chosen = "request".equals(pane) ? req : resp;
        if (chosen == null && cands.size() >= 2) {
            // fallback by geometry: left/top = request, right/bottom = response
            List<JTextArea> sorted = new ArrayList<>(cands);
            Point p0 = SwingUtilities.convertPoint(sorted.get(0), 0, 0, panel);
            Point p1 = SwingUtilities.convertPoint(sorted.get(1), 0, 0, panel);
            boolean horizontal = Math.abs(p0.x - p1.x) >= Math.abs(p0.y - p1.y);
            sorted.sort((a, b) -> {
                Point pa = SwingUtilities.convertPoint(a, 0, 0, panel);
                Point pb = SwingUtilities.convertPoint(b, 0, 0, panel);
                return horizontal ? Integer.compare(pa.x, pb.x) : Integer.compare(pa.y, pb.y);
            });
            chosen = "request".equals(pane) ? sorted.get(0) : sorted.get(sorted.size() - 1);
        }
        if (chosen == null) {
            throw new IllegalStateException("未找到可见的 " + pane + " 文本编辑器（可见编辑器数量: " + cands.size() + "）");
        }
        return chosen;
    }

    private static Rectangle2D safeModelToView(JTextArea ta, int off) {
        try {
            return ta.modelToView2D(off);
        } catch (Exception e) {
            return null;
        }
    }

    private static int lineTopY(JTextArea ta, int lineIdx) {
        try {
            Rectangle2D r = ta.modelToView2D(ta.getLineStartOffset(lineIdx));
            if (r != null) return (int) Math.round(r.getY());
        } catch (Exception ignored) {}
        return 0;
    }

    private static int lineOfViewportTop(JTextArea ta, JViewport vp) {
        try {
            Point p = vp.getViewPosition();
            int len = ta.getDocument().getLength();
            int off = ta.viewToModel2D(new Point(1, p.y + 1));
            off = Math.max(0, Math.min(len, off));
            return ta.getLineOfOffset(off) + 1;
        } catch (Exception e) {
            return -1;
        }
    }

    private static int lineOfViewportBottom(JTextArea ta, JViewport vp) {
        try {
            Point p = vp.getViewPosition();
            int len = ta.getDocument().getLength();
            int y = Math.max(0, p.y + vp.getExtentSize().height - 2);
            int off = ta.viewToModel2D(new Point(1, y));
            off = Math.max(0, Math.min(len, off));
            return ta.getLineOfOffset(off) + 1;
        } catch (Exception e) {
            return -1;
        }
    }

    private static List<int[]> findMatches(String text, String query, boolean regex, boolean caseSensitive) {
        List<int[]> out = new ArrayList<>();
        if (query == null || query.isEmpty()) return out;
        if (regex) {
            try {
                int flags = caseSensitive ? 0 : java.util.regex.Pattern.CASE_INSENSITIVE;
                java.util.regex.Matcher m = java.util.regex.Pattern.compile(query, flags).matcher(text);
                while (m.find() && out.size() < 50000) {
                    int len = m.end() - m.start();
                    if (len <= 0) continue;
                    out.add(new int[]{m.start(), len});
                }
            } catch (java.util.regex.PatternSyntaxException e) {
                throw new IllegalArgumentException("regex 不合法: " + e.getDescription());
            }
        } else {
            String hay = caseSensitive ? text : text.toLowerCase(Locale.ROOT);
            String needle = caseSensitive ? query : query.toLowerCase(Locale.ROOT);
            int from = 0;
            while (out.size() < 50000) {
                int idx = hay.indexOf(needle, from);
                if (idx < 0) break;
                out.add(new int[]{idx, needle.length()});
                from = idx + Math.max(1, needle.length());
            }
        }
        return out;
    }

    private static String lineSnippet(String text, int lineStart, int lineEnd, int fallbackOff) {
        int a = Math.max(0, Math.min(lineStart, text.length()));
        int b = Math.max(a, Math.min(lineEnd, text.length()));
        String sn = text.substring(a, b).trim();
        if (sn.isEmpty()) {
            b = Math.max(a, Math.min(text.length(), fallbackOff + 80));
            sn = text.substring(a, b).trim();
        }
        if (sn.length() > 100) sn = sn.substring(0, 100) + "…";
        return sn;
    }

    /** Snippet centered on a match (for long lines this shows the context right around the hit). */
    private static String matchSnippet(String text, int off, int len) {
        int lineStart = text.lastIndexOf('\n', Math.max(0, off - 1)) + 1;
        int lineEnd = text.indexOf('\n', off);
        if (lineEnd < 0) lineEnd = text.length();
        int s = Math.max(lineStart, off - 30);
        int e = Math.min(lineEnd, off + len + 30);
        String out = text.substring(s, e).trim();
        if (s > lineStart) out = "…" + out;
        if (e < lineEnd) out = out + "…";
        if (out.length() > 120) out = out.substring(0, 120) + "…";
        return out;
    }

    /**
     * Scrolls the visible Repeater request/response text editor (pure in-process Swing state:
     * JViewport view position + caret/selection — no OS automation or permissions involved).
     */
    public Map<String, Object> scrollEditor(Map<String, Object> args) throws Exception {
        String pane = Json.str(args, "pane", "response").trim().toLowerCase(Locale.ROOT);
        if (!pane.equals("request") && !pane.equals("response")) {
            throw new IllegalArgumentException("pane 必须是 request 或 response");
        }
        selectTool("repeater");
        Map<String, Object> res = edt(() -> scrollEditorOnEdt(pane, args));
        Thread.sleep(120);
        return res;
    }

    private Map<String, Object> scrollEditorOnEdt(String pane, Map<String, Object> args) throws Exception {
        Component panel = repeaterPanelOnEdt();
        if (panel == null) throw new IllegalStateException("Repeater 面板不存在（请先打开 Repeater 标签页）");
        JTextArea ta = pickRepeaterEditorOnEdt(panel, pane);
        JScrollPane sp = (JScrollPane) SwingUtilities.getAncestorOfClass(JScrollPane.class, ta);
        JViewport vp = sp.getViewport();
        Dimension extent = vp.getExtentSize();
        Dimension view = vp.getViewSize();
        Dimension pref = ta.getPreferredSize();
        int viewW = Math.max(view.width, pref.width);
        int viewH = Math.max(view.height, pref.height);
        int maxX = Math.max(0, viewW - extent.width);
        int maxY = Math.max(0, viewH - extent.height);
        Point pos = vp.getViewPosition();
        int curX = Math.max(0, Math.min(pos.x, maxX));
        int curY = Math.max(0, Math.min(pos.y, maxY));
        String text = ta.getText();
        int totalLines;
        try { totalLines = ta.getLineCount(); } catch (Exception ex) { totalLines = 1; }

        String query = Json.str(args, "text", null);
        Object lineObj = args.get("line");
        Object offsetObj = args.get("offset");
        Object topLineObj = args.get("top_line");
        Object percentObj = args.get("percent");
        boolean hasDelta = args.get("delta_lines") != null || args.get("delta_pages") != null || args.get("delta_pixels") != null;

        int newX = curX, newY = curY;
        Map<String, Object> matchInfo = null;
        List<Object> matchesPreview = null;
        String action;

        if (query != null && !query.isEmpty()) {
            boolean regex = Json.bool(args, "regex", false);
            boolean cs = Json.bool(args, "case_sensitive", false);
            List<int[]> matches = findMatches(text, query, regex, cs);
            if (matches.isEmpty()) {
                throw new IllegalArgumentException("在当前 " + pane + " 编辑器中未找到匹配 \"" + query + "\"（共 " + totalLines + " 行 / " + text.length() + " 字符）；可改用 line/offset/top_line/percent 定位");
            }
            int occurrenceArg = (int) Json.num(args, "occurrence", 0);
            boolean next = Json.bool(args, "next", false);
            int chosen;
            boolean wrapped = false;
            if (occurrenceArg != 0) {
                chosen = occurrenceArg > 0 ? occurrenceArg - 1 : matches.size() + occurrenceArg;
                if (chosen < 0 || chosen >= matches.size()) {
                    throw new IllegalArgumentException("关键词 \"" + query + "\" 共 " + matches.size() + " 处匹配，occurrence=" + occurrenceArg + " 超出范围（1.." + matches.size() + "，或负数倒数）");
                }
            } else if (next) {
                Integer last = lastMatchOffset.get(ta);
                chosen = -1;
                if (last != null) {
                    for (int i = 0; i < matches.size(); i++) {
                        if (matches.get(i)[0] > last) { chosen = i; break; }
                    }
                    if (chosen < 0) { chosen = 0; wrapped = true; }
                } else {
                    int topOff = ta.viewToModel2D(new Point(1, curY + 1));
                    for (int i = 0; i < matches.size(); i++) {
                        if (matches.get(i)[0] >= topOff) { chosen = i; break; }
                    }
                    if (chosen < 0) chosen = 0;
                }
            } else {
                chosen = 0;
            }
            int[] m = matches.get(chosen);
            int off = m[0], len = m[1];
            lastMatchOffset.put(ta, off);
            boolean highlight = Json.bool(args, "highlight", false);
            ta.setCaretPosition(off);
            if (highlight) ta.select(off, off + len);

            Rectangle2D rs = safeModelToView(ta, off);
            Rectangle2D re = safeModelToView(ta, Math.min(text.length(), off + Math.max(1, len)));
            int lineIdx = ta.getLineOfOffset(off);
            int lineStart = ta.getLineStartOffset(lineIdx);
            String snippet = matchSnippet(text, off, len);
            String align = Json.str(args, "align", "center").toLowerCase(Locale.ROOT);
            int lineH = rs == null ? 18 : (int) Math.round(rs.getHeight());
            if (lineH <= 6) lineH = 18;
            int targetY = rs == null ? curY : (int) Math.round(rs.getY());
            if ("top".equals(align)) newY = targetY - lineH;
            else if ("bottom".equals(align)) newY = targetY - extent.height + lineH * 2;
            else newY = targetY - (extent.height - lineH) / 2;
            int matchW = (rs != null && re != null && Math.abs(re.getY() - rs.getY()) < 1) ? (int) Math.round(re.getX() - rs.getX()) : 0;
            int targetX = rs == null ? 0 : (int) Math.round(rs.getX());
            if ("center".equals(align)) newX = targetX - Math.max(0, (extent.width - Math.min(matchW, extent.width)) / 2) - 20;
            else newX = targetX - 30;

            matchInfo = Json.obj("query", query, "matches_total", matches.size(), "occurrence", chosen + 1,
                    "line", lineIdx + 1, "column", off - lineStart + 1, "offset", off, "length", len, "snippet", snippet,
                    "wrapped_to_first", wrapped, "highlighted", highlight);
            matchesPreview = new ArrayList<>();
            int lim = Math.min(matches.size(), 20);
            for (int i = 0; i < lim; i++) {
                int mo = matches.get(i)[0];
                int mline = ta.getLineOfOffset(mo);
                int ls = ta.getLineStartOffset(mline);
                String sn = matchSnippet(text, mo, matches.get(i)[1]);
                matchesPreview.add(Json.obj("occurrence", i + 1, "line", mline + 1, "column", mo - ls + 1, "snippet", sn));
            }
            action = "text";
        } else if (lineObj != null || offsetObj != null) {
            boolean byLine = lineObj != null;
            int off;
            if (byLine) {
                int line = (int) Json.num(args, "line", 1);
                if (line < 1 || line > totalLines) throw new IllegalArgumentException("line=" + line + " 超出范围（1.." + totalLines + "）");
                off = ta.getLineStartOffset(line - 1);
            } else {
                off = (int) Json.num(args, "offset", 0);
                if (off < 0 || off > text.length()) throw new IllegalArgumentException("offset=" + off + " 超出范围（0.." + text.length() + "）");
            }
            Rectangle2D rs = safeModelToView(ta, off);
            int lineIdx = ta.getLineOfOffset(off);
            int lineH = rs == null ? 18 : (int) Math.round(rs.getHeight());
            if (lineH <= 6) lineH = 18;
            String align = Json.str(args, "align", "center").toLowerCase(Locale.ROOT);
            int targetY = rs == null ? curY : (int) Math.round(rs.getY());
            if ("top".equals(align)) newY = targetY - lineH;
            else if ("bottom".equals(align)) newY = targetY - extent.height + lineH * 2;
            else newY = targetY - (extent.height - lineH) / 2;
            newX = 0;
            ta.setCaretPosition(off);
            if (Json.bool(args, "highlight", false) && byLine) {
                int ls = ta.getLineStartOffset(lineIdx);
                int le = ta.getLineEndOffset(lineIdx);
                if (le > ls && le <= text.length() && text.charAt(le - 1) == '\n') le--;
                ta.select(ls, le);
            }
            matchInfo = Json.obj("line", lineIdx + 1, "offset", off);
            action = byLine ? "line" : "offset";
        } else if (topLineObj != null) {
            int line = (int) Json.num(args, "top_line", 1);
            if (line < 1) line = 1;
            if (line > totalLines) line = totalLines;
            newY = lineTopY(ta, line - 1);
            action = "top_line";
        } else if (percentObj != null) {
            double pct = Math.max(0.0, Math.min(1.0, Json.dbl(args, "percent", 0)));
            newY = (int) Math.round(maxY * pct);
            action = "percent";
        } else if (hasDelta) {
            if (args.get("delta_lines") != null) {
                int dl = (int) Json.num(args, "delta_lines", 0);
                int len = text.length();
                int topOff = ta.viewToModel2D(new Point(1, curY + 1));
                topOff = Math.max(0, Math.min(len, topOff));
                int topIdx = ta.getLineOfOffset(topOff);
                int nt = Math.max(0, Math.min(totalLines - 1, topIdx + dl));
                newY = lineTopY(ta, nt);
            }
            if (args.get("delta_pages") != null) {
                double dp = Json.dbl(args, "delta_pages", 0);
                newY = newY + (int) Math.round(dp * extent.height);
            }
            if (args.get("delta_pixels") != null) {
                newY = newY + (int) Json.num(args, "delta_pixels", 0);
            }
            action = "delta";
        } else {
            throw new IllegalArgumentException("缺少滚动参数：可用 delta_lines / delta_pages / delta_pixels（相对滚动），top_line / percent（绝对位置），或 text / line / offset（定位到内容）");
        }

        newX = Math.max(0, Math.min(maxX, newX));
        newY = Math.max(0, Math.min(maxY, newY));
        vp.setViewPosition(new Point(newX, newY));
        ta.repaint();

        String first = text;
        int nl = first.indexOf('\n');
        if (nl >= 0) first = first.substring(0, nl);
        first = first.trim();
        if (first.length() > 60) first = first.substring(0, 60) + "…";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("pane", pane);
        out.put("action", action);
        out.put("editor_first_line", first);
        out.put("total_lines", totalLines);
        out.put("viewport_top_line", lineOfViewportTop(ta, vp));
        out.put("viewport_bottom_line", lineOfViewportBottom(ta, vp));
        out.put("scroll_y", newY);
        out.put("scroll_x", newX);
        out.put("max_scroll_y", maxY);
        if (matchInfo != null) out.put("match", matchInfo);
        if (matchesPreview != null) out.put("matches_preview", matchesPreview);
        return out;
    }

    // ------------------------------------------------------------------ capture

    public static final class Capture {
        public byte[] png;
        public int width, height;
        public int logicalWidth, logicalHeight;
        public double scale;
        public String label;
        public String frameTitle;
        public boolean iconified;
        public boolean frameShowing;
    }

    public Capture capture(String target, String tool, String repeaterTab, double scale, int maxWidth) throws Exception {
        if (tool != null && !tool.trim().isEmpty()) selectTool(tool);
        if (repeaterTab != null && !repeaterTab.trim().isEmpty()) selectRepeaterTab(repeaterTab);
        String tgt = target == null || target.trim().isEmpty() ? "window" : target.trim().toLowerCase(Locale.ROOT);
        return edt(() -> captureOnEdt(tgt, scale, maxWidth));
    }

    private Capture captureOnEdt(String target, double scale, int maxWidth) throws Exception {
        Frame f = frameOnEdt();
        if (f == null) throw new IllegalStateException("Burp main frame is not available");
        Component comp;
        String label;
        if ("tool".equals(target)) {
            JTabbedPane main = locateMainTabsOnEdt();
            if (main == null || main.getSelectedIndex() < 0) throw new IllegalStateException("No selected tool panel");
            comp = main.getComponentAt(main.getSelectedIndex());
            label = "tool:" + main.getTitleAt(main.getSelectedIndex());
        } else if ("repeater_tab".equals(target)) {
            JTabbedPane rtp = locateRepeaterTabsOnEdt();
            if (rtp != null && rtp.getSelectedIndex() >= 0) {
                comp = rtp.getComponentAt(rtp.getSelectedIndex());
                label = "repeater_tab:" + rtp.getTitleAt(rtp.getSelectedIndex());
            } else {
                comp = repeaterPanelOnEdt();
                label = "repeater_panel";
            }
            if (comp == null) throw new IllegalStateException("Repeater panel is not available");
        } else {
            comp = rootOf(f);
            label = "window";
        }

        int lw = comp.getWidth(), lh = comp.getHeight();
        if (lw <= 0 || lh <= 0) {
            // Component was never laid out (e.g. tool never opened). Try to validate the frame once.
            f.validate();
            lw = comp.getWidth(); lh = comp.getHeight();
        }
        if (lw <= 0 || lh <= 0) lw = f.getWidth();
        if (lw <= 0 || lh <= 0) throw new IllegalStateException("Target component has zero size (not laid out)");
        if (lh <= 0) lh = comp.getHeight();

        double eff = scale <= 0 ? 1.0 : Math.min(scale, 4.0);
        if (maxWidth > 0 && lw * eff > maxWidth) eff = (double) maxWidth / lw;
        if (eff < 0.1) eff = 0.1;
        int iw = Math.max(1, (int) Math.round(lw * eff));
        int ih = Math.max(1, (int) Math.round(lh * eff));

        BufferedImage img = new BufferedImage(iw, ih, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            Color bg = comp.getBackground();
            if (bg == null) bg = Color.WHITE;
            g.setColor(bg);
            g.fillRect(0, 0, iw, ih);
            g.scale(eff, eff);
            if (comp instanceof JComponent) {
                ((JComponent) comp).printAll(g); // bypasses double buffering; paints the real hierarchy
            } else {
                comp.printAll(g);
            }
        } finally {
            g.dispose();
        }

        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(32768, iw * ih / 4));
        if (!ImageIO.write(img, "png", bos)) throw new IllegalStateException("PNG encoder unavailable");
        Capture c = new Capture();
        c.png = bos.toByteArray();
        c.width = iw; c.height = ih;
        c.logicalWidth = lw; c.logicalHeight = lh;
        c.scale = eff;
        c.label = label;
        c.frameTitle = f.getTitle();
        c.frameShowing = f.isShowing();
        c.iconified = (f.getExtendedState() & Frame.ICONIFIED) != 0;
        return c;
    }

    // ------------------------------------------------------------------ debug tree dump

    public String tree(int maxDepth, int maxNodes, String filter, String scope) throws Exception {
        return edt(() -> treeOnEdt(maxDepth, maxNodes, filter, scope));
    }

    private String treeOnEdt(int maxDepth, int maxNodes, String filter, String scope) {
        Frame f = frameOnEdt();
        if (f == null) return "(no frame)";
        Component root = rootOf(f);
        if ("tool".equalsIgnoreCase(scope)) {
            JTabbedPane main = locateMainTabsOnEdt();
            if (main != null && main.getSelectedIndex() >= 0) root = main.getComponentAt(main.getSelectedIndex());
        } else if ("repeater".equalsIgnoreCase(scope)) {
            Component rp = repeaterPanelOnEdt();
            if (rp != null) root = rp;
        }
        if (maxDepth <= 0 || maxDepth > 40) maxDepth = 12;
        if (maxNodes <= 0 || maxNodes > 20000) maxNodes = 3000;
        String[] filters = null;
        if (filter != null && !filter.trim().isEmpty()) {
            List<String> toks = new ArrayList<>();
            for (String t : filter.split(",")) if (!t.trim().isEmpty()) toks.add(t.trim().toLowerCase(Locale.ROOT));
            filters = toks.toArray(new String[0]);
        }
        StringBuilder out = new StringBuilder();
        Deque<Object[]> stack = new ArrayDeque<>(); // {component, depth, path}
        stack.push(new Object[]{root, 0, "0"});
        int count = 0;
        while (!stack.isEmpty() && count < maxNodes && out.length() < 400000) {
            Object[] cur = stack.pop();
            Component c = (Component) cur[0];
            int depth = (Integer) cur[1];
            String path = (String) cur[2];
            count++;
            String line = describeComponentOnEdt(c);
            boolean visible = c.isVisible();
            if (filters == null) {
                if (visible || depth <= 2) {
                    for (int i = 0; i < depth; i++) out.append("  ");
                    out.append(line).append('\n');
                }
            } else {
                String low = line.toLowerCase(Locale.ROOT);
                boolean hit = false;
                for (String t : filters) if (low.contains(t)) { hit = true; break; }
                if (hit) out.append(path).append(' ').append(line).append('\n');
            }
            if (depth < maxDepth && c instanceof Container) {
                Component[] kids = ((Container) c).getComponents();
                for (int i = kids.length - 1; i >= 0; i--) {
                    if (kids[i] != null) stack.push(new Object[]{kids[i], depth + 1, path + "." + i});
                }
            }
        }
        if (count >= maxNodes) out.append("... (truncated at ").append(maxNodes).append(" nodes; use filter to narrow)\n");
        return out.toString();
    }

    private static String describeComponentOnEdt(Component c) {
        StringBuilder sb = new StringBuilder();
        String cls = c.getClass().getName();
        if (cls.startsWith("javax.") || cls.startsWith("java.") || cls.startsWith("com.formdev.")) {
            sb.append(c.getClass().getSimpleName());
        } else {
            sb.append(cls);
            Class<?> sc = c.getClass().getSuperclass();
            while (sc != null && !sc.getName().startsWith("java.") && !sc.getName().startsWith("javax.") && !sc.getName().startsWith("com.formdev.")) {
                sc = sc.getSuperclass();
            }
            if (sc != null) sb.append('<').append(sc.getSimpleName());
        }
        sb.append(" [").append(c.getX()).append(',').append(c.getY()).append(' ').append(c.getWidth()).append('x').append(c.getHeight()).append(']');
        if (!c.isVisible()) sb.append(" HIDDEN");
        if (c instanceof JTabbedPane) {
            JTabbedPane tp = (JTabbedPane) c;
            sb.append(" tabs=").append(titles(tp)).append(" sel=").append(tp.getSelectedIndex());
        }
        if (c instanceof JTable) {
            JTable t = (JTable) c;
            sb.append(" rows=").append(t.getRowCount()).append(" cols=[");
            for (int i = 0; i < t.getColumnCount() && i < 20; i++) { if (i > 0) sb.append('|'); sb.append(t.getColumnName(i)); }
            sb.append(']');
        }
        if (c instanceof AbstractButton) {
            AbstractButton b = (AbstractButton) c;
            sb.append(" text=\"").append(abbrev(b.getText(), 50)).append('"');
            String cmd = b.getActionCommand();
            if (cmd != null && !cmd.equals(b.getText())) sb.append(" cmd=\"").append(abbrev(cmd, 40)).append('"');
            if (!b.isEnabled()) sb.append(" DISABLED");
            if (b.getToolTipText() != null) sb.append(" tip=\"").append(abbrev(b.getToolTipText(), 40)).append('"');
        } else if (c instanceof JTextComponent) {
            String t = "";
            try { t = ((JTextComponent) c).getText(); } catch (Exception ignored) {}
            sb.append(" text=\"").append(abbrev(t, 70).replace("\n", "\\n").replace("\r", "")).append('"');
            if (!((JTextComponent) c).isEditable()) sb.append(" readonly");
        } else if (c instanceof JLabel) {
            sb.append(" text=\"").append(abbrev(((JLabel) c).getText(), 50)).append('"');
        } else if (c instanceof javax.swing.text.JTextComponent) {
            // unreachable, kept for clarity
        }
        return sb.toString();
    }

    private static String abbrev(String s, int max) {
        if (s == null) return "";
        s = s.replace("\r", "");
        if (s.length() <= max) return s;
        return s.substring(0, max) + "…";
    }

    // ------------------------------------------------------------------ windows

    public List<Map<String, Object>> windows() throws Exception {
        return edt(() -> {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Window w : Window.getWindows()) {
                if (w == null) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                String title = null;
                if (w instanceof Frame) title = ((Frame) w).getTitle();
                else if (w instanceof Dialog) title = ((Dialog) w).getTitle();
                m.put("title", title);
                m.put("class", w.getClass().getName());
                m.put("x", w.getX()); m.put("y", w.getY());
                m.put("width", w.getWidth()); m.put("height", w.getHeight());
                m.put("visible", w.isVisible());
                m.put("showing", w.isShowing());
                m.put("active", w.isActive());
                if (w instanceof Frame) m.put("iconified", (((Frame) w).getExtendedState() & Frame.ICONIFIED) != 0);
                m.put("main", w == frameOnEdt());
                out.add(m);
            }
            return out;
        });
    }

    public static String toBase64(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
    }
}
