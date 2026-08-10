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

        Plan(List<Hop> hops, double cost) { this.hops = hops; this.cost = cost; }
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
        if (gridA == gridB) return true;
        if (!region.containsKey(gridA) || !region.containsKey(gridB)) return true;
        return root(gridA) == root(gridB);
    }

    /** Estimated cost of walking between two points on one level. */
    private double walkCost(long seg, Coord from, long fromGrid, Coord to, long toGrid) {
        double c = from.dist(to) * travelFactor(seg);
        if (!connected(fromGrid, toGrid)) c += disconnectedCost;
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
                double total = du + walkCost(to.seg, posOfPort(usable, u),
                                             gridOfPort(usable, u), to.pos, to.gridId);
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

        if (bestEnd < 0)
            return (direct < Double.POSITIVE_INFINITY) ? new Plan(new ArrayList<>(), direct) : null;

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
        return new Plan(hops, bestTotal);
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

        if (lastSeg != null && lastAnchor != null && seg.longValue() != lastSeg.longValue()) {
            // A gob at BOTH ends means we walked through something. Without one
            // it's most likely a hearth teleport, which is not a route anyone
            // can retrace on foot.
            if (!lastAnchor.res.isEmpty() || !here.res.isEmpty())
                record(lastAnchor, here);
            else
                gui.msg("Level change with no portal nearby — not recorded as a route.",
                        java.awt.Color.GRAY);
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
     * Were these two grids plausibly walked between, or jumped between?
     *
     * Distance in the segment's own grid coordinates settles it: walking crosses
     * into a neighbour, while a charterstone or a hearth lands you anywhere. The
     * distinction matters because a teleport would otherwise weld two genuinely
     * separate regions together and undo the whole point of tracking them.
     */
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
    private String nearestGobRes(Coord2d at) {
        double best = PORTAL_TILES * MCache.tilesz.x;
        String name = "";
        long self = gui.map.plgob;
        for (Gob g : Utils.getAllGobs(gui)) {
            if (g.id == self) continue;
            double d = g.rc.dist(at);
            if (d >= best) continue;
            try {
                Resource res = g.getres();
                if (res == null || res.name == null) continue;
                if (!Portals.isPortalRes(res.name)) continue;
                best = d;
                name = res.name;
            } catch (Loading l) {
            }
        }
        return name;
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
