package haven.automated.movement;

import haven.Coord;
import haven.Coord2d;
import haven.Gob;
import haven.Loading;
import haven.MCache;
import haven.Resource;
import haven.automated.helpers.HitBoxes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The world's collision geometry as it actually is: polygons, in world units.
 *
 * Nothing in this game moves on a grid. A click sends the character along a
 * straight line and they stop when a hitbox says so, and those hitboxes are
 * arbitrary convex-ish polygons at arbitrary angles — the outlines the hitbox
 * overlay draws. Every grid laid over that is a lossy copy: a cell is either
 * blocked or not, so a gap narrower than a cell vanishes, a wall thinner than a
 * cell either swells to fill one or disappears, and a route that needed to pass
 * eleven units from a post gets quantised to whatever the cell centres allow.
 *
 * For a character three units wide that mostly does not matter. For a cart on a
 * leash, threading between a fence and another cart, it is the whole problem.
 * So this keeps the polygons, and the planner works in the same continuous space
 * the game does — straight segments, tested against real edges at real
 * distances.
 */
public class Obstacles {
    /** One collision polygon, already rotated and placed in the world. */
    public static final class Poly {
        public final double[] xs, ys;
        /** Bounding circle, for cheap rejection before any edge maths. */
        public final double cx, cy, r;
        public final long gobId;

        Poly(double[] xs, double[] ys, long gobId) {
            this.xs = xs; this.ys = ys; this.gobId = gobId;
            double sx = 0, sy = 0;
            for (int i = 0; i < xs.length; i++) { sx += xs[i]; sy += ys[i]; }
            this.cx = sx / xs.length;
            this.cy = sy / ys.length;
            double m = 0;
            for (int i = 0; i < xs.length; i++)
                m = Math.max(m, Math.hypot(xs[i] - cx, ys[i] - cy));
            this.r = m;
        }

        /** Shortest distance from this polygon's boundary to a point. Negative
         *  is not distinguished from zero — inside is simply zero. */
        public double dist(double px, double py) {
            if (contains(px, py)) return 0;
            double best = Double.MAX_VALUE;
            for (int i = 0; i < xs.length; i++) {
                int j = (i + 1) % xs.length;
                best = Math.min(best, ptSeg(px, py, xs[i], ys[i], xs[j], ys[j]));
            }
            return best;
        }

        /** Shortest distance from this polygon to a line segment. */
        public double dist(double ax, double ay, double bx, double by) {
            if (contains(ax, ay) || contains(bx, by)) return 0;
            double best = Double.MAX_VALUE;
            for (int i = 0; i < xs.length; i++) {
                int j = (i + 1) % xs.length;
                double d = segSeg(ax, ay, bx, by, xs[i], ys[i], xs[j], ys[j]);
                if (d <= 0) return 0;
                best = Math.min(best, d);
            }
            return best;
        }

        public boolean contains(double px, double py) {
            boolean in = false;
            for (int i = 0, j = xs.length - 1; i < xs.length; j = i++) {
                if (((ys[i] > py) != (ys[j] > py))
                    && (px < (xs[j] - xs[i]) * (py - ys[i]) / (ys[j] - ys[i]) + xs[i]))
                    in = !in;
            }
            return in;
        }
    }

    /**
     * Every solid polygon within {@code radius}, placed in the world.
     *
     * Same source and the same open-gate handling as {@link Nav}, so the two
     * cannot disagree about what is solid.
     */
    /**
     * How big a kind of thing is, as the pathfinder understands it.
     *
     * The same source everything else collides against — the cached collision
     * boxes, read through the same shared reader — so a bot packing objects on
     * the ground and a walker routing between them agree about their size. Any
     * other measurement is a second opinion, and a second opinion here means
     * logs stacked at a spacing nothing else believes in.
     *
     * @return half-extents in the object's own frame, or null if nothing is
     *         known about it yet.
     */
    /**
     * A footprint: where it sits relative to its object, and how big it is.
     *
     * Both halves are needed and only one was being kept. A collision box is not
     * obliged to be centred on the thing that owns it — plenty run from zero to
     * their own length — so a size without an offset describes a box of the
     * right dimensions in the wrong place, out by half its own length. Every
     * consequence of that looks like a different bug: outlines that do not match
     * what the client draws, packing that leaves holes, a parking test that
     * cannot find room in an empty field.
     */
    public static final class Box {
        /** Middle of the box in the object's own frame. */
        public final Coord2d off;
        /** Half its width and height, in the same frame. */
        public final Coord2d half;

        public Box(Coord2d off, Coord2d half) { this.off = off; this.half = half; }

        /** Where the middle of it actually is, for an object placed here. */
        public Coord2d at(Coord2d gobPos, double ang) {
            double c = Math.cos(ang), s = Math.sin(ang);
            return new Coord2d(gobPos.x + (off.x * c) - (off.y * s),
                               gobPos.y + (off.x * s) + (off.y * c));
        }

        /** Where the OBJECT must go for its middle to land here — the inverse,
         *  and the one a placement needs, since a placement positions the
         *  object and we care where its box ends up. */
        public Coord2d place(Coord2d boxCentre, double ang) {
            double c = Math.cos(ang), s = Math.sin(ang);
            return new Coord2d(boxCentre.x - ((off.x * c) - (off.y * s)),
                               boxCentre.y - ((off.x * s) + (off.y * c)));
        }
    }

    /** The full footprint, read from the layers the client draws. */
    public static Box boxOf(Gob g) {
        double[] b = spanOf(g);
        if (b == null) return null;
        return new Box(new Coord2d((b[0] + b[1]) / 2, (b[2] + b[3]) / 2),
                       new Coord2d((b[1] - b[0]) / 2, (b[3] - b[2]) / 2));
    }

    /**
     * How big a thing is — read from the same layers the client draws.
     *
     * This is the box Shift+B outlines, and it is arrived at the same way
     * {@code HidingBox} arrives at it: the negative-space layer and the obstacle
     * polygons, off the gob's own resource, following the render link when the
     * geometry lives on a linked mesh rather than on the gob's resource itself.
     * That last part is not a detail — plenty of objects carry no collision
     * layer of their own and every reader that forgets to follow the link finds
     * nothing and calls it unknown.
     *
     * Which is what kept happening. The cached box map is populated from gobs as
     * they are met and consulted by name; asked about something not yet in it,
     * it answers nothing, and callers turned nothing into a guess. A guess is
     * never right and is not even wrong in a fixed direction, so a log packed by
     * one is packed at a size nobody else in the client believes in. Read the
     * layers and there is nothing to guess.
     *
     * @return half-extents in the object's own frame, or null while the
     *         resource is still loading — never an invented number.
     */
    public static Coord2d halfExtentOf(Gob g) {
        double[] b = spanOf(g);
        if (b == null) return null;
        return new Coord2d((b[1] - b[0]) / 2, (b[3] - b[2]) / 2);
    }

    /** {minX, maxX, minY, maxY} of everything solid about this object. */
    private static double[] spanOf(Gob g) {
        if (g == null) return null;
        try {
            Resource res = g.getres();
            if (res == null) return null;
            // The collision geometry may live on a linked mesh.
            for (haven.RenderLink.Res link : res.layers(haven.RenderLink.Res.class)) {
                if (link.l instanceof haven.RenderLink.MeshMat) {
                    Resource linked = ((haven.RenderLink.MeshMat) link.l).mesh.get();
                    if (linked != null) { res = linked; break; }
                }
            }
            double lox = Double.MAX_VALUE, loy = Double.MAX_VALUE;
            double hix = -Double.MAX_VALUE, hiy = -Double.MAX_VALUE;
            boolean any = false;
            for (Resource.Neg neg : res.layers(Resource.Neg.class)) {
                if (neg == null || neg.ac == null || neg.bc == null) continue;
                lox = Math.min(lox, Math.min(neg.ac.x, neg.bc.x));
                hix = Math.max(hix, Math.max(neg.ac.x, neg.bc.x));
                loy = Math.min(loy, Math.min(neg.ac.y, neg.bc.y));
                hiy = Math.max(hiy, Math.max(neg.ac.y, neg.bc.y));
                any = true;
            }
            for (Resource.Obstacle ob : res.layers(Resource.Obstacle.class)) {
                if (ob == null || ob.p == null || "build".equals(ob.id)) continue;
                for (Coord2d[] poly : ob.p) {
                    if (poly == null) continue;
                    for (Coord2d c : poly) {
                        lox = Math.min(lox, c.x); hix = Math.max(hix, c.x);
                        loy = Math.min(loy, c.y); hiy = Math.max(hiy, c.y);
                        any = true;
                    }
                }
            }
            if (!any || hix <= lox || hiy <= loy) return null;
            return new double[]{lox, hix, loy, hiy};
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    public static Coord2d halfExtentOf(String rn) {
        if (rn == null) return null;
        HitBoxes.CollisionBoxSecondary[] boxes = HitBoxes.collisionBoxMap.get(rn);
        if (boxes == null) return null;
        double lox = Double.MAX_VALUE, loy = Double.MAX_VALUE;
        double hix = -Double.MAX_VALUE, hiy = -Double.MAX_VALUE;
        boolean any = false;
        for (HitBoxes.CollisionBoxSecondary box : boxes) {
            if (box == null || box.coords == null) continue;
            Coord2d[] shape = Nav.shapeOf(box.coords);
            if (shape == null) continue;
            for (Coord2d c : shape) {
                lox = Math.min(lox, c.x); hix = Math.max(hix, c.x);
                loy = Math.min(loy, c.y); hiy = Math.max(hiy, c.y);
                any = true;
            }
        }
        if (!any || hix <= lox || hiy <= loy) return null;
        return new Coord2d((hix - lox) / 2, (hiy - loy) / 2);
    }

    public static List<Poly> near(List<Gob> gobs, Coord2d centre, double radius,
                                  long selfId, Set<Long> ignore) {
        List<Poly> out = new ArrayList<>();
        if (gobs == null) return out;
        for (Gob gob : gobs) {
            if (gob.id == selfId) continue;
            if (ignore != null && ignore.contains(gob.id)) continue;
            Coord2d gc = gob.rc;
            if (gc == null || gc.dist(centre) > radius) continue;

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
            Boolean live = Nav.liveHitable(gob, rn);
            boolean force = !Nav.anyHitable(boxes) && Nav.solidWhenNothingIs(rn);
            double c = Math.cos(gob.a), s = Math.sin(gob.a);
            for (HitBoxes.CollisionBoxSecondary box : boxes) {
                boolean hit = (live != null) ? live : (box.hitAble || force);
                if (!hit) continue;
                // Through the shared reader. Taking the vertex list at face
                // value drops every rectangle stored as a min/max pair — which
                // is most of them — and traces the rest as bowties.
                Coord2d[] shape = Nav.shapeOf(box.coords);
                if (shape == null) continue;
                int n = shape.length;
                double[] xs = new double[n], ys = new double[n];
                for (int i = 0; i < n; i++) {
                    Coord2d p = shape[i];
                    xs[i] = gc.x + p.x * c - p.y * s;
                    ys[i] = gc.y + p.x * s + p.y * c;
                }
                out.add(new Poly(xs, ys, gob.id));
            }
        }
        return out;
    }

    /**
     * The polygons, in a uniform grid, so a question about one line does not
     * cost a walk through every wall in sight.
     *
     * Scanning the whole list per query is fine once and ruinous a million
     * times, and a visibility search asks a million times: every candidate run
     * against every polygon, then the load's outline sampled along every run
     * that survives. Left flat, a single replan took seconds — which the walker
     * spends standing still, because the search runs where the steering does.
     *
     * Bucketing by position turns each query into a look at the handful of
     * polygons that could possibly be near the line. Same answers, same
     * geometry; the only thing that changes is how many polygons get asked.
     */
    public static final class Field {
        /** Bucket size. Two tiles: small enough that a bucket holds few
         *  polygons, large enough that a long run crosses few buckets. */
        private static final double CELL = 2 * MCache.tilesz.x;

        /** Distance between ground samples along a run. Comfortably under a tile,
         *  so a one-tile wall cannot be stepped over between two samples. */
        private static final double GROUND_STEP = 3.0;

        private final List<Poly> polys;
        /**
         * Buckets, as a plain array over the ground they cover.
         *
         * A hash map keyed on a packed long boxes that long on every single
         * lookup — and a run twenty tiles long spans a hundred buckets, so a
         * query that touches a handful of polygons pays for a hundred boxed keys
         * and a hundred hashes first. Two hundred thousand of those a search is
         * the bill nothing else explains: rasterising the terrain changed
         * nothing and neither did dropping the per-query arrays, because the
         * cost was never in either of them.
         *
         * The polygons are all known when the field is built, so their extent is
         * known, so the buckets can simply be an array with the cell index
         * computed. No key, no hash, no box.
         */
        private final int[][] grid;
        private final int bx0, by0, bw, bh;
        /**
         * Reused across queries so a lookup allocates nothing — per thread.
         *
         * One array between all callers is fine until two of them are asking at
         * once, which is exactly what this field is for: the worker searches it
         * while the follower checks its next step against it. Sharing the marks
         * then lets one query mark a polygon as already-seen for the other, and
         * the other quietly skips it — an obstacle that does not exist for the
         * length of one test, which is all it takes to plan a run through a wall.
         */
        private final ThreadLocal<int[]> mark;
        private final ThreadLocal<int[]> stamp =
            ThreadLocal.withInitial(() -> new int[1]);
        private final ThreadLocal<int[]> found;

        private MCache mc = null;
        private boolean avoidWet = false, noCliffs = false;
        private List<Coord2d> mouths = null;
        private double mouthR = 0;

        /**
         * Also mind the ground.
         *
         * Gobs are only half of what stops you. Cave wall, water and the void
         * are tiles, and a route built purely from hitboxes runs through solid
         * rock without a murmur — there is no polygon there to object. The
         * hitbox overlay does not draw terrain either, which is exactly why a
         * route into a cliff face can look perfectly reasonable on screen.
         */
        public Field terrain(MCache mc, boolean avoidWet, boolean noCliffs) {
            this.mc = mc;
            this.avoidWet = avoidWet;
            this.noCliffs = noCliffs;
            return this;
        }

        /**
         * The ground, rasterised.
         *
         * Every candidate run asks whether the tiles under it are walkable, and
         * asking meant a map lookup, a tileset dereference and a string test per
         * sample — plus four cliff-edge height comparisons — every three world
         * units, down three parallel lines. Seventy-odd samples a line, two
         * hundred a run, a hundred thousand runs a search: twenty microseconds
         * an edge, and the entire search budget spent re-deriving the same few
         * thousand tiles over and over.
         *
         * The tiles do not change while a search runs. Read once into three bits
         * apiece — walkable, north edge breaks, west edge breaks — the same
         * question is an array index, and what was the whole cost becomes
         * nothing. Built eagerly and never written again, so the worker and the
         * follower can both read it.
         *
         * Outside the window the live path still answers, so this is an
         * accelerator and not a boundary: nothing is refused for being off the
         * edge of it.
         */
        private int gx0, gy0, gw, gh;
        private volatile byte[] ground;
        private static final int PASS = 1, HORIZ = 2, VERT = 4;

        public Field within(Coord2d centre, double radius) {
            if (mc == null || ground != null) return this;
            Coord c0 = centre.sub(radius, radius).floor(MCache.tilesz);
            Coord c1 = centre.add(radius, radius).floor(MCache.tilesz);
            gx0 = c0.x - 1; gy0 = c0.y - 1;
            gw = (c1.x - c0.x) + 3; gh = (c1.y - c0.y) + 3;
            if ((long) gw * gh > 400_000) { ground = null; return this; }
            byte[] g = new byte[gw * gh];

            // Edges first: whether a tile is itself cliff is a question about
            // its four edges, so the edges have to exist before it can be asked.
            for (int y = 0; y < gh; y++)
                for (int x = 0; x < gw; x++) {
                    Coord tc = new Coord(gx0 + x, gy0 + y);
                    int f = 0;
                    try {
                        if (Cliffs.horiz(mc, tc)) f |= HORIZ;
                        if (Cliffs.vert(mc, tc)) f |= VERT;
                    } catch (RuntimeException e) {      // includes Loading
                    }
                    g[(y * gw) + x] = (byte) f;
                }
            for (int y = 0; y + 1 < gh; y++)
                for (int x = 0; x + 1 < gw; x++) {
                    Coord tc = new Coord(gx0 + x, gy0 + y);
                    boolean ridge = ((g[(y * gw) + x] & (HORIZ | VERT)) != 0)
                        || ((g[((y + 1) * gw) + x] & HORIZ) != 0)
                        || ((g[(y * gw) + x + 1] & VERT) != 0);
                    if (walkable(tc, ridge)) g[(y * gw) + x] |= PASS;
                }
            ground = g;
            return this;
        }

        private int at(Coord tc) {
            byte[] g = ground;
            if (g == null) return -1;
            // The outermost ring exists only so the tiles inside it can ask
            // about their own edges; it was never given a walkability of its
            // own, so answering from it would report a blocked ring around
            // perfectly good ground. Fall through to the live path there.
            int x = tc.x - gx0, y = tc.y - gy0;
            if (x < 1 || y < 1 || x + 1 >= gw || y + 1 >= gh) return -1;
            return g[(y * gw) + x];
        }

        Field(List<Poly> polys) {
            this.polys = polys;
            final int n = polys.size();
            this.mark = ThreadLocal.withInitial(() -> new int[n]);
            this.found = ThreadLocal.withInitial(() -> new int[n]);

            int lox = Integer.MAX_VALUE, loy = Integer.MAX_VALUE;
            int hix = Integer.MIN_VALUE, hiy = Integer.MIN_VALUE;
            for (Poly p : polys) {
                lox = Math.min(lox, cell(p.cx - p.r)); hix = Math.max(hix, cell(p.cx + p.r));
                loy = Math.min(loy, cell(p.cy - p.r)); hiy = Math.max(hiy, cell(p.cy + p.r));
            }
            if (polys.isEmpty()) { lox = loy = 0; hix = hiy = -1; }
            bx0 = lox; by0 = loy;
            bw = Math.max(0, (hix - lox) + 1);
            bh = Math.max(0, (hiy - loy) + 1);
            this.grid = new int[bw * bh][];

            Map<Integer, List<Integer>> build = new HashMap<>();
            for (int i = 0; i < polys.size(); i++) {
                Poly p = polys.get(i);
                int x0 = cell(p.cx - p.r), x1 = cell(p.cx + p.r);
                int y0 = cell(p.cy - p.r), y1 = cell(p.cy + p.r);
                for (int y = y0; y <= y1; y++)
                    for (int x = x0; x <= x1; x++)
                        build.computeIfAbsent(((y - by0) * bw) + (x - bx0),
                                              k -> new ArrayList<>()).add(i);
            }
            for (Map.Entry<Integer, List<Integer>> e : build.entrySet()) {
                int[] a = new int[e.getValue().size()];
                for (int i = 0; i < a.length; i++) a[i] = e.getValue().get(i);
                grid[e.getKey()] = a;
            }
        }

        public List<Poly> polys() { return polys; }
        public int size() { return polys.size(); }

        private static int cell(double v) { return (int) Math.floor(v / CELL); }

        /** Indices worth testing against this box, without duplicates. */
        /**
         * Which polygons could possibly matter here, into a scratch buffer.
         *
         * It used to hand back a fresh array, and then a trimmed copy of it —
         * two allocations the size of the whole obstacle set, per query. A
         * search runs two hundred thousand of these, so at four hundred
         * obstacles that is six hundred megabytes of garbage produced to answer
         * questions that touch a handful of polygons each. The collector was
         * doing more work than the geometry.
         *
         * The buffer is per-thread and reused, like the marks beside it, and the
         * count comes back instead of an array. Same polygons, same answers.
         */
        private int candidates(double minX, double minY, double maxX, double maxY) {
            int[] mark = this.mark.get();
            int[] st = this.stamp.get();
            int stamp = ++st[0];
            int[] out = this.found.get();
            int n = 0;
            // Clipped to where the buckets actually are, so a run across empty
            // ground walks no cells at all rather than a hundred absent ones.
            int x0 = Math.max(bx0, cell(minX)), x1 = Math.min(bx0 + bw - 1, cell(maxX));
            int y0 = Math.max(by0, cell(minY)), y1 = Math.min(by0 + bh - 1, cell(maxY));
            for (int y = y0; y <= y1; y++) {
                int row = (y - by0) * bw;
                for (int x = x0; x <= x1; x++) {
                    int[] bucket = grid[row + (x - bx0)];
                    if (bucket == null) continue;
                    for (int i : bucket) {
                        if (mark[i] == stamp) continue;
                        mark[i] = stamp;
                        out[n++] = i;
                    }
                }
            }
            return n;
        }

        /**
         * Is the straight run from a to b clear by at least {@code clearance}?
         *
         * The comparison is {@code <=} rather than {@code <} so that a clearance
         * of zero means what it reads as — touching is a collision. With a
         * strict comparison, zero clearance asks for a distance below zero,
         * which no distance can be, and the test silently passes everything.
         */
        public boolean segClear(Coord2d a, Coord2d b, double clearance) {
            return segClearOf(a, b, clearance) && groundOk(a, b, clearance);
        }

        /**
         * Obstacles only — the ground is somebody else's question.
         *
         * Terrain is tiled at eleven units and says where a body may BE, not
         * which tiles its outline may hang over. A cart is sixteen units long;
         * park one anywhere near a wall, a cliff or a waterline and some corner
         * of it overhangs a tile nothing may stand on, which is ordinary and
         * happens constantly. Testing the outline against terrain therefore
         * condemns the load wherever it goes near an edge — and since the test
         * travels with the load, it condemns it for the whole run, in every
         * direction. Eleven runs offered, eleven refused.
         *
         * Where the load may be is settled by testing its centre line, which is
         * done where the run itself is checked.
         */
        public boolean segClearOf(Coord2d a, Coord2d b, double clearance) {
            int cn = candidates(Math.min(a.x, b.x) - clearance, Math.min(a.y, b.y) - clearance,
                                Math.max(a.x, b.x) + clearance, Math.max(a.y, b.y) + clearance);
            int[] hit = found.get();
            for (int k = 0; k < cn; k++) {
                if (polys.get(hit[k]).dist(a.x, a.y, b.x, b.y) <= clearance) return false;
            }
            return true;
        }

        public boolean groundOk(Coord2d a, Coord2d b) {
            return groundOk(a, b, 0);
        }

        /**
         * Walkable ground the whole way, and no ridge crossed if we may not.
         *
         * Sampled as a CORRIDOR, not a line. A body has width, and a line down
         * the middle of it can run a hair from a cliff edge and report clear —
         * which is precisely the route that looks like cutting a corner neatly
         * and ends with the character wedged against the drop. Checking the
         * sides as well costs two more samples and asks the question the walk
         * will actually pose.
         */
        public boolean groundOk(Coord2d a, Coord2d b, double clearance) {
            if (mc == null) return true;
            if (!lineOk(a, b)) return false;
            if (clearance <= 0) return true;
            Coord2d d = b.sub(a);
            if (d.abs() < 1e-9) return true;
            Coord2d side = new Coord2d(-d.y, d.x).mul(clearance / d.abs());
            return lineOk(a.add(side), b.add(side))
                && lineOk(a.sub(side), b.sub(side));
        }

        /**
         * Walk the ground under a run, in numbers rather than objects.
         *
         * This is the innermost loop of the whole system and it was built out of
         * allocations: a subtraction, a scale and an addition to get each sample
         * point, and a floor to get its tile — four objects, seventy-four times a
         * line, three lines a run, two hundred thousand runs a search. Something
         * near two hundred million short-lived objects to answer a question that
         * is three array reads.
         *
         * Rasterising the tiles removed the map lookups and the throughput did
         * not move, which was the clue: the lookups had never been the cost. The
         * arithmetic is identical here, sample for sample and tile for tile —
         * only nothing is built to hold it.
         */
        private boolean lineOk(Coord2d a, Coord2d b) {
            double dx = b.x - a.x, dy = b.y - a.y;
            int steps = Math.max(1, (int) Math.ceil(Math.sqrt((dx * dx) + (dy * dy))
                                                    / GROUND_STEP));
            int px = 0, py = 0;
            boolean had = false;
            for (int i = 0; i <= steps; i++) {
                double f = (double) i / steps;
                int tx = (int) Math.floor((a.x + (dx * f)) / MCache.tilesz.x);
                int ty = (int) Math.floor((a.y + (dy * f)) / MCache.tilesz.y);
                if (had && tx == px && ty == py) continue;
                if (!passableAt(tx, ty)) return false;
                if (noCliffs && had && cliffAt(px, py, tx, ty)) return false;
                px = tx; py = ty; had = true;
            }
            return true;
        }

        /** Raster first, and only build a Coord for the slow path behind it. */
        private boolean passableAt(int tx, int ty) {
            byte[] g = ground;
            if (g != null) {
                int x = tx - gx0, y = ty - gy0;
                if (x >= 1 && y >= 1 && (x + 1) < gw && (y + 1) < gh)
                    return (g[(y * gw) + x] & PASS) != 0;
            }
            return passable(new Coord(tx, ty));
        }

        private boolean cliffAt(int ax, int ay, int bx, int by) {
            byte[] g = ground;
            if (g != null) {
                int ex = bx - ax, ey = by - ay;
                if (ex == 1 && ey == 0) return edgeAt(g, bx, by, VERT);
                if (ex == -1 && ey == 0) return edgeAt(g, ax, ay, VERT);
                if (ex == 0 && ey == 1) return edgeAt(g, bx, by, HORIZ);
                if (ex == 0 && ey == -1) return edgeAt(g, ax, ay, HORIZ);
                if (ex != 0 && ey != 0)
                    return cliffAt(ax, ay, bx, ay) || cliffAt(ax, ay, ax, by)
                        || cliffAt(bx, ay, bx, by) || cliffAt(ax, by, bx, by);
                return false;
            }
            return cliff(new Coord(ax, ay), new Coord(bx, by));
        }

        private boolean edgeAt(byte[] g, int tx, int ty, int bit) {
            int x = tx - gx0, y = ty - gy0;
            if (x >= 1 && y >= 1 && (x + 1) < gw && (y + 1) < gh)
                return (g[(y * gw) + x] & bit) != 0;
            return (bit == VERT) ? Cliffs.vert(mc, new Coord(tx, ty))
                                 : Cliffs.horiz(mc, new Coord(tx, ty));
        }

        private boolean passable(Coord tc) {
            int f = at(tc);
            if (f >= 0) return (f & PASS) != 0;
            return walkable(tc, noCliffs && Cliffs.tile(mc, tc));
        }

        private boolean walkable(Coord tc, boolean ridge) {
            try {
                Resource res = mc.tilesetr(mc.gettile(tc));
                if (res == null || res.name == null) return false;
                if (Terrain.blocked(res.name)) return false;
                if (avoidWet && Terrain.wet(res.name)) return false;
                // A ridge tile is wall for its whole area, not just along the
                // edge that breaks -- see Cliffs. Unless a portal is cut into
                // it: a cave mouth is a hole in a cliff, and the shelf it opens
                // onto is ridge tiles too, so sealing them all leaves the only
                // legitimate way in unreachable.
                if (!noCliffs || !ridge) return true;
                return doorway(tc);
            } catch (RuntimeException e) {      // includes Loading
                return false;                   // unknown ground is not walkable
            }
        }

        /**
         * Is this ridge tile part of a portal's entrance?
         *
         * Near it, and level with it. Distance alone opens a hole through the
         * cliff and lets a route in over the roof; the shelf outside a cave is
         * at the cave's height, the ground above it is not.
         */
        private boolean doorway(Coord tc) {
            if (mouths == null) return false;
            Coord2d here = new Coord2d((tc.x + 0.5) * MCache.tilesz.x,
                                       (tc.y + 0.5) * MCache.tilesz.y);
            for (Coord2d m : mouths) {
                if (here.dist(m) > mouthR) continue;
                try {
                    if (Math.abs(mc.zsurf.getz(here) - mc.zsurf.getz(m)) <= MOUTH_Z_TOLERANCE)
                        return true;
                } catch (RuntimeException e) {      // includes Loading
                }
            }
            return false;
        }

        /** Height slack between a mouth and its own shelf. */
        private static final double MOUTH_Z_TOLERANCE = 5.0;

        /**
         * Portals whose surrounding cliff should stay open.
         *
         * @param radius how far around each one the ridge is treated as cut through
         */
        public Field openAt(List<Coord2d> at, double radius) {
            this.mouths = at;
            this.mouthR = radius;
            return this;
        }

        private boolean cliff(Coord a, Coord b) {
            if (ground == null) return Cliffs.between(mc, a, b);
            int dx = b.x - a.x, dy = b.y - a.y;
            if (dx == 1 && dy == 0) return edge(b, VERT);
            if (dx == -1 && dy == 0) return edge(a, VERT);
            if (dx == 0 && dy == 1) return edge(b, HORIZ);
            if (dx == 0 && dy == -1) return edge(a, HORIZ);
            if (dx != 0 && dy != 0)
                return cliff(a, new Coord(b.x, a.y)) || cliff(a, new Coord(a.x, b.y))
                    || cliff(new Coord(b.x, a.y), b) || cliff(new Coord(a.x, b.y), b);
            return false;
        }

        private boolean edge(Coord tc, int bit) {
            int f = at(tc);
            if (f >= 0) return (f & bit) != 0;
            return (bit == VERT) ? Cliffs.vert(mc, tc) : Cliffs.horiz(mc, tc);
        }

        /** Distance from the nearest polygon to this run, or -1 if none is near. */
        public double segDist(Coord2d a, Coord2d b) {
            double best = Double.MAX_VALUE;
            int cn = candidates(Math.min(a.x, b.x) - CELL, Math.min(a.y, b.y) - CELL,
                                Math.max(a.x, b.x) + CELL, Math.max(a.y, b.y) + CELL);
            int[] hit = found.get();
            for (int k = 0; k < cn; k++)
                best = Math.min(best, polys.get(hit[k]).dist(a.x, a.y, b.x, b.y));
            return (best == Double.MAX_VALUE) ? -1 : best;
        }

        /**
         * Does any polygon lie inside this one?
         *
         * Testing a shape by its edges alone misses anything small enough to sit
         * entirely within it — a stone pile under the bed of a cart touches none
         * of the cart's sides, so an edge-only test reports the cart clear while
         * it is parked on top of it. Cheap to close: a polygon wholly inside
         * another has its centre inside too.
         */
        public boolean anyCentreIn(double[] xs, double[] ys) {
            double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE;
            double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
            for (int i = 0; i < xs.length; i++) {
                minX = Math.min(minX, xs[i]); minY = Math.min(minY, ys[i]);
                maxX = Math.max(maxX, xs[i]); maxY = Math.max(maxY, ys[i]);
            }
            int cn = candidates(minX, minY, maxX, maxY);
            int[] hit = found.get();
            for (int k = 0; k < cn; k++) { int i = hit[k];
                Poly p = polys.get(i);
                if (inside(xs, ys, p.cx, p.cy)) return true;
            }
            return false;
        }

        private static boolean inside(double[] xs, double[] ys, double px, double py) {
            boolean in = false;
            for (int i = 0, j = xs.length - 1; i < xs.length; j = i++) {
                if (((ys[i] > py) != (ys[j] > py))
                    && (px < (xs[j] - xs[i]) * (py - ys[i]) / (ys[j] - ys[i]) + xs[i]))
                    in = !in;
            }
            return in;
        }

        /** Is there room to stand here? */
        public boolean ptClear(Coord2d at, double clearance) {
            int cn = candidates(at.x - clearance, at.y - clearance,
                                at.x + clearance, at.y + clearance);
            int[] hit = found.get();
            for (int k = 0; k < cn; k++) {
                if (polys.get(hit[k]).dist(at.x, at.y) <= clearance) return false;
            }
            if (mc == null) return true;
            Coord atc = at.floor(MCache.tilesz);
            if (!passable(atc)) return false;
            // And the ground a body's width around it, for the same reason.
            if (clearance <= 0) return true;
            for (int i = 0; i < 4; i++) {
                Coord2d off = at.add(Coord2d.sc(i * Math.PI / 2, clearance));
                Coord tc = off.floor(MCache.tilesz);
                if (!passable(tc)) return false;
                if (noCliffs && cliff(at.floor(MCache.tilesz), tc)) return false;
            }
            return true;
        }
    }

    public static Field index(List<Poly> polys) {
        return new Field(polys);
    }

    /** A polygon from bare coordinates, for geometry that isn't a gob — the
     *  towed load, which is an obstacle to the person towing it. */
    public static Poly poly(double[] xs, double[] ys) {
        return new Poly(xs, ys, 0);
    }

    // ── Segment geometry ─────────────────────────────────────────────────────

    private static double ptSeg(double px, double py, double ax, double ay,
                                double bx, double by) {
        double dx = bx - ax, dy = by - ay;
        double len2 = dx * dx + dy * dy;
        double t = (len2 < 1e-12) ? 0 : ((px - ax) * dx + (py - ay) * dy) / len2;
        t = Math.max(0, Math.min(1, t));
        return Math.hypot(px - (ax + t * dx), py - (ay + t * dy));
    }

    /** Distance between two segments; 0 when they cross. */
    private static double segSeg(double ax, double ay, double bx, double by,
                                 double cx, double cy, double dx, double dy) {
        if (cross(ax, ay, bx, by, cx, cy, dx, dy)) return 0;
        return Math.min(Math.min(ptSeg(ax, ay, cx, cy, dx, dy), ptSeg(bx, by, cx, cy, dx, dy)),
                        Math.min(ptSeg(cx, cy, ax, ay, bx, by), ptSeg(dx, dy, ax, ay, bx, by)));
    }

    private static boolean cross(double ax, double ay, double bx, double by,
                                 double cx, double cy, double dx, double dy) {
        double d1 = side(cx, cy, dx, dy, ax, ay), d2 = side(cx, cy, dx, dy, bx, by);
        double d3 = side(ax, ay, bx, by, cx, cy), d4 = side(ax, ay, bx, by, dx, dy);
        return ((d1 > 0) != (d2 > 0)) && ((d3 > 0) != (d4 > 0));
    }

    private static double side(double ax, double ay, double bx, double by,
                               double px, double py) {
        return (bx - ax) * (py - ay) - (by - ay) * (px - ax);
    }
}
