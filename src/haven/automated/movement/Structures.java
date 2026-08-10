package haven.automated.movement;

import haven.Coord;
import haven.Coord2d;
import haven.Gob;
import haven.Loading;
import haven.MCache;
import haven.Resource;
import haven.automated.helpers.HitBoxes;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Built things, at tile resolution, for the coarse global planner.
 *
 * {@link TilePlan} used to see terrain and nothing else, which made every wall
 * in the game invisible to it. The consequence was not a slightly worse route:
 * it was a route drawn straight through a palisade, and since the local planner
 * only ever aims at the furthest point of the global route inside its window,
 * that aim landed *inside* the enclosure. The walker would then dutifully find
 * its way in through the gate, or to the nearest point on the inside of the
 * wall, and sit there — having gone somewhere strictly closer to the objective
 * and strictly further from reaching it.
 *
 * The fix is to tell the global planner about walls, at the resolution it works
 * at. Only where gobs are actually loaded: past that the set is simply empty,
 * which is correct, because not seeing a wall out there is not evidence that
 * there isn't one.
 */
public class Structures {
    /** Spacing along a hitbox edge when marking tiles, in world units. A
     *  palisade segment is a couple of units thick — far thinner than a tile —
     *  so testing tile centres against the polygon would miss walls entirely.
     *  Walking the outline instead guarantees a closed loop of blocked tiles
     *  around anything, however thin. */
    private static final double EDGE_STEP = 2.0;

    /**
     * Tiles occupied by loaded, solid gobs within {@code radiusTiles} of
     * {@code centre}.
     *
     * @param ignore gobs travelling with us — the cart we are towing
     */
    public static Set<Coord> blocked(List<Gob> gobs, Coord2d centre, int radiusTiles,
                                     long selfId, Set<Long> ignore) {
        if (gobs == null) return Collections.emptySet();
        Set<Coord> out = new HashSet<>();
        double lim = (radiusTiles + 4) * MCache.tilesz.x;

        for (Gob gob : gobs) {
            if (gob.id == selfId) continue;
            if (ignore != null && ignore.contains(gob.id)) continue;
            Coord2d gc = gob.rc;
            if (gc == null) continue;
            if (Math.abs(gc.x - centre.x) > lim || Math.abs(gc.y - centre.y) > lim) continue;

            String rn;
            try {
                Resource res = gob.getres();
                if (res == null || res.name == null) continue;
                rn = res.name;
            } catch (Loading l) {
                continue;
            }
            HitBoxes.CollisionBoxSecondary[] boxes = HitBoxes.collisionBoxMap.get(rn);
            if (boxes == null) continue;

            // An open gate is a doorway, not a wall; the cache bakes in whichever
            // state it was first seen in, so this is re-read per gob.
            Boolean live = Nav.liveHitable(gob, rn);
            boolean force = !Nav.anyHitable(boxes) && Nav.solidWhenNothingIs(rn);
            double c = Math.cos(gob.a), s = Math.sin(gob.a);
            for (HitBoxes.CollisionBoxSecondary box : boxes) {
                boolean hit = (live != null) ? live : (box.hitAble || force);
                if (!hit) continue;
                Coord2d[] shape = Nav.shapeOf(box.coords);
                if (shape == null) continue;
                // Walking the raw vertex list would trace the diagonal of a
                // min/max pair instead of its four sides, marking a line of
                // tiles across a rectangle and none around it.
                mark(out, shape, gc, c, s);
            }
        }
        return out;
    }

    private static void mark(Set<Coord> out, Coord2d[] pts, Coord2d gc, double c, double s) {
        for (int i = 0; i < pts.length; i++) {
            Coord2d p = pts[i], q = pts[(i + 1) % pts.length];
            int steps = Math.max(1, (int) Math.ceil(p.dist(q) / EDGE_STEP));
            for (int k = 0; k <= steps; k++) {
                double t = (double) k / steps;
                double lx = p.x + (q.x - p.x) * t, ly = p.y + (q.y - p.y) * t;
                Coord2d w = new Coord2d(gc.x + lx * c - ly * s, gc.y + lx * s + ly * c);
                out.add(w.floor(MCache.tilesz));
            }
        }
    }
}
