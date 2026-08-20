package haven.automated.bot;

import haven.Coord;
import haven.Coord2d;
import haven.GameUI;
import haven.Gob;
import haven.Loading;
import haven.MCache;
import haven.Resource;
import haven.Utils;
import haven.automated.world.Anchor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Finding things in the world, and reading what they are doing.
 *
 * Two mistakes account for most of the time lost to this in every bot written
 * against this client so far, and both are encoded here so they stop being
 * re-made.
 *
 * <h2>Finding is not counting</h2>
 *
 * They are different questions and they want different tolerances. A count has
 * to be exact: a two-tile skirt around a marked rectangle pulled in the
 * cupboards standing next to it and reported five where there were three. But
 * finding something to walk to must be forgiving, because an object whose
 * centre tile sits just outside the rectangle is still the object that was
 * marked — and refusing to see it left a bot standing beside a cupboard
 * insisting there were none. One margin for both is wrong whichever value it
 * takes. {@link #in} is exact and is for counting; {@link #near} is forgiving
 * and is for finding.
 *
 * <h2>Names and states are readable; everything else is a guess</h2>
 *
 * Resource names, item names, flower-menu petal names and state bytes can all
 * be checked against what is on the screen. Action strings, petal indices and
 * overlay conventions cannot. Where this class exposes something guessable it
 * exposes the raw value too, so the guess costs a glance rather than a run.
 */
public class Gobs {
    private Gobs() {}

    /** How far outside a mark an object may stand and still be its object. */
    public static final int FIND_MARGIN = 2;

    // ── Names ────────────────────────────────────────────────────────────────

    /** A gob's resource name, or null while it is still loading. */
    public static String name(Gob g) {
        try {
            Resource res = g.getres();
            return (res == null) ? null : res.name;
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The last element of a resource path, for saying out loud. */
    public static String shortName(String res) {
        return (res == null) ? "?" : res.substring(res.lastIndexOf('/') + 1);
    }

    public static boolean is(Gob g, String prefix) {
        String n = name(g);
        return n != null && n.startsWith(prefix);
    }

    // ── The hearth fire is the same resource as a fireplace ──────────────────

    /**
     * Both are {@code gfx/terobjs/pow}. There is no name to tell them apart.
     *
     * Which is why every bot that cooks has eventually walked up to the hearth
     * fire and tried to light it, fuel it, and put dinner on it. Searching the
     * marked fireplace ground for "a pow" finds whichever one is standing there,
     * and in most people's house that is the hearth.
     *
     * They are distinguishable, just not by path. A hearth fire <b>belongs to
     * somebody</b> — it carries the buddy attributes that draw the owner's name
     * over it. A fireplace carries none of that (it has {@code VarMats}, being
     * built of whatever it was built of). Observed on both, side by side:
     *
     * <pre>
     *   hearth    gfx/terobjs/pow  rbuf 33  GobInfo, buddy.Info, GobHealth,
     *                                       Drawable, buddy.Buddy
     *   fireplace gfx/terobjs/pow  rbuf 15  GobInfo, GobHealth, Drawable,
     *                                       vmat.VarMats
     * </pre>
     *
     * The state bytes differ too — 33 against the 2/11/15 catalogued for a
     * fireplace — but one sighting of one hearth is not a rule, whereas
     * ownership is a fact about what the object <em>is</em>. So the attribute
     * decides and the byte is only ever printed.
     */
    public static final String POW = "gfx/terobjs/pow";
    /** The attribute a hearth fire carries and a fireplace does not. */
    public static String BUDDY_ATTR = "haven.res.ui.obj.buddy.Buddy";

    /** Does this gob carry an attribute of this class? By name, because the
     *  resource-loaded classes are not on the compile-time classpath. */
    public static boolean hasAttr(Gob g, String className) {
        try {
            for (haven.GAttrib a : g.attr.values()) {
                if (a != null && a.getClass().getName().equals(className)) return true;
            }
        } catch (RuntimeException e) {
        }
        return false;
    }

    /** Somebody's hearth fire — the thing you travel home to. Never cook on it. */
    public static boolean isHearth(Gob g) {
        return is(g, POW) && hasAttr(g, BUDDY_ATTR);
    }

    /** A fireplace: the same resource, owned by nobody, built of something. */
    public static boolean isFireplace(Gob g) {
        return is(g, POW) && !hasAttr(g, BUDDY_ATTR);
    }

    /** Everything readable about a pow, for settling which one this is. */
    public static String powLine(Gob g) {
        return shortName(name(g)) + " state " + state(g) + " " + bits(state(g))
            + (hasAttr(g, BUDDY_ATTR) ? " OWNED -> hearth" : " unowned -> fireplace");
    }

    // ── Finding ──────────────────────────────────────────────────────────────

    /** Everything of a kind that is loaded, anywhere. */
    public static List<Gob> all(GameUI gui, String prefix) {
        List<Gob> out = new ArrayList<>();
        for (Gob g : Utils.getAllGobs(gui)) {
            if (is(g, prefix)) out.add(g);
        }
        return out;
    }

    /**
     * Everything of a kind whose centre tile is inside the mark. Exact.
     *
     * For counting and for reporting. Not for deciding what to walk to.
     */
    public static List<Gob> in(GameUI gui, Anchor a, String prefix) {
        return within(gui, a, prefix, 0);
    }

    /**
     * Everything of a kind on or beside the mark. Forgiving.
     *
     * For finding something to interact with.
     */
    public static List<Gob> near(GameUI gui, Anchor a, String prefix) {
        return within(gui, a, prefix, FIND_MARGIN);
    }

    public static List<Gob> within(GameUI gui, Anchor a, String prefix, int margin) {
        List<Gob> out = new ArrayList<>();
        if (a == null) return out;
        for (Gob g : Utils.getAllGobs(gui)) {
            if (!is(g, prefix)) continue;
            if (!a.contains(gui, g.rc.floor(MCache.tilesz), margin)) continue;
            out.add(g);
        }
        return out;
    }

    /** The nearest of a kind on or beside the mark, or null. */
    public static Gob nearest(GameUI gui, Anchor a, String prefix) {
        return nearest(here(gui), near(gui, a, prefix));
    }

    /** The nearest of a list to a point. */
    public static Gob nearest(Coord2d from, List<Gob> of) {
        Gob best = null;
        double bestD = Double.MAX_VALUE;
        for (Gob g : of) {
            double d = (from == null) ? 0 : g.rc.dist(from);
            if (d < bestD) { bestD = d; best = g; }
        }
        return best;
    }

    /** Sort in place, nearest first. Callers walk lists in this order so the
     *  shortest trip is tried before the tidiest one. */
    public static void byDistance(List<Gob> gobs, Coord2d from) {
        if (from == null) return;
        gobs.sort(Comparator.comparingDouble(g -> g.rc.dist(from)));
    }

    /** Where the character is, or null. */
    public static Coord2d here(GameUI gui) {
        Gob me = (gui == null || gui.map == null) ? null : gui.map.player();
        return (me == null) ? null : me.rc;
    }

    /** Which tile the character is on, or null. */
    public static Coord hereTile(GameUI gui) {
        Coord2d c = here(gui);
        return (c == null) ? null : c.floor(MCache.tilesz);
    }

    // ── State ────────────────────────────────────────────────────────────────

    /**
     * The state byte the server sends for an object.
     *
     * This is what the object inspector shows as {@code rbuf}, and it is where
     * things like "is this fire lit" actually live. Overlays are the wrong
     * place to look for that: a hearth's overlays are the things standing on it
     * — a spit, a pot — and a burning fire is not among them, so a lit
     * fireplace read as out for as long as the check was written against them.
     *
     * It is a bitfield, not a level. Measured on one fireplace: 2 is empty and
     * out, 11 is fuelled and out, 15 is lit — 15 and 11 differ by exactly one
     * bit, and that bit is the flame. Any threshold test on the whole byte gets
     * all three wrong.
     *
     * @return the byte, or -1 if the object has no state.
     */
    public static int state(Gob g) {
        try {
            haven.ResDrawable rd = g.getattr(haven.ResDrawable.class);
            if (rd == null || rd.sdt == null || rd.sdt.rbuf == null
                || rd.sdt.rbuf.length < 1) return -1;
            return rd.sdt.rbuf[0] & 0xff;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** Is a bit set in the state byte? */
    public static boolean stateBit(Gob g, int mask) {
        int s = state(g);
        return s >= 0 && (s & mask) != 0;
    }

    /** The state byte spelled out in binary, for reading off a panel. The three
     *  samples that pinned down a hearth's flame differed by single bits, and
     *  the next surprise will too. */
    public static String bits(int v) {
        if (v < 0) return "(none)";
        StringBuilder b = new StringBuilder("0b");
        for (int i = 7; i >= 0; i--) b.append((v >> i) & 1);
        return b.toString();
    }

    /** An object's overlay names, verbatim. Rarely the right thing to branch
     *  on, frequently the right thing to print while working out what is. */
    public static String overlays(Gob g) {
        StringBuilder b = new StringBuilder();
        try {
            for (Gob.Overlay ol : g.ols) {
                if (ol.spr == null || ol.spr.res == null) continue;
                if (b.length() > 0) b.append(',');
                b.append(shortName(ol.spr.res.name));
            }
        } catch (RuntimeException e) {
            return "?";
        }
        return b.toString();
    }

    /** The tiles a set of objects stand on, so a wrong count is a wrong list
     *  rather than an unexplained number. */
    public static String tilesOf(List<Gob> gs, int limit) {
        if (gs.isEmpty()) return "[]";
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < gs.size() && i < limit; i++) {
            Coord t = gs.get(i).rc.floor(MCache.tilesz);
            if (i > 0) b.append(' ');
            b.append(t.x).append(',').append(t.y);
        }
        if (gs.size() > limit) b.append(" +").append(gs.size() - limit);
        return b.append(']').toString();
    }
}
