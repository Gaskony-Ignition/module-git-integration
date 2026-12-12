// A Java agent loaded into the Designer under test (-javaagent) by designer.js. It only READS the
// Swing tree: which windows are open, where each button, table row, list item and tree row is on
// screen, and what they say. Every click and keystroke is real X input from xdotool at the place
// it reports, so the Designer handles it exactly as it would a person's. Nothing here calls the
// module or presses anything.
//
// Protocol: one tab-separated command line per connection on 127.0.0.1:<port> inside the
// container; one JSON reply, then close. Window and text arguments are Java regexes (find()).
package dprobe;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import javax.swing.*;
import javax.swing.border.Border;
import javax.swing.border.CompoundBorder;
import javax.swing.table.TableModel;
import javax.swing.text.JTextComponent;
import javax.swing.tree.TreePath;

public final class Probe {
    public static void premain(String args, Instrumentation inst) { start(args); }
    public static void agentmain(String args, Instrumentation inst) { start(args); }

    private static final List<String> SEEN = new ArrayList<>();
    private static final List<String> CLICKS = new ArrayList<>();

    private static void start(String args) {
        int port = args == null || args.isEmpty() ? 47999 : Integer.parseInt(args.trim());
        // A dialog that opens and closes between two polls (a fast clone's progress dialog) is
        // still recorded here, so a test can ask whether it was ever shown.
        Toolkit.getDefaultToolkit().addAWTEventListener(e -> {
            if (e.getID() == java.awt.event.WindowEvent.WINDOW_OPENED) {
                synchronized (SEEN) { SEEN.add(title((Window) e.getSource())); }
            }
        }, AWTEvent.WINDOW_EVENT_MASK);
        // Every mouse press the Designer receives and where it landed, so a test whose click had no
        // effect can tell a click that never arrived from one that arrived and did nothing.
        Toolkit.getDefaultToolkit().addAWTEventListener(e -> {
            if (e.getID() == java.awt.event.MouseEvent.MOUSE_PRESSED) {
                java.awt.event.MouseEvent m = (java.awt.event.MouseEvent) e;
                Component c = m.getComponent();
                Window w = c == null ? null : SwingUtilities.getWindowAncestor(c);
                String text = c instanceof AbstractButton ? ((AbstractButton) c).getText() : "";
                String tip = c instanceof JComponent ? ((JComponent) c).getToolTipText() : null;
                String entry = System.currentTimeMillis() + " " + (w == null ? "?" : title(w)) + " | "
                        + (c == null ? "?" : c.getClass().getSimpleName()) + " '" + text + "'"
                        + (tip == null ? "" : " tip='" + tip + "'") + " @" + m.getXOnScreen() + "," + m.getYOnScreen();
                synchronized (CLICKS) {
                    CLICKS.add(entry);
                    if (CLICKS.size() > 20) CLICKS.remove(0);
                }
            }
        }, AWTEvent.MOUSE_EVENT_MASK);
        Thread t = new Thread(() -> serve(port), "dprobe");
        t.setDaemon(true);
        t.start();
    }

    private static void serve(int port) {
        try (ServerSocket ss = new ServerSocket(port, 50, InetAddress.getLoopbackAddress())) {
            while (true) {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(30000);
                    BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                    String line = in.readLine();
                    String out;
                    try {
                        out = handle(line == null ? "" : line);
                    } catch (Throwable e) {
                        out = "{\"error\":" + q(e.toString()) + "}";
                    }
                    OutputStream os = s.getOutputStream();
                    os.write((out + "\n").getBytes(StandardCharsets.UTF_8));
                    os.flush();
                } catch (Exception ignored) {
                    // one bad connection never stops the probe
                }
            }
        } catch (IOException e) {
            System.err.println("dprobe: cannot listen on " + port + ": " + e);
        }
    }

    private static String handle(String line) throws Exception {
        String[] a = line.split("\t", -1);
        String cmd = a[0];
        if (cmd.equals("ping")) return "{\"ok\":true}";
        if (cmd.equals("pixels")) return pixels(a);
        if (cmd.equals("clicks")) {
            synchronized (CLICKS) {
                StringBuilder b = new StringBuilder("[");
                for (int i = 0; i < CLICKS.size(); i++) b.append(i == 0 ? "" : ",").append(q(CLICKS.get(i)));
                return b.append("]").toString();
            }
        }
        if (cmd.equals("seen")) {
            // titles of every window opened since the last "seen"; reading clears the list
            synchronized (SEEN) {
                StringBuilder b = new StringBuilder("[");
                for (int i = 0; i < SEEN.size(); i++) b.append(i == 0 ? "" : ",").append(q(SEEN.get(i)));
                SEEN.clear();
                return b.append("]").toString();
            }
        }
        return onEdt(() -> {
            switch (cmd) {
                case "windows": return windows();
                case "find": return find(arg(a, 1), arg(a, 2), arg(a, 3), arg(a, 4));
                case "tables": return tables(arg(a, 1));
                case "lists": return lists(arg(a, 1));
                case "combos": return combos(arg(a, 1));
                case "texts": return texts(arg(a, 1));
                case "trees": return trees(arg(a, 1));
                case "tabs": return tabs(arg(a, 1));
                default: return "{\"error\":\"unknown command " + cmd + "\"}";
            }
        });
    }

    private static String arg(String[] a, int i) { return i < a.length ? a[i] : ""; }

    /** Swing is read on the EDT; a modal dialog keeps the EDT pumping, so this still answers. */
    private static String onEdt(Callable<String> c) throws Exception {
        FutureTask<String> f = new FutureTask<>(c);
        SwingUtilities.invokeLater(f);
        return f.get(15, TimeUnit.SECONDS);
    }

    // ── windows ────────────────────────────────────────────────────────────────────────────
    private static String title(Window w) {
        if (w instanceof Frame) return ((Frame) w).getTitle();
        if (w instanceof Dialog) return ((Dialog) w).getTitle();
        return "";
    }

    private static List<Window> showing(String winRe) {
        Pattern p = Pattern.compile(winRe == null ? "" : winRe);
        List<Window> out = new ArrayList<>();
        for (Window w : Window.getWindows()) {
            // "class:<regex>" picks windows by class (JIDE's floating frames and popups have no title).
            String key = winRe != null && winRe.startsWith("class:") ? w.getClass().getName() : String.valueOf(title(w));
            if (winRe != null && winRe.startsWith("class:")) p = Pattern.compile(winRe.substring(6));
            if (w.isShowing() && p.matcher(key).find()) out.add(w);
        }
        return out;
    }

    private static String windows() {
        StringBuilder b = new StringBuilder("[");
        for (Window w : showing("")) {
            if (b.length() > 1) b.append(',');
            Rectangle r = w.getBounds();
            b.append("{\"title\":").append(q(title(w))).append(",\"cls\":").append(q(w.getClass().getName()))
                .append(",\"x\":").append(r.x).append(",\"y\":").append(r.y).append(",\"w\":").append(r.width)
                .append(",\"h\":").append(r.height).append(",\"focused\":").append(w.isFocused())
                .append(",\"modal\":").append(w instanceof Dialog && ((Dialog) w).isModal()).append('}');
        }
        return b.append(']').toString();
    }

    // ── components ─────────────────────────────────────────────────────────────────────────
    private static void walk(Component c, List<Component> out) {
        out.add(c);
        if (c instanceof JMenu) {
            for (Component m : ((JMenu) c).getMenuComponents()) walk(m, out);
        }
        if (c instanceof Container) {
            for (Component k : ((Container) c).getComponents()) walk(k, out);
        }
    }

    private static List<Component> all(String winRe) {
        List<Component> out = new ArrayList<>();
        for (Window w : showing(winRe)) walk(w, out);
        return out;
    }

    static String text(Component c) {
        try {
            if (c instanceof AbstractButton) return ((AbstractButton) c).getText();
            if (c instanceof JLabel) return ((JLabel) c).getText();
            if (c instanceof JTextComponent && !(c instanceof JPasswordField)) return ((JTextComponent) c).getText();
        } catch (Exception ignored) { }
        return null;
    }

    private static String kind(Component c) {
        Class<?> k = c.getClass();
        while (k.isAnonymousClass() || k.getSimpleName().isEmpty()) k = k.getSuperclass();
        return k.getSimpleName();
    }

    private static String classes(Component c) {
        StringBuilder b = new StringBuilder();
        for (Class<?> k = c.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            b.append(k.getSimpleName()).append(' ');
        }
        return b.toString();
    }

    private static String comp(Component c) {
        StringBuilder b = new StringBuilder("{");
        b.append("\"cls\":").append(q(kind(c)));
        b.append(",\"classes\":").append(q(classes(c)));
        String t = text(c);
        if (t != null) b.append(",\"text\":").append(q(t));
        if (c instanceof JComponent) {
            String tip = ((JComponent) c).getToolTipText();
            if (tip != null) b.append(",\"tip\":").append(q(tip));
        }
        if (c.getName() != null) b.append(",\"name\":").append(q(c.getName()));
        if (c.isShowing()) {
            Point p = c.getLocationOnScreen();
            b.append(",\"x\":").append(p.x).append(",\"y\":").append(p.y);
        }
        b.append(",\"w\":").append(c.getWidth()).append(",\"h\":").append(c.getHeight());
        b.append(",\"showing\":").append(c.isShowing()).append(",\"enabled\":").append(c.isEnabled());
        if (c instanceof AbstractButton) b.append(",\"selected\":").append(((AbstractButton) c).isSelected());
        if (c instanceof JComponent && c.isShowing()) {
            Rectangle v = ((JComponent) c).getVisibleRect();
            b.append(",\"visW\":").append(v.width).append(",\"visH\":").append(v.height);
        }
        Window w = SwingUtilities.getWindowAncestor(c);
        if (w != null) b.append(",\"window\":").append(q(title(w)));
        return b.append('}').toString();
    }

    private static String find(String winRe, String clsRe, String textRe, String tipRe) {
        Pattern cp = Pattern.compile(clsRe), tp = Pattern.compile(textRe), pp = Pattern.compile(tipRe);
        StringBuilder b = new StringBuilder("[");
        for (Component c : all(winRe)) {
            if (!c.isShowing()) continue;
            if (!clsRe.isEmpty() && !cp.matcher(classes(c)).find()) continue;
            if (!textRe.isEmpty()) {
                String t = text(c);
                if (t == null || !tp.matcher(t).find()) continue;
            }
            if (!tipRe.isEmpty()) {
                String tip = c instanceof JComponent ? ((JComponent) c).getToolTipText() : null;
                if (tip == null || !pp.matcher(tip).find()) continue;
            }
            if (b.length() > 1) b.append(',');
            b.append(comp(c));
        }
        return b.append(']').toString();
    }

    // ── tables, lists, combos, trees ───────────────────────────────────────────────────────
    private static String tables(String winRe) {
        StringBuilder b = new StringBuilder("[");
        for (Component c : all(winRe)) {
            if (!(c instanceof JTable) || !c.isShowing()) continue;
            JTable t = (JTable) c;
            if (b.length() > 1) b.append(',');
            Point o = t.getLocationOnScreen();
            Rectangle vis = t.getVisibleRect();
            b.append("{\"window\":").append(q(title(SwingUtilities.getWindowAncestor(t))))
                .append(",\"x\":").append(o.x).append(",\"y\":").append(o.y)
                .append(",\"visX\":").append(o.x + vis.x).append(",\"visY\":").append(o.y + vis.y)
                .append(",\"visW\":").append(vis.width).append(",\"visH\":").append(vis.height)
                .append(",\"columns\":[");
            for (int col = 0; col < t.getColumnCount(); col++) {
                if (col > 0) b.append(',');
                Rectangle r = t.getCellRect(0, col, true);
                b.append("{\"name\":").append(q(t.getColumnName(col))).append(",\"x\":").append(o.x + r.x)
                    .append(",\"w\":").append(r.width).append('}');
            }
            Component hdr = t.getTableHeader();
            if (hdr != null && hdr.isShowing()) {
                Point hp = hdr.getLocationOnScreen();
                b.append("],\"headerY\":").append(hp.y + hdr.getHeight() / 2).append(",\"rows\":[");
            } else {
                b.append("],\"rows\":[");
            }
            for (int row = 0; row < t.getRowCount(); row++) {
                if (row > 0) b.append(',');
                Rectangle r = t.getCellRect(row, 0, true);
                b.append("{\"y\":").append(o.y + r.y + r.height / 2).append(",\"selected\":")
                    .append(t.isRowSelected(row)).append(",\"cells\":[");
                for (int col = 0; col < t.getColumnCount(); col++) {
                    if (col > 0) b.append(',');
                    Object v = t.getValueAt(row, col);
                    b.append(v == null ? "null" : v instanceof Boolean ? v.toString() : q(v.toString()));
                }
                b.append("]}");
            }
            b.append("]}");
        }
        return b.append(']').toString();
    }

    private static String lists(String winRe) {
        StringBuilder b = new StringBuilder("[");
        for (Component c : all(winRe)) {
            if (!(c instanceof JList) || !c.isShowing()) continue;
            JList<?> l = (JList<?>) c;
            if (b.length() > 1) b.append(',');
            Point o = l.getLocationOnScreen();
            b.append("{\"x\":").append(o.x).append(",\"y\":").append(o.y).append(",\"w\":").append(l.getWidth())
                .append(",\"items\":[");
            ListModel<?> m = l.getModel();
            for (int i = 0; i < m.getSize(); i++) {
                if (i > 0) b.append(',');
                Rectangle r = l.getCellBounds(i, i);
                Object v = m.getElementAt(i);
                // The rendered label, which is what a person reads, as well as the value.
                String shown = String.valueOf(v);
                try {
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    Component rc = ((ListCellRenderer) l.getCellRenderer()).getListCellRendererComponent(l, v, i, false, false);
                    String t = text(rc);
                    if (t != null) shown = t;
                } catch (Exception ignored) { }
                b.append("{\"value\":").append(q(String.valueOf(v))).append(",\"text\":").append(q(shown))
                    .append(",\"x\":").append(o.x + r.x + Math.min(r.width / 2, 60)).append(",\"y\":")
                    .append(o.y + r.y + r.height / 2).append(",\"selected\":").append(l.isSelectedIndex(i)).append('}');
            }
            b.append("]}");
        }
        return b.append(']').toString();
    }

    private static String combos(String winRe) {
        StringBuilder b = new StringBuilder("[");
        for (Component c : all(winRe)) {
            if (!(c instanceof JComboBox) || !c.isShowing()) continue;
            JComboBox<?> cb = (JComboBox<?>) c;
            if (b.length() > 1) b.append(',');
            Point o = cb.getLocationOnScreen();
            b.append("{\"x\":").append(o.x).append(",\"y\":").append(o.y).append(",\"w\":").append(cb.getWidth())
                .append(",\"h\":").append(cb.getHeight()).append(",\"enabled\":").append(cb.isEnabled())
                .append(",\"selected\":").append(q(String.valueOf(cb.getSelectedItem()))).append(",\"items\":[");
            for (int i = 0; i < cb.getItemCount(); i++) {
                if (i > 0) b.append(',');
                b.append(q(String.valueOf(cb.getItemAt(i))));
            }
            b.append("]}");
        }
        return b.append(']').toString();
    }

    /** Every piece of text a window shows: labels, text areas, option-pane messages, table cells. */
    private static String texts(String winRe) {
        StringBuilder b = new StringBuilder("[");
        for (Component c : all(winRe)) {
            if (!c.isShowing()) continue;
            String t = text(c);
            if (c instanceof JOptionPane) {
                Object m = ((JOptionPane) c).getMessage();
                if (m instanceof String) t = (String) m;
            }
            if (t == null || t.isEmpty()) continue;
            if (b.length() > 1) b.append(',');
            b.append(q(t));
        }
        return b.append(']').toString();
    }

    /** The visible rows of every JTree, with the change dot its renderer paints (a DotBorder). */
    private static String trees(String winRe) {
        StringBuilder b = new StringBuilder("[");
        for (Component c : all(winRe)) {
            if (!(c instanceof JTree) || !c.isShowing()) continue;
            JTree t = (JTree) c;
            if (b.length() > 1) b.append(',');
            Point o = t.getLocationOnScreen();
            b.append("{\"x\":").append(o.x).append(",\"y\":").append(o.y).append(",\"renderer\":")
                .append(q(t.getCellRenderer().getClass().getName())).append(",\"rows\":[");
            for (int row = 0; row < t.getRowCount(); row++) {
                if (row > 0) b.append(',');
                TreePath tp = t.getPathForRow(row);
                Object node = tp.getLastPathComponent();
                Rectangle r = t.getRowBounds(row);
                Component rc = t.getCellRenderer().getTreeCellRendererComponent(t, node, false,
                    t.isExpanded(row), t.getModel().isLeaf(node), row, false);
                String shown = text(rc);
                b.append("{\"text\":").append(q(shown == null ? String.valueOf(node) : shown))
                    .append(",\"x\":").append(o.x + r.x + 12).append(",\"y\":").append(o.y + r.y + r.height / 2)
                    .append(",\"rx\":").append(o.x + r.x).append(",\"ry\":").append(o.y + r.y)
                    .append(",\"rw\":").append(r.width).append(",\"rh\":").append(r.height)
                    .append(",\"depth\":").append(tp.getPathCount()).append(",\"expanded\":").append(t.isExpanded(row));
                String path = resourcePath(node);
                if (path != null) b.append(",\"path\":").append(q(path));
                String dot = rc instanceof JComponent ? dot(((JComponent) rc).getBorder()) : null;
                if (dot != null) b.append(",\"dot\":").append(q(dot));
                b.append('}');
            }
            b.append("]}");
        }
        return b.append(']').toString();
    }

    /** Every tabbed pane's tabs (the Designer's docking tabs are JideTabbedPanes, a JTabbedPane). */
    private static String tabs(String winRe) {
        StringBuilder b = new StringBuilder("[");
        for (Component c : all(winRe)) {
            if (!(c instanceof JTabbedPane) || !c.isShowing()) continue;
            JTabbedPane t = (JTabbedPane) c;
            Point o = t.getLocationOnScreen();
            for (int i = 0; i < t.getTabCount(); i++) {
                Rectangle r = t.getBoundsAt(i);
                if (r == null) continue;
                if (b.length() > 1) b.append(',');
                b.append("{\"title\":").append(q(t.getTitleAt(i))).append(",\"x\":").append(o.x + r.x + r.width / 2)
                    .append(",\"y\":").append(o.y + r.y + r.height / 2).append(",\"selected\":")
                    .append(t.getSelectedIndex() == i).append('}');
            }
        }
        return b.append(']').toString();
    }

    private static String resourcePath(Object node) {
        try {
            Method m = node.getClass().getMethod("getResourcePath");
            Object p = m.invoke(node);
            return p == null ? null : p.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String dot(Border border) {
        for (Border bd = border; bd != null; ) {
            if (bd.getClass().getSimpleName().equals("DotBorder")) {
                try {
                    Field f = bd.getClass().getDeclaredField("colour");
                    f.setAccessible(true);
                    Color col = (Color) f.get(bd);
                    return String.format("#%02x%02x%02x", col.getRed(), col.getGreen(), col.getBlue());
                } catch (Exception e) {
                    return "?";
                }
            }
            if (bd instanceof CompoundBorder) {
                Border inside = ((CompoundBorder) bd).getInsideBorder();
                if (inside != null && inside.getClass().getSimpleName().equals("DotBorder")) {
                    bd = inside;
                    continue;
                }
                bd = ((CompoundBorder) bd).getOutsideBorder();
                continue;
            }
            return null;
        }
        return null;
    }

    /** pixels x y w h rrggbb tol: how many screen pixels in the box are within tol of the colour. */
    private static String pixels(String[] a) throws Exception {
        int x = Integer.parseInt(a[1]), y = Integer.parseInt(a[2]), w = Integer.parseInt(a[3]), h = Integer.parseInt(a[4]);
        int rgb = Integer.parseInt(a[5], 16), tol = Integer.parseInt(a[6]);
        BufferedImage img = new Robot().createScreenCapture(new Rectangle(x, y, w, h));
        int n = 0;
        for (int i = 0; i < w; i++) {
            for (int j = 0; j < h; j++) {
                int p = img.getRGB(i, j);
                if (Math.abs(((p >> 16) & 255) - ((rgb >> 16) & 255)) <= tol
                    && Math.abs(((p >> 8) & 255) - ((rgb >> 8) & 255)) <= tol
                    && Math.abs((p & 255) - (rgb & 255)) <= tol) n++;
            }
        }
        return "{\"count\":" + n + "}";
    }

    static String q(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (char ch : s.toCharArray()) {
            switch (ch) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (ch < 0x20) b.append(String.format("\\u%04x", (int) ch));
                    else b.append(ch);
            }
        }
        return b.append('"').toString();
    }
}
