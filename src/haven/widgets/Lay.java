package haven.widgets;

import haven.Coord;
import haven.Label;
import haven.UI;
import haven.Widget;

import java.util.*;

/**
 * A column layout for hand-built windows.
 *
 * <h3>The problem it exists for</h3>
 *
 * Widgets here are placed at absolute coordinates, so every window is a list
 * of numbers like {@code UI.scale(10, 64)} that somebody counted out by hand.
 * That has three consequences and they all showed up:
 *
 * <ul>
 *   <li><b>Spacing is guessed.</b> A gap of 22 means nothing on its own; it was
 *       chosen because it looked right once, at one UI scale, next to one
 *       particular label.</li>
 *   <li><b>Content overflows it.</b> Change a label from "food" to
 *       "mine food (using the one above)" and it runs under the next widget,
 *       because the number beside it never knew how wide the text was.</li>
 *   <li><b>Nothing can resize.</b> Every position is a constant, so there is
 *       nothing for a window to recompute when it is dragged wider.</li>
 * </ul>
 *
 * <h3>What it does instead</h3>
 *
 * Rows are stacked, each one as tall as its tallest widget, and every gap is a
 * fraction of the actual height of a line of text — so the whole thing scales
 * with the font and the UI scale rather than with numbers someone once liked.
 * The layout keeps the rows it placed, so {@link #reflow} can lay them out
 * again at a new width, which is what makes a window draggable.
 *
 * <h3>Using it</h3>
 *
 * <pre>
 * Lay lay = new Lay(this);
 * lay.row(new Label("Goal tile  X:"), xEntry, new Label("Y:"), yEntry);
 * lay.even(markBtn, forgetBtn);        // share the width, and grow with it
 * lay.wide(statusLabel);               // fills the row
 * pack(lay);
 * </pre>
 */
public class Lay {
    private final Widget parent;

    /** The height of one line of text. Every other measurement comes from this. */
    public final int unit;
    /** Outer margin, between widgets in a row, and between rows. */
    public int pad, gutter, gap;

    private final List<Row> rows = new ArrayList<>();
    private int width;

    private enum Fit {
        /** Natural width, left to right. */
        NATURAL,
        /** Share the row equally, growing with the window. */
        EVEN,
        /** One widget, the full width of the row. */
        FULL
    }

    private static class Row {
        final Fit fit;
        final Widget[] ws;
        final int extra;

        Row(Fit fit, int extra, Widget... ws) {
            this.fit = fit; this.extra = extra; this.ws = ws;
        }
    }

    public Lay(Widget parent) {
        this.parent = parent;
        this.unit = lineHeight();
        this.pad = Math.max(UI.scale(4), (unit * 3) / 4);
        this.gutter = Math.max(UI.scale(3), unit / 2);
        this.gap = Math.max(UI.scale(3), unit / 2);
    }

    /**
     * How tall a line of text actually is, at this font and this UI scale.
     *
     * Measured rather than assumed, which is the whole point: it is the one
     * number every gap here is derived from, so a bigger UI scale moves
     * everything together instead of leaving the padding behind.
     */
    private static int lineHeight() {
        try {
            return new Label("Ag").sz.y;
        } catch (RuntimeException e) {
            return UI.scale(16);
        }
    }

    // ── building ─────────────────────────────────────────────────────────────

    /** Widgets side by side at their natural widths. */
    public Lay row(Widget... ws) {
        rows.add(new Row(Fit.NATURAL, 0, add(ws)));
        return this;
    }

    /** Widgets sharing the row equally. These grow when the window does. */
    public Lay even(Widget... ws) {
        rows.add(new Row(Fit.EVEN, 0, add(ws)));
        return this;
    }

    /** One widget filling the width. Grows when the window does. */
    public Lay wide(Widget w) {
        rows.add(new Row(Fit.FULL, 0, add(w)));
        return this;
    }

    /** A blank row, one line tall by default. */
    public Lay space() {
        rows.add(new Row(Fit.NATURAL, unit, new Widget[0]));
        return this;
    }

    private Widget[] add(Widget... ws) {
        for (Widget w : ws) {
            if ((w != null) && (w.parent == null)) parent.add(w);
        }
        return ws;
    }

    // ── laying out ───────────────────────────────────────────────────────────

    /** The narrowest this can be laid out without squashing anything. */
    public int minWidth() {
        int min = 0;
        for (Row r : rows) {
            int w = 0;
            for (int i = 0; i < r.ws.length; i++) {
                w += natural(r.ws[i]).x;
                if (i > 0) w += gutter;
            }
            min = Math.max(min, w);
        }
        return min + (2 * pad);
    }

    /**
     * Place everything for a content width, and answer the height used.
     *
     * Called again on every resize, which is why the rows are kept rather than
     * being placed once and forgotten.
     */
    public int reflow(int contentWidth) {
        this.width = Math.max(contentWidth, minWidth() - (2 * pad));
        int y = pad;
        for (Row r : rows) {
            if (r.ws.length == 0) {
                y += r.extra;
                continue;
            }
            int[] w = widths(r);
            int tall = 0;
            for (Widget ch : r.ws) tall = Math.max(tall, natural(ch).y);
            int x = pad;
            for (int i = 0; i < r.ws.length; i++) {
                Widget ch = r.ws[i];
                if (ch == null) continue;
                if (w[i] != natural(ch).x) stretch(ch, w[i]);
                // Centre each widget in the row: a short button beside a tall
                // entry looked stuck to the ceiling when everything was placed
                // at the row's top edge.
                ch.c = new Coord(x, y + ((tall - ch.sz.y) / 2));
                x += w[i] + gutter;
            }
            y += tall + gap;
        }
        return (y - gap) + pad;
    }

    private int[] widths(Row r) {
        int n = r.ws.length;
        int[] w = new int[n];
        switch (r.fit) {
        case FULL:
            w[0] = width;
            break;
        case EVEN: {
            int each = (width - (gutter * (n - 1))) / n;
            for (int i = 0; i < n; i++) w[i] = each;
            break;
        }
        default:
            for (int i = 0; i < n; i++) w[i] = natural(r.ws[i]).x;
        }
        return w;
    }

    private Coord natural(Widget w) {
        return (w == null) ? Coord.z : w.sz;
    }

    /**
     * Widen a widget, where widening one means anything.
     *
     * Most widgets here have a fixed size decided at construction; resize is
     * only meaningful for the ones that draw to their bounds. Trying it and
     * accepting the answer is better than keeping a list of which types
     * cooperate, which would go out of date the first time anyone adds one.
     */
    private void stretch(Widget w, int to) {
        try {
            w.resize(new Coord(to, w.sz.y));
        } catch (RuntimeException e) {
        }
    }

    /** Lay out at the natural width and size the parent to fit. */
    public Coord pack() {
        int w = minWidth();
        int h = reflow(w - (2 * pad));
        return new Coord(w, h);
    }
}
