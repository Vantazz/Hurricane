package haven.automated.world;

import haven.Coord;
import haven.Coord2d;
import haven.GameUI;
import haven.Gob;
import haven.Loading;
import haven.Locked;
import haven.MCache;
import haven.MapFile;
import haven.Resource;
import haven.Utils;
import haven.automated.areas.BotAreaManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A permanent record of how the world's levels connect.
 *
 * Haven's world is not one coordinate space. The surface, every cave system,
 * every mine level and the inside of every house are separate MapFile segments
 * with no geometric relation to each other — nothing in the map data says a
 * particular cave mouth leads to a particular cave. That relation is only ever
 * learned by walking through it, and once learned it has to be remembered
 * forever, because it is unguessable.
 *
 * So: segments are nodes, observed transitions are edges, and both endpoints are
 * anchored to grid ids (the only identifiers that survive a session). Routing is
 * a Dijkstra over doorways weighted by actual travel distance — see
 * {@link #plan} — so "walk to the marked spot" can span caves and houses without
 * any bot knowing they exist, and picks the cave that is genuinely closest to
 * the destination rather than the one that happens to be nearest to hand.
 *
 * Recording is passive and unconditional — every level change the player makes
 * by hand is learned, whether it's a cave mouth, a mine hole, a ladder between
 * cave levels, or a house door. Houses need no special handling despite being
 * multi-level instances: each floor is its own segment, so a house is simply a
 * small cluster of nodes joined by its stairs, hanging off the world by the one
 * edge that is its door.
 */
public class Crossings {
    /** Persisted alongside the marked areas. */
    private static final String FILE = "botcrossings.txt";
    /** Learned walkable regions live in their own file: they change constantly
     *  while the crossings almost never do, and rewriting one shouldn't cost the
     *  other. */
    private static final String REGION_FILE = "botregions.txt";
    /** Sampling period for the transit watcher. */
    private static final double SAMPLE = 0.4;
    /** Region learning is written out at most this often. */
    private static final double REGION_SAVE = 20.0;
    /** A gob this close at the moment of departure is taken to be the way through. */
    private static final double PORTAL_TILES = 3.5;
    /** Endpoints within this many tiles are treated as the same doorway. */
    private static final int SAME_SPOT_TILES = 5;

    /** One side of a crossing: a place, plus what you use there to cross. */
    public static final class Endpoint {
        public final long gridId;
        public final int offX, offY;
        /** Resource of the gob used to cross here; "" when it wasn't captured. */
        public final String res;

        public Endpoint(long gridId, int offX, int offY, String res) {
            this.gridId = gridId;
            this.offX = offX;
            this.offY = offY;
            this.res = (res == null) ? "" : res;
        }

        public boolean sameSpot(Endpoint o) {
            return gridId == o.gridId
                && Math.abs(offX - o.offX) <= SAME_SPOT_TILES
                && Math.abs(offY - o.offY) <= SAME_SPOT_TILES;
        }

        public String toString() {
            return String.format("%d@(%d,%d)%s", gridId, offX, offY,
                                 res.isEmpty() ? "" : " via " + res);
        }
    }

    public static final class Crossing {
        public final Endpoint a, b;

        public Crossing(Endpoint a, Endpoint b) { this.a = a; this.b = b; }

        public boolean links(Endpoint x, Endpoint y) {
            return (a.sameSpot(x) && b.sameSpot(y)) || (a.sameSpot(y) && b.sameSpot(x));
        }
    }

    /** One leg of a route: leave from {@code from}, arrive at {@code to}. */
    public static final class Hop {
        public final Endpoint from, to;
        public final long fromSeg, toSeg;
        /** The crossing this hop uses, so a failed one can be excluded. */
        public final Crossing via;

        Hop(Endpoint from, Endpoint to, long fromSeg, long toSeg, Crossing via) {
            this.from = from; this.to = to; this.fromSeg = fromSeg; this.toSeg = toSeg;
            this.via = via;
        }
    }

    /** A position in the world, complete enough to plan from or to. */
    public static final class Place {
        /** MapFile segment — the "level". */
        public final long seg;
        /** Segment tile coordinates, so unloaded grids still have a position. */
        public final Coord pos;
        /** The grid it sits in, which is what walkable regions are tracked by. */
        public final long gridId;

        public Place(long seg, Coord pos, long gridId) {
            this.seg = seg; this.pos = pos; this.gridId = gridId;
        }
    }

    private final GameUI gui;
    private final List<Crossing> crossings = new ArrayList<>();

    public Crossings(GameUI gui) {
        this.gui = gui;
        load();
        loadRegions();
    }

    public synchronized List<Crossing> all() {
        return new ArrayList<>(crossings);
    }

    public synchronized int size() {
        return crossings.size();
    }

    // ── Segment lookup ───────────────────────────────────────────────────────

    /** MapFile segment a grid belongs to, or null if never explored. */
    public Long segmentOf(long gridId) {
        if (gui.mapfile == null || gui.mapfile.file == null) return null;
        MapFile file = gui.mapfile.file;
        try (Locked lk = new Locked(file.lock.readLock())) {
            MapFile.GridInfo info = file.gridinfo.get(gridId);
            return (info == null) ? null : info.seg;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The segment the player is standing in, or null. */
    public Long currentSegment() {
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) return null;
        try {
            MCache.Grid g = gui.ui.sess.glob.map.getgridt(me.rc.floor(MCache.tilesz));
            return segmentOf(g.id);
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Live world position of an endpoint, even when its grid isn't loaded, as
     * long as it's on the player's current segment. Null means it's on another
     * level — which is precisely when a crossing is needed to get there.
     */
    public Coord2d resolve(Endpoint e) {
        MCache map = gui.ui.sess.glob.map;
        for (MCache.Grid g : map.loadedGrids()) {
            if (g.id == e.gridId)
                return tileCentre(g.ul.add(e.offX, e.offY));
        }
        if (gui.mapfile == null || gui.mapfile.file == null) return null;
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) return null;
        MapFile file = gui.mapfile.file;
        try (Locked lk = new Locked(file.lock.readLock())) {
            MCache.Grid pg = map.getgrid(me.rc.floor(MCache.tilesz).div(MCache.cmaps));
            if (pg == null) return null;
            MapFile.GridInfo pi = file.gridinfo.get(pg.id);
            MapFile.GridInfo ti = file.gridinfo.get(e.gridId);
            if (pi == null || ti == null || pi.seg != ti.seg) return null;
            Coord ul = pg.ul.add(ti.sc.sub(pi.sc).mul(MCache.cmaps));
            return tileCentre(ul.add(e.offX, e.offY));
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e2) {
            return null;
        }
    }

    // ── Routing ──────────────────────────────────────────────────────────────

    /** Extra distance charged for using a doorway at all, in tiles. */
    public double transitCost = 60;
    /**
     * How much worse a tile of underground travel is than a tile on the surface.
     *
     * Cave levels are tunnel mazes whose two ends often aren't connected at all,
     * so a straight-line estimate down there is far more optimistic than the
     * same estimate above ground. Charging underground distance at a premium is
     * what makes a distant cave mouth that surfaces beside the goal beat a near
     * one that drops you at the wrong end of the system.
     */
    public double tunnelFactor = 3.0;

    /** A costed route, cheapest by estimated travel rather than fewest hops. */
    public static final class Plan {
        public final List<Hop> hops;
        public final double cost;       // in tiles, surface-equivalent
        /**
         * Every doorway that could have ended this route, with what each was
         * costed at — the one taken and the ones passed over.
         *
         * The route messages said which doorway was chosen and never why, so a
         * choice that looked absurd from outside could only be argued with by
         * guessing at the cost model. Two hundred tiles in the wrong direction
         * is a decision, and a decision that cannot be read is one nobody can
         * correct.
         */
        public final String why;

        Plan(List<Hop> hops, double cost) { this(hops, cost, ""); }

        Plan(List<Hop> hops, double cost, String why) {
            this.hops = hops; this.cost = cost; this.why = why;
        }
    }

    /** Segment tile coordinate of an endpoint, or null if its grid is unmapped. */
    public Coord segmentPos(Endpoint e) {
        return segmentPos(e.gridId, e.offX, e.offY);
    }

    public Coord segmentPos(long gridId, int offX, int offY) {
        if (gui.mapfile == null || gui.mapfile.file == null) return null;
        MapFile file = gui.mapfile.file;
        try (Locked lk = new Locked(file.lock.readLock())) {
            MapFile.GridInfo info = file.gridinfo.get(gridId);
            if (info == null) return null;
            return info.sc.mul(MCache.cmaps).add(offX, offY);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** Where the player is, in their own segment's tile coordinates. */
    public Coord playerSegmentPos() {
        Place p = playerPlace();
        return (p == null) ? null : p.pos;
    }

    /** Everything the planner needs about where the player is standing. */
    public Place playerPlace() {
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) return null;
        try {
            Coord tc = me.rc.floor(MCache.tilesz);
            MCache.Grid g = gui.ui.sess.glob.map.getgridt(tc);
            return placeOf(g.id, tc.x - g.ul.x, tc.y - g.ul.y);
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Where the player stands, as a crossing endpoint, so it can be compared
     *  against recorded doorways with {@link Endpoint#sameSpot}. */
    public Endpoint playerEndpoint() {
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) return null;
        try {
            Coord tc = me.rc.floor(MCache.tilesz);
            MCache.Grid g = gui.ui.sess.glob.map.getgridt(tc);
            return new Endpoint(g.id, tc.x - g.ul.x, tc.y - g.ul.y, "");
        } catch (RuntimeException e) {      // includes Loading
            return null;
        }
    }

    /** A place anchored to a grid, or null if that grid has never been mapped. */
    public Place placeOf(long gridId, int offX, int offY) {
        Long seg = segmentOf(gridId);
        Coord pos = segmentPos(gridId, offX, offY);
        if (seg == null || pos == null) return null;
        return new Place(seg, pos, gridId);
    }

    public Place placeOf(Endpoint e) {
        return placeOf(e.gridId, e.offX, e.offY);
    }

    // ── Learned walkable regions ─────────────────────────────────────────────

    /**
     * Which grids are known to be walkable to each other, learned by walking.
     *
     * "Same segment" does not mean "reachable". A cave level is a set of tunnel
     * systems that share a coordinate space and nothing else: you can be twenty
     * tiles from your goal in a straight line with a hundred metres of solid rock
     * between, and the only way across is up to the surface and back down a
     * different mouth. A planner that costs a same-level leg by distance alone
     * will never even consider that, because the straight line always looks
     * cheaper than two transits.
     *
     * There is no way to know this from the map data, and it can't be guessed. So
     * it is learned exactly the way the crossings are: when the player walks from
     * one grid to a neighbouring one without the segment changing, those two
     * grids are recorded as connected, and connectivity spreads by union. Two
     * tunnel systems entered by different mouths never share a walked step, so
     * they stay separate — which is precisely the fact the planner needs.
     */
    private final Map<Long, Long> region = new HashMap<>();
    private boolean regionsDirty = false;

    /**
     * Surcharge, in tiles, for a leg between two grids known to be in different
     * walkable regions.
     *
     * A penalty rather than a prohibition. The knowledge is one-sided — walking
     * proves connection, but nothing ever proves separation, and a region can be
     * split merely because the two halves were reached by different routes (a
     * charterstone teleport across the surface does this). Prohibiting the leg
     * would strand those cases; pricing it above any plausible detour means a
     * real alternative always wins, and when there is no alternative the walk is
     * still attempted.
     */
    public double disconnectedCost = 3000;

    private long root(long grid) {
        long r = grid;
        while (true) {
            Long q = region.get(r);
            if (q == null || q == r) break;
            r = q;
        }
        for (long at = grid; at != r; ) {         // path compression
            long next = region.get(at);
            region.put(at, r);
            at = next;
        }
        return r;
    }

    /** Note that this grid has been stood in, so it is no longer "unknown". */
    private synchronized void touch(long grid) {
        if (region.putIfAbsent(grid, grid) == null) regionsDirty = true;
    }

    private synchronized void join(long a, long b) {
        touch(a); touch(b);
        long ra = root(a), rb = root(b);
        if (ra == rb) return;
        region.put(ra, rb);
        regionsDirty = true;
    }

    /**
     * Can you walk from one grid to the other?
     *
     * Unknown grids answer yes. Optimism is the right default: a grid we have
     * never stood in tells us nothing, and refusing to plan through unexplored
     * ground would stop the bot going anywhere new.
     */
    public synchronized boolean connected(long gridA, long gridB) {
        return linkage(gridA, gridB) != Link.SEPARATE;
    }

    /**
     * What is actually known about whether two grids join up.
     *
     * <b>Three answers, not two.</b> Collapsing "never walked it" into "yes" is
     * what sent the bot across the map, and it is worth spelling out because the
     * two-valued version reads as the cautious choice:
     *
     * A cave mouth nobody has been through has no region record, so it answered
     * <i>connected</i> — and its leg from the exit to the target was then priced
     * as a straight line, through however much solid rock lies between. The
     * mouth by the player's own door, walked a hundred times, <em>has</em>
     * records; the moment those put its exit in a different region from the
     * target it was charged {@link #disconnectedCost} and never chosen again.
     *
     * So the planner preferred an unexplored doorway two hundred tiles away over
     * the proven one underfoot, every single time, and it survived a restart
     * because the region data is on disk. The straight line is not a fact about
     * an unexplored cave, it is the absence of one, and pricing an absence at
     * zero makes ignorance the cheapest thing in the graph.
     *
     * Priced as a guess instead: dear enough that anything proven wins, cheap
     * enough that somewhere new is still tried when there is no proven route.
     */
    public enum Link { PROVEN, UNKNOWN, SEPARATE }

    public synchronized Link linkage(long gridA, long gridB) {
        if (gridA == gridB) return Link.PROVEN;
        if (!region.containsKey(gridA) || !region.containsKey(gridB)) return Link.UNKNOWN;
        return (root(gridA) == root(gridB)) ? Link.PROVEN : Link.SEPARATE;
    }

    /**
     * Surcharge for a leg whose connectivity nobody has established.
     *
     * Well under {@link #disconnectedCost}, so a route known to be broken is
     * still worse than one merely unproven — and well over nothing, so a proven
     * route beats a hopeful straight line. Among several unproven candidates
     * this cancels out and the ordering is what it should have been all along:
     * <b>nearest first</b>.
     */
    public double unknownCost = 400;

    /** Estimated cost of walking between two points on one level. */
    private double walkCost(long seg, Coord from, long fromGrid, Coord to, long toGrid) {
        double c = from.dist(to) * travelFactor(seg);
        switch (linkage(fromGrid, toGrid)) {
            case SEPARATE: c += disconnectedCost; break;
            case UNKNOWN:  c += unknownCost; break;
            default:       break;                  // proven: the distance is the cost
        }
        return c;
    }

    /**
     * How many grids a segment contains. The overworld dwarfs every cave system,
     * so the largest known segment is taken to be the surface — good enough to
     * decide which travel is charged at the tunnel premium, and it needs no
     * per-level bookkeeping.
     */
    private final Map<Long, Integer> gridCounts = new HashMap<>();
    private Long surfaceSeg = null;
    private long surfaceCheckedAt = 0;

    private int gridCount(long segId) {
        Integer n = gridCounts.get(segId);
        if (n != null) return n;
        int count = 0;
        if (gui.mapfile != null && gui.mapfile.file != null) {
            MapFile file = gui.mapfile.file;
            try (Locked lk = new Locked(file.lock.readLock())) {
                MapFile.Segment seg = file.segments.get(segId);
                if (seg != null) count = seg.map.size();
            } catch (RuntimeException ignored) {
            }
        }
        gridCounts.put(segId, count);
        return count;
    }

    /** Cost multiplier for travelling within a segment. */
    public double travelFactor(long segId) {
        long now = System.currentTimeMillis();
        if (surfaceSeg == null || now - surfaceCheckedAt > 30_000) {
            surfaceCheckedAt = now;
            gridCounts.clear();
            Long best = null;
            int bestN = -1;
            Set<Long> segs = new HashSet<>();
            synchronized (this) {
                for (Crossing c : crossings) {
                    Long sa = segmentOf(c.a.gridId), sb = segmentOf(c.b.gridId);
                    if (sa != null) segs.add(sa);
                    if (sb != null) segs.add(sb);
                }
            }
            Long cur = currentSegment();
            if (cur != null) segs.add(cur);
            for (long s : segs) {
                int n = gridCount(s);
                if (n > bestN) { bestN = n; best = s; }
            }
            surfaceSeg = best;
        }
        return (surfaceSeg != null && surfaceSeg == segId) ? 1.0 : tunnelFactor;
    }

    /**
     * Cheapest route by estimated travel distance, not by number of levels.
     *
     * This is a Dijkstra over doorways: each crossing endpoint is a node, moving
     * between two endpoints on the same level costs the straight-line distance
     * between them (in that level's segment coordinates, so it works for grids
     * that aren't loaded), and stepping through a doorway costs a flat penalty.
     * The start and the goal join the graph the same way.
     *
     * Counting hops instead — which is all a breadth-first search can do — picks
     * whichever cave was recorded first and is happy to surface 6000 tiles from
     * where you wanted to be.
     *
     * Because the intra-level legs are priced by {@link #walkCost}, which knows
     * about learned walkable regions, a route is free to leave a level and come
     * back to it further along — that is how you get from one cave system to
     * another one at the same depth, and it falls out of the costing rather than
     * being a case anyone has to write.
     *
     * @param banned crossings to exclude; used to re-plan around one that turned
     *               out not to connect where the map implies it does.
     * @param allowDirect false to force a route through at least one doorway,
     *                    after walking there directly has been tried and failed.
     * @return the cheapest plan, or null if no route is known.
     */
    /**
     * Is this port on the inside of a building?
     *
     * Judged by the far side of its own crossing: a door is a gob standing
     * outdoors, so the endpoint that recorded its resource is the outside one
     * and the other end is the room. Nothing is recorded on the inside to ask —
     * which is why the question has to be put this way round.
     */
    private static boolean indoors(List<Crossing> usable, int port) {
        Crossing c = usable.get(port >> 1);
        Endpoint far = ((port & 1) == 0) ? c.b : c.a;
        return !far.res.isEmpty() && Portals.kindOf(far.res) == Portals.Kind.HOUSE;
    }

    public synchronized Plan plan(Place from, Place to, Set<Crossing> banned,
                                  boolean allowDirect) {
        if (from == null || to == null) return null;

        List<Crossing> usable = new ArrayList<>();
        for (Crossing c : crossings) {
            if (banned != null && banned.contains(c)) continue;
            // Same-segment crossings are kept: two cave systems that the map
            // happened to merge into one segment are still only joined by the
            // doorway, and that doorway is the whole answer.
            if (segmentOf(c.a.gridId) == null || segmentOf(c.b.gridId) == null) continue;
            if (segmentPos(c.a) == null || segmentPos(c.b) == null) continue;
            usable.add(c);
        }

        int n = usable.size() * 2;                    // two ports per crossing
        double[] best = new double[n];
        int[] prev = new int[n];
        // How many doorways were used to reach this port. Needed because
        // "don't walk straight there" has to rule out more than the direct line:
        // finishing at a doorway on the destination's own level, reached without
        // going through anything, is the same walk wearing a hat, and it comes
        // back as a plan with no hops at all.
        int[] depth = new int[n];
        boolean[] done = new boolean[n];
        java.util.Arrays.fill(best, Double.POSITIVE_INFINITY);
        java.util.Arrays.fill(prev, -1);

        // Seed: walk from the player to every doorway on this level.
        for (int i = 0; i < n; i++) {
            if (segOfPort(usable, i) != from.seg) continue;
            best[i] = walkCost(from.seg, from.pos, from.gridId,
                               posOfPort(usable, i), gridOfPort(usable, i));
            depth[i] = 0;
        }

        // Every doorway that could finish the route, and what it was costed
        // at. Collected while planning rather than reconstructed afterwards,
        // because the numbers that decided it only exist here.
        List<String> candidates = new ArrayList<>();

        double direct = (allowDirect && from.seg == to.seg)
            ? walkCost(from.seg, from.pos, from.gridId, to.pos, to.gridId)
            : Double.POSITIVE_INFINITY;
        double bestTotal = direct;
        int bestEnd = -1;

        for (int iter = 0; iter < n; iter++) {
            int u = -1;
            double du = Double.POSITIVE_INFINITY;
            for (int i = 0; i < n; i++)
                if (!done[i] && best[i] < du) { du = best[i]; u = i; }
            if (u < 0) break;
            done[u] = true;

            // Finish here if this doorway is on the destination's level — but
            // only if getting here involved actually going through something,
            // when walking straight there has already been ruled out.
            if (segOfPort(usable, u) == to.seg && (allowDirect || depth[u] > 0)
                && (!indoors(usable, u) || gridOfPort(usable, u) == to.gridId)) {
                double out = walkCost(to.seg, posOfPort(usable, u),
                                      gridOfPort(usable, u), to.pos, to.gridId);
                double total = du + out;
                candidates.add(String.format("%s in %.0ft + out %.0ft = %.0f [%s]",
                    endpointOfPort(usable, u).res.isEmpty()
                        ? "door" : shortRes(endpointOfPort(usable, u).res),
                    du, out, total,
                    linkage(gridOfPort(usable, u), to.gridId)));
                if (total < bestTotal) { bestTotal = total; bestEnd = u; }
            }

            // Step through the doorway.
            int v = u ^ 1;
            double through = du + transitCost;
            if (through < best[v]) { best[v] = through; prev[v] = u; depth[v] = depth[u] + 1; }

            // Or walk to another doorway on the same level — unless this one
            // is indoors, where there is no such thing.
            //
            // A building is a sealed instance with exactly one door, and the
            // door you came in by is the door you leave by. The map does not say
            // so: interiors share a segment, so two unrelated houses look like
            // two doorways on one level, and the planner cheerfully routes
            // through the front door of one and out of the back of the other.
            //
            // Which is what sends it into a stonestead it has no business in,
            // and leaves it inside a windowless room announcing that nothing
            // anywhere is reachable — having never tried the cave, because on
            // paper the house was shorter.
            if (indoors(usable, u)) continue;
            long su = segOfPort(usable, u);
            for (int w = 0; w < n; w++) {
                if (w == u || w == v || done[w]) continue;
                if (segOfPort(usable, w) != su) continue;
                double cand = du + walkCost(su, posOfPort(usable, u), gridOfPort(usable, u),
                                            posOfPort(usable, w), gridOfPort(usable, w));
                if (cand < best[w]) { best[w] = cand; prev[w] = u; depth[w] = depth[u]; }
            }
        }

        String why = explain(candidates, direct, bestTotal);
        if (bestEnd < 0)
            return (direct < Double.POSITIVE_INFINITY)
                ? new Plan(new ArrayList<>(), direct, why) : null;

        // Walk the port chain back; every step onto a partner port is a hop.
        List<Integer> chain = new ArrayList<>();
        for (int at = bestEnd; at != -1; at = prev[at]) chain.add(at);
        java.util.Collections.reverse(chain);

        List<Hop> hops = new ArrayList<>();
        for (int i = 1; i < chain.size(); i++) {
            int u = chain.get(i - 1), v = chain.get(i);
            if (v != (u ^ 1)) continue;                 // that leg was walking
            hops.add(new Hop(endpointOfPort(usable, u), endpointOfPort(usable, v),
                             segOfPort(usable, u), segOfPort(usable, v),
                             usable.get(u >> 1)));
        }
        return new Plan(hops, bestTotal, why);
    }

    /** Cheapest first, and only the few worth reading. */
    private static String explain(List<String> candidates, double direct, double best) {
        if (candidates.isEmpty())
            return (direct < Double.POSITIVE_INFINITY)
                ? String.format("walking straight there, %.0ft", direct) : "nothing to choose from";
        List<String> sorted = new ArrayList<>(candidates);
        sorted.sort((x, y) -> Double.compare(costIn(x), costIn(y)));
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < sorted.size() && i < 4; i++) {
            if (b.length() > 0) b.append(" | ");
            b.append(sorted.get(i));
        }
        if (sorted.size() > 4) b.append(" | +").append(sorted.size() - 4).append(" more");
        if (direct < Double.POSITIVE_INFINITY)
            b.append(" | straight there ").append(String.format("%.0ft", direct));
        return b.toString();
    }

    private static double costIn(String s) {
        try {
            int eq = s.indexOf('=');
            int br = s.indexOf('[');
            if (eq < 0 || br < 0) return Double.MAX_VALUE;
            return Double.parseDouble(s.substring(eq + 1, br).trim());
        } catch (RuntimeException e) {
            return Double.MAX_VALUE;
        }
    }

    private static String shortRes(String res) {
        int i = res.lastIndexOf('/');
        return (i < 0) ? res : res.substring(i + 1);
    }

    private static Endpoint endpointOfPort(List<Crossing> cs, int port) {
        Crossing c = cs.get(port >> 1);
        return ((port & 1) == 0) ? c.a : c.b;
    }

    private long segOfPort(List<Crossing> cs, int port) {
        Long s = segmentOf(endpointOfPort(cs, port).gridId);
        return (s == null) ? Long.MIN_VALUE : s;
    }

    private Coord posOfPort(List<Crossing> cs, int port) {
        return segmentPos(endpointOfPort(cs, port));
    }

    private static long gridOfPort(List<Crossing> cs, int port) {
        return endpointOfPort(cs, port).gridId;
    }

    // ── Passive recording ────────────────────────────────────────────────────

    private double timer = 0, regionTimer = 0;
    private Endpoint lastAnchor = null;
    private Long lastSeg = null;
    private Long lastGrid = null;
    /** Grids further apart than this weren't walked between — a teleport, or a
     *  sample we missed. One skipped sample is forgivable; a charterstone is not. */
    private static final int WALKED_GRID_GAP = 2;

    /** A level change seen, held while the arrival side's gobs stream in. */
    private Endpoint pendFrom = null, pendTo = null;
    private Coord2d pendAt = null;
    private Long pendSeg = null;
    private boolean pendHome = false;
    private long pendSince = 0;
    /** How long to let the far side load before giving up on finding a
     *  doorway there. A level change is rare; waiting a few seconds for one
     *  costs nothing and is the difference between learning the route and
     *  rejecting it. */
    private static final long ARRIVE_GRACE_MS = 5000;

    /**
     * Watch for level changes and learn them.
     *
     * The signal is the MapFile SEGMENT changing under the player. That is
     * exactly what a level transition is, and unlike the old "grid id changed
     * and the old grid unloaded" heuristic it needs no knowledge of which gobs
     * are portals — so cave mouths, mine holes, ladders between cave levels and
     * house doors are all learned the same way, as is anything added to the game
     * later.
     */
    public void tick(double dt) {
        timer += dt;
        regionTimer += dt;
        if (regionTimer >= REGION_SAVE) {
            regionTimer = 0;
            if (regionsDirty) saveRegions();
        }
        if (timer < SAMPLE) return;
        timer = 0;
        if (gui.map == null || gui.mapfile == null) return;
        noteHearth();

        Gob me = gui.map.player();
        if (me == null) {
            // Mid-transit the player gob is briefly gone. Hold the last known
            // position as the departure side.
            return;
        }

        Endpoint here;
        Long seg;
        try {
            Coord tc = me.rc.floor(MCache.tilesz);
            MCache.Grid g = gui.ui.sess.glob.map.getgridt(tc);
            seg = segmentOf(g.id);
            if (seg == null) return;                       // not mapped yet
            here = new Endpoint(g.id, tc.x - g.ul.x, tc.y - g.ul.y, nearestGobRes(me.rc));
        } catch (Loading l) {
            return;                                        // arrival still streaming
        } catch (RuntimeException e) {
            return;
        }

        // Settle a level change that has been waiting on the far side.
        if (pendTo != null) {
            if (seg.longValue() != pendSeg.longValue()) {
                settle();                          // left again before it settled
            } else {
                if (pendTo.res.isEmpty()) {
                    String r = nearestGobRes(pendAt);
                    if (!r.isEmpty())
                        pendTo = new Endpoint(pendTo.gridId, pendTo.offX, pendTo.offY, r);
                }
                if (!pendTo.res.isEmpty()
                    || System.currentTimeMillis() - pendSince >= ARRIVE_GRACE_MS)
                    settle();
            }
        }

        if (lastSeg != null && lastAnchor != null && seg.longValue() != lastSeg.longValue()) {
            // A recognised doorway at BOTH ends means we walked through
            // something, rather than being put down somewhere. Either end
            // alone is not enough: a teleport that happens to start beside a
            // cave mouth names a real doorway at one end, so it plans
            // beautifully, and then the walk arrives at the far end where no
            // portal has ever been.
            //
            // But the far end cannot be read at the moment of arrival. The
            // grid is there -- that is what is waited on above -- and the gobs
            // standing on it are not, because the server pushes those
            // separately and they land a moment later. Asking right now and
            // believing the answer rejected every real crossing there is:
            // walk into a cave, and the cave mouth you just came out of has
            // not been sent yet.
            //
            // So the transition is held and the far side re-read each sample
            // until a doorway shows up or the grace runs out. Nothing is
            // decided on the strength of a gob that had not arrived.
            pendFrom  = lastAnchor;
            pendTo    = here;
            pendAt    = me.rc;
            pendSeg   = seg;
            pendSince = System.currentTimeMillis();
            // Waiting can only help the arrival side. If this was a hearth
            // trip, or the departure side had no doorway either, there is
            // nothing to wait for.
            pendHome  = consumeHearthTravel();
            if (pendHome || pendFrom.res.isEmpty() || !pendTo.res.isEmpty())
                settle();
        } else if (lastSeg != null && lastGrid != null && lastGrid != here.gridId
                   && walkable(lastGrid, here.gridId)) {
            // Stayed on this level and moved to a neighbouring grid: those two
            // are now known to be walkable to each other, and so is everything
            // either of them was already joined to.
            join(lastGrid, here.gridId);
        }
        touch(here.gridId);
        lastAnchor = here;
        lastSeg = seg;
        lastGrid = here.gridId;
    }

    /**
     * Decide the held level change, now that the far side has had its chance.
     */
    private void settle() {
        Endpoint from = pendFrom, to = pendTo;
        boolean home = pendHome;
        pendFrom = pendTo = null;
        pendAt = null;
        pendSeg = null;
        pendHome = false;
        pendSince = 0;
        if (from == null || to == null) return;
        if (home) {
            gui.msg("Hearth teleport — not recorded as a route.",
                    java.awt.Color.GRAY);
        } else if (!from.res.isEmpty() && !to.res.isEmpty()) {
            record(from, to);
        } else {
            // Say which side was bare. "No doorway at both ends" on its own
            // is the same sentence whether the record was rejected for a good
            // reason or because a gob was late, and telling those apart from
            // the outside was impossible.
            String which = from.res.isEmpty()
                ? (to.res.isEmpty() ? "neither end" : "where you left")
                : "where you arrived";
            gui.msg("Level change with no doorway " + which
                    + " — not recorded as a route.", java.awt.Color.GRAY);
        }
    }

    /**
     * Were these two grids plausibly walked between, or jumped between?
     *
     * Distance in the segment's own grid coordinates settles it: walking crosses
     * into a neighbour, while a charterstone or a hearth lands you anywhere. The
     * distinction matters because a teleport would otherwise weld two genuinely
     * separate regions together and undo the whole point of tracking them.
     */
    /**
     * Did somebody just ask to travel to the hearth?
     *
     * Watched at the SEND, which is the only honest place. The first attempt
     * inferred it from the arrival — standing next to your own hearth fire when
     * the level changed — and that is exactly what walking home through a cave
     * looks like, because the hearth is at home. It suppressed the one route
     * most worth learning.
     *
     * There is nothing to infer. `travel hearth` is a message the client sends,
     * whether the player clicked the button or a bot called act(). Stamping it
     * as it goes out costs one line and cannot be confused with walking.
     *
     * Consumed rather than merely read: one request accounts for exactly one
     * level change. Otherwise a teleport home would go on suppressing every
     * cave mouth walked through for the next minute.
     */
    private static volatile long hearthAskedAt = 0;
    /** Long enough to cover the channel and the arrival, short enough not to
     *  swallow a walk taken afterwards. */
    private static final long HEARTH_WINDOW_MS = 30_000;

    /** Called wherever an act message is sent; free unless it is the one. */
    public static void noteAct(Object[] ad) {
        if (ad == null || ad.length < 2) return;
        if ("travel".equals(String.valueOf(ad[0])) && "hearth".equals(String.valueOf(ad[1])))
            hearthAskedAt = System.currentTimeMillis();
    }

    public static boolean consumeHearthTravel() {
        if (hearthAskedAt == 0
            || System.currentTimeMillis() - hearthAskedAt >= HEARTH_WINDOW_MS) return false;
        hearthAskedAt = 0;
        return true;
    }

    private boolean walkable(long a, long b) {
        Coord sa = gridSc(a), sb = gridSc(b);
        if (sa == null || sb == null) return false;
        return Math.abs(sa.x - sb.x) <= WALKED_GRID_GAP
            && Math.abs(sa.y - sb.y) <= WALKED_GRID_GAP;
    }

    /** A grid's position within its segment, in grids. */
    private Coord gridSc(long gridId) {
        if (gui.mapfile == null || gui.mapfile.file == null) return null;
        MapFile file = gui.mapfile.file;
        try (Locked lk = new Locked(file.lock.readLock())) {
            MapFile.GridInfo info = file.gridinfo.get(gridId);
            return (info == null) ? null : info.sc;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Resource of the nearest actual PORTAL, or "" if there isn't one.
     *
     * Recognised doorways only — recording "whatever gob was nearest" would
     * happily store the barrel beside the cave mouth, and the traveller would
     * then look for a barrel to walk through.
     */
    /**
     * The doorway you are standing at, or "".
     *
     * Asks {@link Portals#nearby}, which resolves a building's DOOR rather than
     * its centre. This used to measure to the gob centre, and a house's centre
     * is nowhere near its door: the offsets in {@code BUILDINGS} run from two
     * tiles for a log cabin to seven for a great hall, against a search radius
     * of three and a half. So everything from a timber house upward reported no
     * doorway on the departure side, and its crossing was refused -- while a log
     * cabin, alone in being small enough, worked and made the rule look sound.
     *
     * The door arithmetic already existed and is used for walking up to one. It
     * simply was not used here, so the two disagreed about where a house is.
     */
    private String nearestGobRes(Coord2d at) {
        List<Portals.Portal> ps = Portals.nearby(gui, at, PORTAL_TILES * MCache.tilesz.x);
        return ps.isEmpty() ? "" : ps.get(0).res;
    }

    // ── Where home is ────────────────────────────────────────────────────────

    /**
     * The hearth fire's ground, learned by seeing one.
     *
     * Not marked and not configured, because it needs neither: the hearth is
     * the one place in the world the character can reach from anywhere, and
     * they walk past it constantly. Every sighting rewrites it, so moving house
     * needs no maintenance. Anchored to a grid id and an offset, like everything
     * else here, because no other coordinate survives a level change.
     */
    private Endpoint hearth = null;
    /** The hearth fire, as the framework names it. Known, not guessed. */
    private static final String HEARTH_RES = "gfx/terobjs/pow";
    /** Only a hearth this close counts as ours to travel to. */
    private static final double HEARTH_TILES = 24;

    private void noteHearth() {
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null || me.rc == null) return;
        Gob best = null;
        double bestD = HEARTH_TILES * MCache.tilesz.x;
        try {
            for (Gob g : haven.Utils.getAllGobs(gui)) {
                haven.Resource res = g.getres();
                // A fireplace shares this resource. Learning one as home
                // would aim every hearth shortcut at the kitchen.
                if (res == null || !HEARTH_RES.equals(res.name)) continue;
                if (!haven.automated.bot.Gobs.isHearth(g)) continue;
                if (g.rc == null) continue;
                double d = g.rc.dist(me.rc);
                if (d < bestD) { bestD = d; best = g; }
            }
        } catch (RuntimeException e) {
            return;
        }
        if (best == null) return;
        try {
            Coord tc = best.rc.floor(MCache.tilesz);
            MCache.Grid g = gui.ui.sess.glob.map.getgridt(tc);
            Endpoint now = new Endpoint(g.id, tc.x - g.ul.x, tc.y - g.ul.y, HEARTH_RES);
            synchronized (this) {
                if (hearth != null && hearth.sameSpot(now)) return;
                hearth = now;
            }
            save();
        } catch (RuntimeException e) {       // includes Loading
        }
    }

    /**
     * Where the hearth is, as somewhere a route can be planned to.
     *
     * Null when no hearth has been seen yet, or when its grid has never been
     * mapped — both of which mean "cannot say", and cannot-say has to be a
     * refusal for any caller deciding whether to spend a teleport on it.
     */
    public synchronized Place hearthPlace() {
        if (hearth == null) return null;
        return placeOf(hearth.gridId, hearth.offX, hearth.offY);
    }

    /**
     * Where the hearth fire is on the level we are standing on, or null.
     *
     * For telling the character's own hearth from anything else that shares its
     * resource. Null when it is on another level — which is the right answer:
     * a hearth somewhere else cannot be the thing in front of us.
     */
    public synchronized Coord2d hearthAt() {
        return (hearth == null) ? null : resolve(hearth);
    }

    /**
     * What a route between two places would cost, without walking any of it.
     *
     * The planner's own estimate, so a decision made on this number and the trip
     * that follows it cannot disagree about which way is shorter.
     *
     * @return null when no route is known, which is not the same as a long one.
     */
    public synchronized Double estimate(Place from, Place to) {
        if (from == null || to == null) return null;
        Plan p = plan(from, to, new HashSet<>(), true);
        return (p == null) ? null : p.cost;
    }

    /** Remember a crossing. Deduped, and saved immediately. */
    public synchronized void record(Endpoint a, Endpoint b) {
        for (Crossing c : crossings) {
            if (c.links(a, b)) return;
        }
        crossings.add(new Crossing(a, b));
        save();
        gui.msg("Learned a route: " + a + "  <->  " + b
                + "  (" + crossings.size() + " known)", java.awt.Color.WHITE);
    }

    /**
     * Strike a crossing off for good.
     *
     * For a record that has been <em>disproved</em>, which is a much stronger
     * thing than one that failed: the character stood on the recorded spot, the
     * map around it was loaded, and there was no doorway of any kind there. A
     * record like that is not a route having a bad day, it is a route that does
     * not exist — and left in the graph it is chosen again on the next trip,
     * because the planner has no way to know it has already cost two hundred
     * tiles of walking once today.
     *
     * Banning it for the trip is what happened before, and that is why the same
     * walk was repeated every run.
     *
     * @return true if something was actually removed.
     */
    public synchronized boolean forget(Crossing c) {
        if (c == null) return false;
        boolean gone = crossings.removeIf(x -> x.links(c.a, c.b));
        if (gone) {
            save();
            gui.msg("Forgot a route that isn't there: " + c.a + "  <->  " + c.b
                    + "  (" + crossings.size() + " left)", java.awt.Color.YELLOW);
        }
        return gone;
    }

    /**
     * Was this endpoint's own grid loaded, or is its position a guess?
     *
     * The distinction FRAMEWORK.md draws for {@code Anchor.gridHere}, and it
     * matters most here. A loaded grid gives the exact spot. Otherwise the
     * position is inferred through the saved map's segment coordinates, and a
     * segment merge shifts those wholesale — so an inferred spot can be a
     * confident answer about ground the doorway has never been anywhere near.
     *
     * Anything that judges a record by what it finds when it gets there has to
     * ask this first, or it will strike off a perfectly good doorway because it
     * walked to the wrong place to look for it.
     */
    public synchronized boolean exactly(Endpoint e) {
        if (e == null) return false;
        try {
            for (MCache.Grid g : gui.ui.sess.glob.map.loadedGrids())
                if (g.id == e.gridId) return true;
        } catch (RuntimeException ex) {
        }
        return false;
    }

    // ── Persistence ──────────────────────────────────────────────────────────
    // v2 keeps v1's field positions so the older reader still understands the
    // first seven columns; the resource names are appended, not interleaved.
    //   v2|gridA|offAx|offAy|gridB|offBx|offBy|resA|resB

    private void load() {
        File f = BotAreaManager.dataFile(FILE);
        if (!f.exists()) return;
        try {
            for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] p = line.split("\\|");
                if (p.length >= 4 && p[0].equals("hearth")) {
                    try {
                        hearth = new Endpoint(Long.parseLong(p[1]),
                                              Integer.parseInt(p[2]),
                                              Integer.parseInt(p[3]), HEARTH_RES);
                    } catch (NumberFormatException ignored) {
                    }
                    continue;
                }
                if (p.length < 7) continue;
                if (!p[0].equals("v1") && !p[0].equals("v2")) continue;
                try {
                    String ra = (p.length > 7) ? p[7] : "";
                    String rb = (p.length > 8) ? p[8] : "";
                    Endpoint a = new Endpoint(Long.parseLong(p[1]),
                        Integer.parseInt(p[2]), Integer.parseInt(p[3]), ra);
                    Endpoint b = new Endpoint(Long.parseLong(p[4]),
                        Integer.parseInt(p[5]), Integer.parseInt(p[6]), rb);
                    boolean known = false;
                    for (Crossing c : crossings)
                        if (c.links(a, b)) { known = true; break; }
                    if (!known) crossings.add(new Crossing(a, b));
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (Exception e) {
            gui.error("Failed to load world crossings: " + e.getMessage());
        }
    }

    public synchronized void save() {
        File file = BotAreaManager.dataFile(FILE);
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            w.write("# Hurricane world crossings.\n");
            w.write("# v2|gridA|offAx|offAy|gridB|offBx|offBy|resA|resB\n");
            w.write("# hearth|grid|offX|offY\n");
            // Its own line type rather than squeezed into the crossing format,
            // so a reader that predates it skips the line instead of parsing a
            // route out of it.
            if (hearth != null)
                w.write("hearth|" + hearth.gridId + "|" + hearth.offX + "|"
                        + hearth.offY + "\n");
            for (Crossing c : crossings) {
                w.write("v2|" + c.a.gridId + "|" + c.a.offX + "|" + c.a.offY
                    + "|" + c.b.gridId + "|" + c.b.offX + "|" + c.b.offY
                    + "|" + c.a.res + "|" + c.b.res + "\n");
            }
        } catch (Exception e) {
            gui.error("Failed to save world crossings: " + e.getMessage());
        }
    }

    // Regions: one "gridId|rootId" line per grid ever stood in. Writing the
    // compressed root rather than the walked pairs keeps the file one line per
    // grid, and re-joining each grid to its root on load rebuilds the same
    // partition.

    private synchronized void loadRegions() {
        File f = BotAreaManager.dataFile(REGION_FILE);
        if (!f.exists()) return;
        try {
            for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] p = line.split("\\|");
                if (p.length < 2) continue;
                try {
                    join(Long.parseLong(p[0]), Long.parseLong(p[1]));
                } catch (NumberFormatException ignored) {
                }
            }
            regionsDirty = false;
        } catch (Exception e) {
            gui.error("Failed to load walkable regions: " + e.getMessage());
        }
    }

    public synchronized void saveRegions() {
        File file = BotAreaManager.dataFile(REGION_FILE);
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            w.write("# Hurricane walkable regions: gridId|regionId.\n");
            w.write("# Learned by walking; grids in the same region can be walked between.\n");
            for (Long g : new ArrayList<>(region.keySet()))
                w.write(g + "|" + root(g) + "\n");
            regionsDirty = false;
        } catch (Exception e) {
            gui.error("Failed to save walkable regions: " + e.getMessage());
        }
    }

    // ── Reporting ────────────────────────────────────────────────────────────

    /** Human-readable summary of what's known, for the test UI. */
    public synchronized String summary() {
        Set<Long> segs = new HashSet<>();
        int placed = 0;
        for (Crossing c : crossings) {
            Long sa = segmentOf(c.a.gridId), sb = segmentOf(c.b.gridId);
            if (sa != null) segs.add(sa);
            if (sb != null) segs.add(sb);
            if (sa != null && sb != null) placed++;
        }
        Long cur = currentSegment();
        Set<Long> roots = new HashSet<>();
        for (Long g : new ArrayList<>(region.keySet())) roots.add(root(g));
        return crossings.size() + " crossing(s) linking " + segs.size() + " level(s); "
            + placed + " fully placed; " + region.size() + " grid(s) in "
            + roots.size() + " walkable region(s)"
            + (cur == null ? "" : "; here = segment " + cur);
    }

    private static Coord2d tileCentre(Coord tc) {
        return new Coord2d((tc.x + 0.5) * MCache.tilesz.x, (tc.y + 0.5) * MCache.tilesz.y);
    }
}
