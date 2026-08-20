package haven.automated.movement;

import haven.Coord;
import haven.Coord2d;
import haven.Loading;
import haven.MCache;
import haven.Resource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * The coarse global layer: tile-resolution A* over whatever map is loaded,
 * used only to decide which DIRECTION the local window should aim at.
 *
 * It is allowed to be wrong. Under a closed loop the local planner re-derives
 * the next few tiles several times a second, so a global route that is stale,
 * approximate, or stops at the edge of streamed-in map costs nothing — the walk
 * simply re-plans when more world arrives. That tolerance is what lets this stay
 * small instead of growing the recovery machinery the old walker needed.
 */
public class TilePlan {
    /** Same trade-off as Nav: cross a ridge only if going around is far worse. */
    public static double cliffCost = 40;

    private static final double SQRT2 = Math.sqrt(2);

    public final List<Coord> tiles;
    public final boolean reachedGoal;

    private TilePlan(List<Coord> tiles, boolean reachedGoal) {
        this.tiles = tiles;
        this.reachedGoal = reachedGoal;
    }

    public boolean any() { return !tiles.isEmpty(); }

    /**
     * Route from {@code start} to {@code goal} in session tile coords. Unloaded
     * map is impassable; when the goal can't be reached the route to the closest
     * approach is returned instead, which walks toward the goal and streams more
     * map in.
     */
    public static TilePlan plan(MCache mc, Coord start, Coord goal, List<Hazard> hazards,
                                PenaltyField penalties, boolean avoidWet, int budget) {
        return plan(mc, start, goal, hazards, penalties, avoidWet, budget, null);
    }

    /**
     * @param walls tiles taken up by built things — see {@link Structures}.
     *              Empty or null means terrain only, which is right beyond the
     *              loaded area and wrong inside it: a route that ignores
     *              palisades aims the local window into enclosures.
     */
    public static TilePlan plan(MCache mc, Coord start, Coord goal, List<Hazard> hazards,
                                PenaltyField penalties, boolean avoidWet, int budget,
                                Set<Coord> walls) {
        return plan(mc, start, goal, hazards, penalties, avoidWet, budget, walls, false);
    }

    /**
     * @param afloat routing a boat, so water is the floor and land is the wall.
     *               The coarse layer has to agree with the local one about
     *               this: a global route drawn across a headland aims the local
     *               window at ground the boat cannot enter, and the walk then
     *               grinds against the shore reporting no way through.
     */
    public static TilePlan plan(MCache mc, Coord start, Coord goal, List<Hazard> hazards,
                                PenaltyField penalties, boolean avoidWet, int budget,
                                Set<Coord> walls, boolean afloat) {
        Map<Coord, Double> g = new HashMap<>();
        Map<Coord, Coord> parent = new HashMap<>();
        Map<Coord, Byte> pass = new HashMap<>();
        Set<Coord> closed = new HashSet<>();
        PriorityQueue<double[]> open = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));

        Map<Coord, Double> pen = new HashMap<>();
        if (penalties != null) {
            for (PenaltyField.Entry e : penalties.live())
                pen.merge(e.tile, e.weight, Double::sum);
        }

        g.put(start, 0.0);
        open.add(new double[]{h(start, goal), start.x, start.y});

        Coord best = start;
        double bestH = h(start, goal);
        int expanded = 0;

        while (!open.isEmpty() && expanded < budget) {
            double[] cur = open.poll();
            Coord c = new Coord((int) cur[1], (int) cur[2]);
            if (!closed.add(c)) continue;
            expanded++;

            if (c.equals(goal))
                return new TilePlan(backtrack(parent, c, start), true);
            double hh = h(c, goal);
            if (hh < bestH) { bestH = hh; best = c; }

            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (dx == 0 && dy == 0) continue;
                    Coord n = c.add(dx, dy);
                    if (closed.contains(n)) continue;
                    if (!passable(mc, n, pass, avoidWet, afloat) || wall(walls, n)) continue;
                    boolean diag = (dx != 0) && (dy != 0);
                    if (diag && (!passable(mc, c.add(dx, 0), pass, avoidWet, afloat)
                                 || !passable(mc, c.add(0, dy), pass, avoidWet, afloat)
                                 || wall(walls, c.add(dx, 0)) || wall(walls, c.add(0, dy))))
                        continue;

                    double step = diag ? SQRT2 : 1.0;
                    if (!afloat && cliff(mc, c, n)) {
                        if (diag) continue;
                        step += cliffCost;
                    }
                    double extra = pen.getOrDefault(n, 0.0);
                    Coord2d nw = centre(n);
                    boolean hardBlocked = false;
                    for (Hazard hz : hazards) {
                        double d = hz.distAt(nw, 0);
                        if (d <= hz.hardRadius()) { hardBlocked = true; break; }
                        if (d < hz.softRadius()) {
                            double f = 1.0 - ((d - hz.hardRadius())
                                / Math.max(1e-6, hz.softRadius() - hz.hardRadius()));
                            extra += 12 * f * f;
                        }
                    }
                    if (hardBlocked) continue;

                    double ng = g.get(c) + step + extra;
                    Double old = g.get(n);
                    if (old != null && old <= ng) continue;
                    g.put(n, ng);
                    parent.put(n, c);
                    open.add(new double[]{ng + h(n, goal), n.x, n.y});
                }
            }
        }

        if (!best.equals(start))
            return new TilePlan(backtrack(parent, best, start), false);
        return new TilePlan(new ArrayList<>(), false);
    }

    private static boolean wall(Set<Coord> walls, Coord tc) {
        return (walls != null) && walls.contains(tc);
    }

    private static Coord2d centre(Coord t) {
        return new Coord2d((t.x + 0.5) * MCache.tilesz.x, (t.y + 0.5) * MCache.tilesz.y);
    }

    private static double h(Coord a, Coord b) {
        int dx = Math.abs(a.x - b.x), dy = Math.abs(a.y - b.y);
        return (dx + dy) + ((SQRT2 - 2) * Math.min(dx, dy));
    }

    private static boolean passable(MCache mc, Coord tc, Map<Coord, Byte> cache,
                                    boolean avoidWet, boolean afloat) {
        Byte v = cache.get(tc);
        if (v != null) return v != 0;
        boolean ok;
        try {
            int t = mc.gettile(tc);
            Resource res = mc.tilesetr(t);
            ok = (res != null) && Terrain.passable(res.name, afloat, avoidWet);
        } catch (Loading l) {
            ok = false;
        } catch (RuntimeException e) {
            ok = false;
        }
        cache.put(tc, (byte) (ok ? 1 : 0));
        return ok;
    }

    private static boolean cliff(MCache mc, Coord a, Coord b) {
        try {
            double diff = Math.abs(mc.getfz(a) - mc.getfz(b));
            double thresh = Math.min(breakz(mc, a), breakz(mc, b));
            return diff > thresh;
        } catch (Loading l) {
            return true;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private static double breakz(MCache mc, Coord tc) {
        try {
            haven.Tiler t = mc.tiler(mc.gettile(tc));
            if (t instanceof haven.resutil.Ridges.RidgeTile)
                return ((haven.resutil.Ridges.RidgeTile) t).breakz();
        } catch (Loading l) {
        } catch (RuntimeException e) {
        }
        return Double.POSITIVE_INFINITY;
    }

    private static List<Coord> backtrack(Map<Coord, Coord> parent, Coord end, Coord start) {
        List<Coord> rev = new ArrayList<>();
        for (Coord c = end; c != null && !c.equals(start); c = parent.get(c))
            rev.add(c);
        List<Coord> out = new ArrayList<>(rev.size());
        for (int i = rev.size() - 1; i >= 0; i--)
            out.add(rev.get(i));
        return out;
    }
}
