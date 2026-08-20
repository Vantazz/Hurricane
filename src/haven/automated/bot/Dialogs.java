package haven.automated.bot;

import haven.Button;
import haven.GameUI;
import haven.Label;
import haven.Widget;
import haven.Window;

import java.util.ArrayList;
import java.util.List;

/**
 * Windows the server puts up, read as data rather than looked at.
 *
 * Some interactions do not answer with a flower menu or an inventory but with a
 * whole window built out of buttons and labels — a list of choices with figures
 * beside them. There is no structure to it on the wire: the server sends a
 * window, then a run of child widgets, and what they mean is entirely in the
 * order they arrive.
 *
 * That is genuinely fragile, so it is written down once, here, with the
 * fragility visible. A row is a {@link Button} followed by the labels that
 * arrive before the next button; the button is the thing to press and the
 * labels are what it is offering. Nothing here interprets the labels — that is
 * the caller's business and it is where the meaning actually lives.
 *
 * <h2>Some of these windows die if you look away</h2>
 *
 * A dialog is not necessarily a thing that sits there waiting. The fishing
 * window is destroyed by <em>any</em> other interaction — a step, another click,
 * the character still gliding to a stop — and only pressing one of its own
 * buttons keeps it alive.
 *
 * So reading such a window and acting on it are one operation, not two. A shape
 * that reads it, returns the contents, and then goes back for the window to
 * press a button cannot work: by the time it returns, the window is gone, and
 * the failure looks like the window never having appeared. Stand still, raise
 * it, decide, press — with nothing in between.
 *
 * <h2>Never press by position</h2>
 *
 * The same rule as flower menus, for the same reason: a window whose rows have
 * been reordered, or which has one more row today than yesterday, turns "the
 * second button" into a different choice without anything looking wrong. Find
 * the row by what is written on it.
 */
public class Dialogs {
    private Dialogs() {}

    /** A button and the text that came with it. */
    public static final class Row {
        public final Button button;
        public final List<String> labels = new ArrayList<>();

        Row(Button b) { this.button = b; }

        /** The first label, which is conventionally the name of the choice. */
        public String name() {
            return labels.isEmpty() ? null : labels.get(0);
        }

        /** The n'th number appearing in this row's labels, or -1. */
        public int number(int which) {
            int seen = 0;
            for (String s : labels) {
                String digits = s.replaceAll("\\D+", "");
                if (digits.isEmpty()) continue;
                if (seen++ < which) continue;
                try {
                    return Integer.parseInt(digits);
                } catch (NumberFormatException e) {
                    return -1;
                }
            }
            return -1;
        }

        /**
         * The last number in the row.
         *
         * Where a row shows a chain of figures — a base, a modifier, a total —
         * the total is the last of them, and counting from the end survives a
         * row that grows another modifier. Counting from the front does not:
         * the same position then names a different quantity, and nothing about
         * the result looks wrong.
         */
        public int lastNumber() {
            int last = -1;
            for (String s : labels) {
                String digits = s.replaceAll("\\D+", "");
                if (digits.isEmpty()) continue;
                try {
                    last = Integer.parseInt(digits);
                } catch (NumberFormatException e) {
                }
            }
            return last;
        }

        public String toString() {
            return name() + " " + labels;
        }
    }

    /** Every window on screen whose caption matches exactly. */
    public static List<Window> byCaption(GameUI gui, String cap) {
        List<Window> out = new ArrayList<>();
        try {
            for (Widget w : gui.ui.getAllWidgets()) {
                if (!(w instanceof Window)) continue;
                Window win = (Window) w;
                if (cap == null || cap.equals(win.cap)) out.add(win);
            }
        } catch (RuntimeException e) {
        }
        return out;
    }

    public static Window first(GameUI gui, String cap) {
        List<Window> all = byCaption(gui, cap);
        return all.isEmpty() ? null : all.get(0);
    }

    /**
     * The window's rows: each button with the labels that follow it.
     *
     * Anything before the first button is chrome — a heading, a note — and is
     * dropped, because it belongs to the window rather than to any choice.
     */
    public static List<Row> rows(Window win) {
        List<Row> out = new ArrayList<>();
        if (win == null) return out;
        try {
            walk(win, out, new Row[1]);
        } catch (RuntimeException e) {
        }
        return out;
    }

    /**
     * The whole subtree, in the order the widgets were added.
     *
     * Direct children only was the original reading and it found nothing at all:
     * a window built with any container in it — a panel, a scroll port, a box
     * that lays its contents out — keeps the buttons one level further down, so
     * the scan walked past the wrapper and reported a window with no rows. Which
     * looks exactly like water holding no fish.
     *
     * Depth-first and in child order, because that IS the order the server sent
     * them and the order is the whole structure. Nesting changes how a window is
     * drawn; it does not change what came after what.
     */
    private static void walk(Widget parent, List<Row> out, Row[] current) {
        for (Widget w : parent.children()) {
            if (w instanceof Button) {
                current[0] = new Row((Button) w);
                out.add(current[0]);
            } else if (w instanceof Label && current[0] != null) {
                String t = ((Label) w).texts;
                if (t != null && !t.trim().isEmpty()) current[0].labels.add(t.trim());
            }
            walk(w, out, current);
        }
    }

    /**
     * Every widget in a window, with its type and whatever text it carries.
     *
     * For the case this class cannot be written blind for: a window whose rows
     * come back empty is either a window with no rows or a window whose rows are
     * built out of something this does not recognise, and no amount of staring
     * at the reading tells you which. This prints what is actually there.
     */
    public static String tree(Window win) {
        if (win == null) return "(no window)";
        StringBuilder b = new StringBuilder("window '" + win.cap + "'");
        try {
            tree(win, b, 1);
        } catch (RuntimeException e) {
            b.append(" [dump failed: ").append(e).append(']');
        }
        return b.toString();
    }

    private static void tree(Widget parent, StringBuilder b, int depth) {
        for (Widget w : parent.children()) {
            b.append('\n');
            for (int i = 0; i < depth; i++) b.append("  ");
            b.append(w.getClass().getSimpleName());
            String t = textOf(w);
            if (t != null) b.append(" \"").append(t).append('"');
            tree(w, b, depth + 1);
        }
    }

    /** Whatever a widget is showing, for the dump. Best effort by design: this
     *  exists to reveal types nobody has accounted for yet. */
    private static String textOf(Widget w) {
        try {
            if (w instanceof Label) return ((Label) w).texts;
            if (w instanceof Button) {
                Object t = ((Button) w).text;
                return (t == null) ? null : String.valueOf(t);
            }
        } catch (RuntimeException e) {
        }
        return null;
    }

    /**
     * Press a row's button.
     *
     * {@link Button#click} runs a local {@code action} Runnable and does
     * NOTHING AT ALL when there is none — it is not a click, it is a shortcut
     * for one. Server-made buttons normally get {@code action = wdgmsg
     * ("activate")} from their factory, but a button that arrived by any other
     * route has a null action, and pressing it is then a silent no-op that
     * looks exactly like the server ignoring the choice.
     *
     * So send the message ourselves when there is nothing to run. Either way
     * what goes out is {@code activate}, which is what a real click sends.
     */
    public static boolean press(Row row) {
        if (row == null || row.button == null) return false;
        Button b = row.button;
        try {
            if (b.action != null) b.click();
            else b.wdgmsg("activate");
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Shut a window down the way its own close box would.
     *
     * Worth doing rather than leaving it: a dialog left open swallows the next
     * one, so a bot that reads a window and walks away finds the same stale
     * figures next time and never notices they are stale.
     */
    public static void close(Window win) {
        if (win == null) return;
        try {
            win.wdgmsg("close");
        } catch (RuntimeException e) {
        }
    }

    /** The whole window as one line, for a log. */
    public static String describe(Window win) {
        if (win == null) return "(no window)";
        StringBuilder b = new StringBuilder(String.valueOf(win.cap)).append(": ");
        List<Row> rows = rows(win);
        if (rows.isEmpty()) return b.append("(no rows)").toString();
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) b.append(" | ");
            b.append(rows.get(i));
        }
        return b.toString();
    }
}
