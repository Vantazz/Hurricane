package haven.automated.movement;

import haven.Coord;
import haven.Coord2d;
import haven.MCache;
import haven.Tiler;
import haven.resutil.Ridges;

/**
 * Where the cliffs are, taken from the same rule the client renders them with.
 *
 * Every earlier attempt at this guessed: compare the height of one tile with
 * the height of the next and call a big difference a cliff. That is not what
 * the game does, and the difference is exactly the part that kept going wrong.
 *
 * {@link Ridges#breaks()} works on tile EDGES, and each edge is judged by the
 * height of its two END CORNERS — not by the tiles on either side of it. An
 * edge breaks when that corner-to-corner drop exceeds the break height of BOTH
 * tiles it separates. So a cliff is a connected chain of tile edges, a polyline
 * with real endpoints and real corners, and the whole chain is wall.
 *
 * What the highlight paints, though, is not those edges — it is the TILES that
 * own them. {@link Ridges#model} builds cliff geometry for a tile when any one
 * of its four edges breaks, and that geometry covers the whole tile. So the red
 * band is a set of tiles, two wide wherever a ridge runs, because the tiles on
 * both sides of a break each own it. All of it is wall.
 *
 * Which is why treating a cliff as a thin line failed: the line is only the
 * boundary of the solid part, and a route is free to cut across the tile beside
 * it without ever touching it.
 */
public class Cliffs {
    /** Ridges nudges every break height up by this before comparing. */
    private static final float EPSILON = 0.01f;

    /** Break height of the tile at {@code tc}; infinite where no ridge can form. */
    private static double breakz(MCache mc, Coord tc) {
        try {
            Tiler t = mc.tiler(mc.gettile(tc));
            if (t instanceof Ridges.RidgeTile)
                return ((Ridges.RidgeTile) t).breakz() + EPSILON;
        } catch (RuntimeException e) {
        }
        return Double.POSITIVE_INFINITY;
    }

    /**
     * Does the horizontal edge running east from corner {@code c} break?
     *
     * It separates the tile below it, {@code c}, from the one above,
     * {@code c - (0,1)}; the drop measured is between its own two ends.
     */
    public static boolean horiz(MCache mc, Coord c) {
        try {
            double d = Math.abs(mc.getfz(c) - mc.getfz(c.add(1, 0)));
            return (d > breakz(mc, c)) && (d > breakz(mc, c.add(0, -1)));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Does the vertical edge running south from corner {@code c} break?
     *
     * It separates the tile right of it, {@code c}, from the one left,
     * {@code c - (1,0)}.
     */
    public static boolean vert(MCache mc, Coord c) {
        try {
            double d = Math.abs(mc.getfz(c) - mc.getfz(c.add(0, 1)));
            return (d > breakz(mc, c)) && (d > breakz(mc, c.add(-1, 0)));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Is the edge between these two neighbouring tiles a cliff? */
    public static boolean between(MCache mc, Coord a, Coord b) {
        int dx = b.x - a.x, dy = b.y - a.y;
        if (dx == 1 && dy == 0) return vert(mc, b);
        if (dx == -1 && dy == 0) return vert(mc, a);
        if (dx == 0 && dy == 1) return horiz(mc, b);
        if (dx == 0 && dy == -1) return horiz(mc, a);
        if (dx != 0 && dy != 0)                     // diagonal: either leg counts
            return between(mc, a, new Coord(b.x, a.y)) || between(mc, a, new Coord(a.x, b.y))
                || between(mc, new Coord(b.x, a.y), b) || between(mc, new Coord(a.x, b.y), b);
        return false;
    }

    /**
     * Is this whole tile cliff?
     *
     * The same condition {@link Ridges#model} uses to decide a tile is a ridge
     * and to give it the geometry the highlight colours in: any one of its four
     * edges breaking is enough.
     */
    public static boolean tile(MCache mc, Coord tc) {
        return horiz(mc, tc)                    // north
            || horiz(mc, tc.add(0, 1))          // south
            || vert(mc, tc)                     // west
            || vert(mc, tc.add(1, 0));          // east
    }

    /** Is the tile under this point cliff? */
    public static boolean at(MCache mc, Coord2d p) {
        return tile(mc, p.floor(MCache.tilesz));
    }
}
