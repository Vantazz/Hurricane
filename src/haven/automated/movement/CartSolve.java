package haven.automated.movement;

import haven.Coord2d;
import haven.MCache;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Moving a load, solved as the one problem it is.
 *
 * The state of a haul is two positions: where the load is, and where the person
 * dragging it stands. Nothing else is free. The load's heading is not state —
 * it points at whoever is pulling, and turns to face them in a single frame — so
 * it is a function of the other two. And the puller's position is not decoration
 * either: it decides which way the load can be sent next, because the load only
 * ever moves towards them.
 *
 * From that, everything follows and nothing has to be bolted on:
 *
 * <ul>
 *   <li>A load at {@code c} can be sent in direction {@code d} exactly when the
 *       puller can get to {@code c + settle·d}. Not "and also we should check
 *       they can get there" — that IS what having the direction available
 *       means.</li>
 *   <li>Getting there is ordinary walking for a small body, through a world that
 *       includes the load. In the open it is a couple of steps. In a corridor
 *       there may be no way round at all, and then that direction simply does
 *       not exist from that state.</li>
 *   <li>Pulling moves the load along {@code d} and leaves the puller a settling
 *       distance beyond it, which is the next state's second half.</li>
 * </ul>
 *
 * Searched over corners, because that is the shape the answer has.
 *
 * A load moves in straight pulls, so its route is a polyline; and the shortest
 * polyline past polygonal obstacles bends only at their corners. That is
 * geometry rather than approximation, and it settles three things at once. The
 * route is as short as routes get, so it looks like something a person would
 * do. It is straight wherever the world allows straight, because a bend costs
 * and is only taken when it buys something. And it is the same route every time
 * the world is the same, which matters more than it sounds: this is replanned
 * constantly, and a search that answers differently on each call sends the
 * character three steps down one route and then back along another.
 *
 * A lattice of positions with a fixed set of headings answers a coarser
 * question — it cannot express a gap wanting a twenty-degree approach, cannot
 * close the last tile when the goal falls between its nodes, and draws its
 * straight lines out of eight compass directions. Sampling answers a different
 * one again: it finds A route, wanders on the way, and finds a different one
 * next time.
 *
 * Corners suit mazes particularly well, since a maze is walls and walls are
 * corners: the bends a maze route needs are exactly the candidates on offer.
 */
public class CartSolve {

    /** A little past the bare minimum, so a pull cannot land just short of
     *  moving anything at all. */
    private static final double PULL_MARGIN = 2.0;
    /** How dearly a change of heading is counted when choosing where to grow
     *  from. One means the arc the puller actually has to walk. */
    private static final double TURN_WEIGHT = 1.0;

    /**
     * Close enough to count as having got there, when nothing better is found.
     *
     * Distinct from {@link #ARRIVE}, which is what the search aims for. This is
     * the distance at which stopping is still a success, and it exists because
     * the alternative to accepting it is reporting an entire level impassable
     * over a few paces.
     *
     * But distance is only half the test, and taking it as the whole test is
     * how the ability to notice a wall was lost. "At the doorstep" and "up
     * against the wall the doorstep is behind" are the same number of tiles from
     * the goal; what tells them apart is whether the remainder can be walked. So
     * the character must be able to reach the goal from where the load leaves
     * them. Without that, a route that ends on the wrong side of a fence reports
     * success, and the walk spends its life edging along the fence trying to
     * shave the last few feet off a gap that does not close — instead of saying
     * it is blocked and letting the layer above route through another level.
     */
    private static final double GOOD_ENOUGH = 5.0 * MCache.tilesz.x;

    /**
     * How much nearer a route that fails must leave the load before it is worth
     * driving anyway.
     *
     * Enough to be certain it is movement and not jitter, and small enough that
     * ground gained is rarely thrown away. Every partial must clear it, which is
     * what stops a run of them from shuffling back and forth: the distance to
     * the goal falls by at least this much each time, so there can only ever be
     * finitely many.
     */
    public static final double PROGRESS = 3.0 * MCache.tilesz.x;

    /**
     * How far outside a corner to consider bending, beyond the load's own
     * half-width. Several, because one cannot serve.
     *
     * Tight offsets thread gaps and are refused by the sweep whenever the world
     * is a hair narrower than hoped; wide ones survive everything and cannot
     * enter a gap at all, having no bend inside it to aim at. Offering the same
     * corner at a few distances lets the search take the tight line where that
     * is what fits, and swing wide where there is room, rather than the choice
     * being made once for the whole world.
     */
    private static final double[] CORNER_OFFSETS = {1.5, 5.0, 11.0};
    /** How far outside the load-to-goal line to look for turning room. */
    private static final double TURN_PAD_TILES = 20.0;
    /**
     * Cap on open-ground bends.
     *
     * Kept separate from the corner cap on purpose. Sharing one budget means a
     * cluttered scene — which is precisely where turning room is scarce and
     * therefore precious — fills the whole list with corners and leaves nowhere
     * to turn at all.
     */
    private static final int MAX_TURN_NODES = 300;

    /**
     * Cap on candidate bends.
     *
     * The search is quadratic in these, so it decides the cost — but it also
     * decides what can be found at all, since a corner outside the cap does not
     * exist as far as the route is concerned. Sorted by how much of a detour
     * each represents, so the ones a sensible route would use are the ones kept.
     */
    private static final int MAX_NODES = 700;
    /** How long a search may take. Generous — it runs alongside the walk and
     *  costs no standing time — but finite, because an answer that never
     *  arrives is read as no answer at all. */
    private static final long SEARCH_MS = 2_500;
    /** Side of the cell used when spreading candidates, and how many each may
     *  contribute. Finding a good route matters more than finding it cheaply,
     *  so this is generous. */
    private static final double THIN_CELL = MCache.tilesz.x;
    private static final int PER_CELL = 2;

    /** Directions tried when looking for a way round the load. */
    private static final int ROUND = 12;
    /**
     * How near the goal the load has to get.
     *
     * A couple of tiles, not one. The goal is the middle of a marked spot, and
     * marked spots usually have the thing they were marked for standing on
     * them — so the exact centre is frequently somewhere the load cannot go.
     * Demanding it means the goal state is never expanded, the search exhausts
     * its budget proving it, and a haul that got the cart to the doorstep is
     * reported as no route at all.
     */
    private static final double ARRIVE = 2.5 * MCache.tilesz.x;

    /** One instruction: get round to here, stand here, then walk to there. */
    public static final class Move {
        /** A step needed to get round the load first, or null when the way to
         *  {@link #stand} is a straight walk. Without this the follower is told
         *  to stand somewhere the search only reached by going round, and walks
         *  into the load instead. */
        public final Coord2d via;
        /** Where the puller must stand before pulling — inside the leash, so
         *  getting there does not disturb the load. */
        public final Coord2d stand;
        /** Where they walk to, which drags the load onto {@link #cart}. */
        public final Coord2d pull;
        /** Where the load ends up. */
        public final Coord2d cart;

        Move(Coord2d via, Coord2d stand, Coord2d pull, Coord2d cart) {
            this.via = via; this.stand = stand; this.pull = pull; this.cart = cart;
        }
    }

    public final List<Move> moves;
    public final boolean reached;
    /** For diagnosis: what the search actually did. */
    public final int expanded, tried, blockedLoad;
    /** The four separate reasons a run can be refused on the puller's account.
     *  One number for all of them said only "something about the puller", which
     *  is not a fact anybody can act on. */
    public final int noStand, noWayRound, noFinish, noPullLine;
    /** Closest the load got to the goal, in world units. The one number that
     *  separates "blocked at the door" from "never went that way at all". */
    public final double closest;
    /** The search was cut short rather than exhausted. A failure that ran out
     *  of time says nothing about whether a route exists; one that ran out of
     *  places to look says a great deal. Reporting them alike is how a slow
     *  search comes to be read as an impassable world. */
    public final boolean ranOut;
    /**
     * Milliseconds spent in each test, in the order they are applied.
     *
     * Three rounds of reasoning about which one dominates produced three wrong
     * answers and two rewrites that changed nothing measurable. The counters say
     * what was rejected and by whom; they say nothing about what it cost, and
     * cost is the whole question when the search is running out of clock. So it
     * is measured rather than argued about.
     */
    public long msFit, msStand, msRound, msSweep, msFinish, msNodes;
    /** How many candidate bends the sample held. The other half of "expanded":
     *  forty-nine of fifty is a hard world, forty-nine of nine hundred is a
     *  search that never got out of the room. */
    public int nodes;
    /** How many samples it took. */
    public int rounds = 1;

    private CartSolve(List<Move> moves, boolean reached,
                      int expanded, int tried, int blockedLoad,
                      int noStand, int noWayRound, int noFinish, int noPullLine,
                      double closest, boolean ranOut) {
        this.moves = moves; this.reached = reached;
        this.expanded = expanded; this.tried = tried;
        this.blockedLoad = blockedLoad;
        this.noStand = noStand; this.noWayRound = noWayRound;
        this.noFinish = noFinish; this.noPullLine = noPullLine;
        this.closest = closest;
        this.ranOut = ranOut;
    }

    public boolean any() { return !moves.isEmpty(); }

    /**
     * @param obs    everything solid EXCEPT the load
     * @param from   where the load is
     * @param facing which way it currently lies
     * @param who    where the puller currently stands
     */
    public static CartSolve solve(Obstacles.Field obs, Cart cart, Coord2d from,
                                  double facing, Coord2d who, Coord2d goal,
                                  boolean horizon) {
        // Spend the budget before reporting failure.
        //
        // An exhausted search has not searched the world; it has searched the
        // points it was given. Forty-nine states in three tenths of a second,
        // out of two and a half available, is not a level with no way through
        // it — it is a sample too coarse to contain one, reported as a verdict
        // and believed by everything upstairs.
        //
        // So a failure that still has time left buys a finer sample and asks
        // again: half the cell, twice the nodes, the same ground. Cost roughly
        // quadruples each round, which the deadline handles by cutting the last
        // one short — and a round cut short reports itself as cut short, so the
        // difference between "no route" and "no time" survives.
        // Read the ground in, here on the worker.
        //
        // Once, covering what the sample can reach: the two ends, the turning
        // pad around them, and a little over. Done on the thread that issues
        // clicks it would be a visible hitch every time a plan was replaced;
        // done here it comes out of a budget that is already ours to spend, and
        // every round after the first inherits it.
        obs.within(from.add(goal).div(2),
                   (from.dist(goal) / 2) + ((TURN_PAD_TILES + 10) * MCache.tilesz.x));

        long deadline = System.nanoTime() + (SEARCH_MS * 1_000_000L);
        CartSolve last = null;
        int rounds = 1, grew = -1;
        double cell = THIN_CELL;
        int cap = MAX_NODES, turnCap = MAX_TURN_NODES;
        for (int round = 0; round < ROUNDS; round++) {
            last = attempt(obs, cart, from, facing, who, goal, horizon,
                           deadline, cell, cap, turnCap);
            if (last.reached || last.ranOut || System.nanoTime() > deadline) break;
            // Refining only helps while there is something left to refine.
            //
            // Halving the cell and doubling the cap eventually asks for more
            // candidate bends than the world has to offer, and from then on
            // every round builds the same sample, searches it the same way and
            // fails the same way — five samples where three were distinct, most
            // of the budget spent re-proving the third. The sample not growing
            // is the signal, and it is exact: same nodes, same answer.
            if (last.nodes == grew) break;
            grew = last.nodes;
            rounds++;
            cell /= 2;
            cap *= 2;
            turnCap *= 2;
        }
        last.rounds = rounds;
        return last;
    }

    /** Bucket offsets for the node index, handed to the neighbour walk. */
    private static final ThreadLocal<int[]> gridStart = new ThreadLocal<>();

    private static int cellOf(Coord2d c, int cell, int gx0, int gy0, int gw, int gh) {
        int cx = Math.max(0, Math.min(gw - 1, (int) Math.floor(c.x / cell) - gx0));
        int cy = Math.max(0, Math.min(gh - 1, (int) Math.floor(c.y / cell) - gy0));
        return (cy * gw) + cx;
    }

    /**
     * The nodes worth offering this one, nearest rings first.
     *
     * Stops once enough have been gathered and a whole ring has been finished,
     * so what comes back is every node within some radius rather than an
     * arbitrary slice of one — no direction is favoured by the order cells
     * happen to be visited. The goal is always included: it is the one node the
     * search must be able to reach from anywhere, and it may sit well outside
     * the ring that satisfies the count.
     */
    private static int neighbours(List<Coord2d> node, int[] grid, int cell,
                                  int gx0, int gy0, int gw, int gh, int u, int[] out) {
        int[] gstart = gridStart.get();
        Coord2d at = node.get(u);
        int cx = Math.max(0, Math.min(gw - 1, (int) Math.floor(at.x / cell) - gx0));
        int cy = Math.max(0, Math.min(gh - 1, (int) Math.floor(at.y / cell) - gy0));
        int n = 0;
        out[n++] = 1;                                   // the goal, always
        int span = (int) Math.ceil(EDGE_RANGE / cell);
        for (int r = 0; r <= span; r++) {
            for (int y = cy - r; y <= cy + r; y++) {
                if (y < 0 || y >= gh) continue;
                for (int x = cx - r; x <= cx + r; x++) {
                    if (x < 0 || x >= gw) continue;
                    if (r > 0 && Math.max(Math.abs(x - cx), Math.abs(y - cy)) != r) continue;
                    int c = (y * gw) + x;
                    for (int i = gstart[c]; i < gstart[c + 1]; i++) {
                        int v = grid[i];
                        if (v == 1 || v == u) continue;
                        if (n >= out.length) return n;
                        out[n++] = v;
                    }
                }
            }
            if (n >= NEIGHBOURS) return n;
        }
        return n;
    }

    /**
     * How many candidate bends one expansion may consider.
     *
     * Generous — a route is only as good as the choices it was offered — but
     * finite, so that refining the sample makes the search better rather than
     * merely bigger.
     */
    private static final int NEIGHBOURS = 160;

    private static CartSolve stamp(int nodes, CartSolve r) { r.nodes = nodes; return r; }

    private static CartSolve timed(CartSolve r, long nodes, long fit, long stand,
                                   long round, long sweep, long finish) {
        r.msNodes = nodes / 1_000_000L; r.msFit = fit / 1_000_000L;
        r.msStand = stand / 1_000_000L; r.msRound = round / 1_000_000L;
        r.msSweep = sweep / 1_000_000L; r.msFinish = finish / 1_000_000L;
        return r;
    }

    /**
     * The longest single haul the search will consider as one edge.
     *
     * Twenty tiles is already a very long single haul, and the search does not
     * need to be able to express a longer one: consecutive legs through the
     * nodes between cover the same ground, and the straightening pass welds them
     * back into one run before anybody is asked to drive it.
     *
     * The window's radius, which this started at, barely cut anything — the
     * whole sample sits inside it — so the cost per expansion stayed where it
     * was and the finer sample still could not be searched.
     */
    private static final double EDGE_RANGE = 20.0 * MCache.tilesz.x;

    /** How many times a failing search may refine its sample and try again. */
    private static final int ROUNDS = 4;

    private static CartSolve attempt(Obstacles.Field obs, Cart cart, Coord2d from,
                                     double facing, Coord2d who, Coord2d goal,
                                     boolean horizon, long deadline,
                                     double cell, int cap, int turnCap) {
        double minPull = Math.max(MCache.tilesz.x / 2,
                                  (cart.leash - cart.settle) + PULL_MARGIN);

        // Where a polyline may bend: the corners of things, pushed out far
        // enough for the load to pass. Several distances each, because one
        // offset is either too tight to survive the sweep or too wide to thread
        // a gap, and which of those it is depends on the gap.
        List<Coord2d> node = new ArrayList<>();
        node.add(from);
        node.add(goal);
        // Two kinds of place worth bending at, and they are not the same kind.
        //
        // Corners let a route THREAD: they sit just clear of something, which is
        // what you want when the way past is narrow. They are also, for exactly
        // that reason, the worst places to TURN — turning means the puller
        // walking round the load, and a corner is the tightest ground in the
        // neighbourhood. A graph offering only corners therefore offers bends
        // only where bends are hardest, and cannot express the manoeuvre anyone
        // would actually use: haul out into the open, turn there where it costs
        // nothing, and come back. However much clear ground lies between two
        // corners, there is no node in it, so none of it can be used.
        //
        // So open ground gets nodes too — placed wherever there is room for the
        // puller to walk a full circle round the load.
        double[] loadBox = loadBox(cart);
        long tNodes = System.nanoTime();
        long tNear = 0;
        openings(obs, cart, from, goal, cell, turnCap, node);
        corners(obs, cart, from, goal, cell, cap, node);
        tNodes = System.nanoTime() - tNodes;
        long tFit = 0, tStand = 0, tRound = 0, tSweep = 0, tFinish = 0, t0;

        final int nodeCount = node.size();
        int n = node.size();

        // The graph is local, so gather neighbours locally.
        //
        // Every expansion offered every node in the sample as a candidate, and
        // at two thousand nodes that is six hundred geometry tests apiece —
        // which is the whole remaining cost of the search, and it grows as the
        // square of the very refinement meant to make the search better. A finer
        // sample bought a slower one.
        //
        // Nearness is what matters here and nearness is indexable. Buckets over
        // the nodes, walked outward from the one being expanded until enough
        // have been collected, gives the near ones in roughly the order they
        // deserve and never looks at the far ones at all. Cost per expansion
        // stops depending on how big the sample is, which is what lets the
        // sample grow.
        int gcell = (int) (4 * MCache.tilesz.x);
        int gx0 = Integer.MAX_VALUE, gy0 = Integer.MAX_VALUE;
        int gx1 = Integer.MIN_VALUE, gy1 = Integer.MIN_VALUE;
        for (Coord2d c : node) {
            int cx = (int) Math.floor(c.x / gcell), cy = (int) Math.floor(c.y / gcell);
            gx0 = Math.min(gx0, cx); gx1 = Math.max(gx1, cx);
            gy0 = Math.min(gy0, cy); gy1 = Math.max(gy1, cy);
        }
        int gw = Math.max(1, (gx1 - gx0) + 1), gh = Math.max(1, (gy1 - gy0) + 1);
        int[] gcount = new int[gw * gh];
        for (Coord2d c : node)
            gcount[cellOf(c, gcell, gx0, gy0, gw, gh)]++;
        int[] gstart = new int[(gw * gh) + 1];
        for (int i = 0; i < gw * gh; i++) gstart[i + 1] = gstart[i] + gcount[i];
        int[] grid = new int[n];
        int[] fill = new int[gw * gh];
        for (int i = 0; i < n; i++) {
            int c = cellOf(node.get(i), gcell, gx0, gy0, gw, gh);
            grid[gstart[c] + fill[c]++] = i;
        }
        int[] near = new int[n];
        // gstart is what the walk reads; keep it alongside the contents.
        gridStart.set(gstart);

        double[] g = new double[n];
        double[] head = new double[n];
        Coord2d[] stood = new Coord2d[n];
        int[] par = new int[n];
        boolean[] done = new boolean[n];
        Arrays.fill(g, Double.POSITIVE_INFINITY);
        Arrays.fill(par, -1);
        g[0] = 0;
        head[0] = facing;
        stood[0] = who;

        PriorityQueue<double[]> open =
            new PriorityQueue<>((x, y) -> Double.compare(x[0], y[0]));
        open.add(new double[]{node.get(0).dist(goal), 0});

        int tried = 0, badLoad = 0, expanded = 0;
        int noStand = 0, noWayRound = 0, noFinish = 0, noPullLine = 0;
        // A wall clock, because the node count does not bound the work.
        //
        // Every expansion floods the ground round the load and every candidate
        // run sweeps a polygon along itself, so a thousand candidate bends is
        // not a thousand of anything — it is however long a million validated
        // runs happens to take, which can be minutes. Running on a worker means
        // that costs nobody any standing time, and it also means nothing ever
        // notices: the haul simply never gets a plan, and every layer above
        // reads that as the level being impassable.
        //
        // Bounded in seconds, the answer is whatever was best by then, which is
        // exactly what an anytime search should give.
        boolean ranOut = false;
        int bestAt = 0;
        double bestH = from.dist(goal);

        while (!open.isEmpty()) {
            // Never on the first pass. Breaking before a single state has been
            // expanded returns an empty plan that is indistinguishable from
            // "there is no way through", and gets believed as one.
            if (expanded > 0 && ((expanded & 63) == 0)) {
                if (Thread.currentThread().isInterrupted()) break;
                if (System.nanoTime() > deadline) { ranOut = true; break; }
            }
            int u = (int) open.poll()[1];
            if (done[u]) continue;
            done[u] = true;
            expanded++;

            Coord2d c = node.get(u);
            // Where the puller can get to from here, once, for every direction
            // this expansion is about to consider.
            Around round = (u == 0) ? null : around(obs, cart, c, head[u], stood[u]);
            double h = c.dist(goal);
            if (h < bestH) { bestH = h; bestAt = u; }
            if (u == 1 || (h <= ARRIVE && !loadBlocks(cart, c, head[u], goal)))
                return timed(stamp(nodeCount, new CartSolve(build(node, head, stood, par, u, cart, obs, minPull),
                                     true, expanded, tried, badLoad,
                                     noStand, noWayRound, noFinish, noPullLine, h,
                                     false)),
                             tNodes, tFit, tStand, tRound, tSweep, tFinish);

            int nb = neighbours(node, grid, gcell, gx0, gy0, gw, gh, u, near);
            for (int nbi = 0; nbi < nb; nbi++) {
                int v = near[nbi];
                if (v == u || done[v]) continue;
                Coord2d t = node.get(v);
                Coord2d d = t.sub(c);
                double len = d.abs();
                // Nor longer than one haul has any business being.
                //
                // Every node was a candidate neighbour of every other, so the
                // work per expansion grew with the whole sample — and worse than
                // that, since the cost of testing a run grows with its length
                // too, and the longest of them span the entire window. Refining
                // the sample then bought nothing: twice the nodes, four times
                // the work, sixty-four states expanded out of fifteen hundred
                // before the clock ran out. A finer sample that cannot be
                // searched is not finer, it is slower.
                //
                // Bounded, the graph is local and the cost per expansion is flat
                // in the sample size. Nothing is lost by it: a longer haul than
                // this is still available as consecutive legs through the nodes
                // in between, and the straightening pass welds those back into
                // one run at the end. The goal is exempt — it is the one point
                // that may have no neighbours to be approached through.
                if (len > EDGE_RANGE && v != 1) continue;
                // Shorter than the load can be made to move: not a pull at all.
                if (len < minPull) continue;
                d = d.mul(1 / len);
                double heading = Math.atan2(d.y, d.x);

                // Turning is the puller walking round the load, so it is priced
                // at the arc they walk. Straight hauls win, which is what makes
                // the route look like something a person would do.
                double turn = heading - head[u];
                turn = Math.abs(Math.atan2(Math.sin(turn), Math.cos(turn)));
                double ng = g[u] + len + (turn * cart.standOff() * TURN_WEIGHT);
                if (ng >= g[v]) continue;       // no better than what we have
                tried++;

                // Settle it cheaply first, where that is possible.
                //
                // A hauled load lies along its direction of travel, so what has
                // to clear the sides of a run is its WIDTH. If the line itself
                // does not have that much room, no arrangement of the load fits
                // and there is nothing to work out — one indexed query says so.
                // Only runs that survive it are worth sweeping a polygon down,
                // and that sweep is fifty poses of four edges apiece.
                //
                // It is a necessary condition and not a sufficient one, which is
                // the whole reason it is safe: it can only reject runs the sweep
                // would also have rejected, and it rejects the great majority of
                // them for a fraction of the cost. Sixty-four states expanded in
                // two and a half seconds was not a search failing to find a
                // route; it was a search that never got to look.
                t0 = System.nanoTime();
                boolean fits = obs.segClear(c, t, cart.halfWidth());
                tFit += System.nanoTime() - t0;
                if (!fits) { badLoad++; continue; }

                Coord2d stand = c.add(d.mul(cart.standOff()));
                t0 = System.nanoTime();
                boolean standable = obs.ptClear(stand, MoveProfile.FOOT_RADIUS)
                    && obs.groundOk(stand, stand, MoveProfile.FOOT_RADIUS);
                tStand += System.nanoTime() - t0;
                if (!standable) { noStand++; continue; }

                t0 = System.nanoTime();
                boolean roundOk = (round == null)
                    || reaches(obs, cart, c, head[u], round, stand);
                tRound += System.nanoTime() - t0;
                if (!roundOk) { noWayRound++; continue; }

                t0 = System.nanoTime();
                boolean swept = sweeps(obs, cart, loadBox, c, t, heading, u == 0);
                tSweep += System.nanoTime() - t0;
                if (!swept) { badLoad++; continue; }

                t0 = System.nanoTime();
                Coord2d landed = t.add(d.mul(cart.settle));
                boolean ends = obs.ptClear(landed, MoveProfile.FOOT_RADIUS);
                boolean pull = ends && obs.segClear(stand, landed, MoveProfile.FOOT_RADIUS);
                tFinish += System.nanoTime() - t0;
                if (!ends) { noFinish++; continue; }
                if (!pull) { noPullLine++; continue; }

                g[v] = ng;
                par[v] = u;
                head[v] = heading;
                stood[v] = landed;
                open.add(new double[]{ng + t.dist(goal), v});
            }
        }

        // Out of corners, but near enough to be there.
        //
        // A route that stops thirty tiles short is no use and taking it is worse
        // than admitting failure. A route that stops three tiles short has
        // arrived: the load is at the doorstep, and the last few paces are
        // ordinary walking the on-foot planner does perfectly well.
        //
        // Which is the test. Asking instead whether the crow could fly the last
        // three tiles asks the wrong walker entirely: the on-foot planner goes
        // round corners, and a straight line does not, so every doorstep with a
        // corner on it reads as unreachable. That is a load two and a half tiles
        // from a ladder, refused, and a thousand-tile detour to a cave — the
        // route was found and then failed at the door by a test the route never
        // had to pass.
        if (bestH <= GOOD_ENOUGH
            && strollable(obs, cart, node.get(bestAt), head[bestAt], stood[bestAt], goal))
            return timed(stamp(nodeCount, new CartSolve(build(node, head, stood, par, bestAt, cart, obs, minPull),
                                 true, expanded, tried, badLoad,
                                 noStand, noWayRound, noFinish, noPullLine, bestH,
                                 ranOut)),
                         tNodes, tFit, tStand, tRound, tSweep, tFinish);

        // Not there. Go as far as we got anyway.
        //
        // Failing to reach the goal is not the same as having nowhere to go, and
        // returning an empty plan for both is why the character stands still
        // through eight seconds of searching and three route changes without
        // taking a step. The search here had a chain that hauled the load
        // twenty-six tiles down the road and discarded the lot for ending six
        // tiles from a point that was itself invented — a stand-in dropped on
        // the straight line towards a destination too far off to plan to.
        // Arriving at that point was never the object; getting down the road
        // was.
        //
        // So take the best chain, drive it, and ask again from the far end. The
        // next search starts thirty tiles further on, with thirty tiles of new
        // ground in view and a fresh set of corners to bend at — which is how a
        // planner with a bounded horizon is supposed to cross a world larger
        // than the horizon. It cannot loop: every partial ends strictly nearer
        // the goal than it began, by a margin, so the distance falls monotonely
        // and the search that finally reaches runs from close by.
        //
        // A partial that has not actually got anywhere is not progress, and that
        // one is worth nothing and reports honestly as no route.
        //
        // And only towards a horizon. The distinction is the whole safety of
        // this: a stand-in is a point invented to face the right way when the
        // destination is too far off to plan to, so missing it means nothing and
        // ground gained is worth having. The real destination is not like that.
        // A search handed the actual goal, which then looks everywhere it can
        // reach at the load's width and does not get there, has established
        // something — and dressing that up as a partial hides the one finding
        // that matters, so the character hauls back and forth in front of a wall
        // instead of being told the level is closed and to try a door.
        if (horizon && bestAt > 0 && (from.dist(goal) - bestH) >= PROGRESS)
            return timed(stamp(nodeCount, new CartSolve(build(node, head, stood, par, bestAt, cart, obs, minPull),
                                 false, expanded, tried, badLoad,
                                 noStand, noWayRound, noFinish, noPullLine, bestH,
                                 ranOut)),
                         tNodes, tFit, tStand, tRound, tSweep, tFinish);

        return timed(stamp(nodeCount, new CartSolve(new ArrayList<>(), false, expanded, tried, badLoad,
                             noStand, noWayRound, noFinish, noPullLine, bestH,
                             ranOut)),
                     tNodes, tFit, tStand, tRound, tSweep, tFinish);
    }

    /**
     * Candidate bends in open ground: anywhere with room to turn.
     *
     * Room to turn is a definite quantity — the puller orbits the load at their
     * standing distance, so a clear disc of that radius plus their own width is
     * exactly what a free turn requires. Points with it are where direction can
     * be changed for nothing, which is what makes "go out, turn, come back"
     * available at all.
     *
     * Laid on a coarse grid rather than sampled, so the same world gives the
     * same nodes and the route does not move about between replans. Spacing is
     * about a turning circle: closer buys nothing, since anywhere in a clear
     * disc will do and one point in it stands for all of them.
     */
    private static void openings(Obstacles.Field obs, Cart cart, Coord2d from, Coord2d goal,
                                 double cell, int turnCap, List<Coord2d> out) {
        double room = cart.standOff() + MoveProfile.FOOT_RADIUS;
        double step = Math.max(room, cell * 2);
        double pad = TURN_PAD_TILES * MCache.tilesz.x;
        double x0 = Math.min(from.x, goal.x) - pad, x1 = Math.max(from.x, goal.x) + pad;
        double y0 = Math.min(from.y, goal.y) - pad, y1 = Math.max(from.y, goal.y) + pad;

        List<Coord2d> cand = new ArrayList<>();
        for (double y = y0; y <= y1; y += step) {
            for (double x = x0; x <= x1; x += step) {
                Coord2d c = new Coord2d(x, y);
                // Room for the load, room for the ground, room to walk round.
                if (!obs.ptClear(c, room)) continue;
                if (!obs.groundOk(c, c, cart.halfWidth())) continue;
                cand.add(c);
            }
        }
        thin(cand, from, goal, turnCap, cell, out);
    }

    /**
     * Candidate bends: obstacle corners, pushed outwards.
     *
     * Outwards means along the bisector of the two edges meeting there, which is
     * the direction that leaves the shape — offsetting along one edge's normal
     * slides the point along the wall instead of off it.
     *
     * Offered at several distances because a single one cannot serve. Tight, and
     * the load arrives with its side a hair from the corner and the sweep
     * refuses the run by that same hair; wide, and it will not thread a gap at
     * all, because the only bends it knows about are outside it.
     */
    private static void corners(Obstacles.Field obs, Cart cart, Coord2d from, Coord2d goal,
                                double cell, int cap, List<Coord2d> out) {
        double half = cart.halfWidth();
        List<Coord2d> cand = new ArrayList<>();
        for (double extra : CORNER_OFFSETS) {
            double off = half + extra;
            for (Obstacles.Poly poly : obs.polys()) {
                int m = poly.xs.length;
                for (int i = 0; i < m; i++) {
                    int p = (i + m - 1) % m, q = (i + 1) % m;
                    double vx = poly.xs[i], vy = poly.ys[i];
                    double ax = vx - poly.xs[p], ay = vy - poly.ys[p];
                    double bx = vx - poly.xs[q], by = vy - poly.ys[q];
                    double al = Math.hypot(ax, ay), bl = Math.hypot(bx, by);
                    if (al < 1e-9 || bl < 1e-9) continue;
                    double ox = ax / al + bx / bl, oy = ay / al + by / bl;
                    double ol = Math.hypot(ox, oy);
                    if (ol < 1e-9) { ox = -ay / al; oy = ax / al; ol = 1; }
                    Coord2d cc = new Coord2d(vx + ox / ol * off, vy + oy / ol * off);
                    if (!obs.ptClear(cc, half)) continue;
                    if (!obs.groundOk(cc, cc, half)) continue;
                    cand.add(cc);
                }
            }
        }
        // The ones a detour would actually use are near the straight line
        // between the ends; the rest are corners of things off to one side.
        thin(cand, from, goal, cap, cell, out);
    }

    /**
     * Keep a spread of candidates rather than the ones nearest the straight
     * line.
     *
     * Ranking by "how much of a detour is this" and cutting the tail sounds
     * sensible and quietly decides the answer in advance: it keeps a corridor
     * between the ends and throws away everything to either side. A route that
     * has to go BACKWARDS first — out of a dead end, round the far side of a
     * building, away from the goal before it can approach it — is made of
     * exactly the nodes that ranking discards, so no amount of searching can
     * find it. The search was never the limit; the candidate list was.
     *
     * Spreading instead: the ground is divided into cells and each contributes
     * its best few, so distant and backward ground keeps representation while
     * dense clutter cannot flood the list with a hundred corners of the same
     * fence.
     */
    private static void thin(List<Coord2d> cand, Coord2d from, Coord2d goal, int cap,
                             double cell, List<Coord2d> out) {
        final int base = out.size();
        cand.sort((x, y) -> Double.compare(from.dist(x) + x.dist(goal),
                                           from.dist(y) + y.dist(goal)));
        // Cells, each holding its own best few, in the order their best appeared.
        java.util.LinkedHashMap<Long, List<Coord2d>> cells = new java.util.LinkedHashMap<>();
        for (Coord2d c : cand) {
            long key = (((long) Math.floor(c.x / cell)) << 32)
                     ^ (((long) Math.floor(c.y / cell)) & 0xffffffffL);
            List<Coord2d> in = cells.computeIfAbsent(key, k -> new ArrayList<>());
            if (in.size() < PER_CELL) in.add(c);
        }

        // A pass per cell before a second from any of them.
        //
        // Deduplicating per cell and then cutting the list at the cap in detour
        // order is the corridor all over again, one step further back: the cap
        // falls long before the cells run out, so what survives is the cells
        // nearest the straight line and nothing else — the ranking this was
        // written to avoid, quietly reinstated by the truncation underneath it.
        //
        // It shows up as a search that exhausts itself in a fifth of a second
        // having expanded forty-nine states: not a hard world, a candidate list
        // with no nodes anywhere except ahead. Round-robin instead, so the cap
        // buys breadth first and refinement second, and ground behind the load
        // exists to be routed through.
        for (int r = 0; r < PER_CELL; r++)
            for (List<Coord2d> in : cells.values()) {
                if (out.size() >= cap + base) return;
                if (r < in.size()) out.add(in.get(r));
            }
    }

    /**
     * The chain back to the root, straightened, as instructions.
     *
     * A tree grown by sampling gets there but wanders on the way — every node is
     * a step towards somewhere random that happened to work. Left alone that is
     * the zigzag: a dozen short hauls at slightly different headings where one
     * long straight one would do.
     *
     * So the chain is shortcut before it is handed over. From each point, the
     * furthest point it can be joined to by a single legal pull is taken, and
     * everything between is dropped. What survives is straight wherever the
     * world allows straight and bends only where it must — which is what a route
     * through open ground should look like, and is also far fewer stops.
     */
    private static List<Move> build(List<Coord2d> pos, double[] ang, Coord2d[] stood,
                                    int[] par, int end, Cart cart,
                                    Obstacles.Field obs, double minPull) {
        List<Integer> chain = new ArrayList<>();
        for (int i = end; i >= 0; i = par[i]) chain.add(i);
        java.util.Collections.reverse(chain);

        List<Coord2d> pts = new ArrayList<>();
        for (int i : chain) pts.add(pos.get(i));

        List<Move> out = new ArrayList<>();
        Coord2d c = pts.get(0);
        double a = ang[chain.get(0)];
        Coord2d at = stood[chain.get(0)];

        int i = 0;
        while (i < pts.size() - 1) {
            int best = i + 1;
            for (int j = pts.size() - 1; j > i + 1; j--) {
                if (pullable(obs, cart, c, pts.get(j), at, a, minPull)) { best = j; break; }
            }
            Coord2d target = pts.get(best);
            Coord2d d = target.sub(c);
            double l = d.abs();
            if (l < 1e-9) { i = best; continue; }
            d = d.mul(1 / l);
            Coord2d stand = c.add(d.mul(cart.standOff()));
            Coord2d via = wayRound(obs, cart, c, a, at, stand);
            Coord2d pull = target.add(d.mul(cart.settle));
            out.add(new Move(via, stand, pull, target));
            at = pull;
            a = Math.atan2(d.y, d.x);
            c = target;
            i = best;
        }
        return out;
    }

    /** Is a single straight pull from {@code a} to {@code b} legal? */
    private static boolean pullable(Obstacles.Field obs, Cart cart, Coord2d a, Coord2d b,
                                    Coord2d stood, double facing, double minPull) {
        Coord2d d = b.sub(a);
        double l = d.abs();
        if (l < minPull) return false;
        d = d.mul(1 / l);
        double heading = Math.atan2(d.y, d.x);
        Coord2d stand = a.add(d.mul(cart.standOff()));
        if (!obs.ptClear(stand, MoveProfile.FOOT_RADIUS)) return false;
        if (!reaches(obs, cart, a, facing, around(obs, cart, a, facing, stood), stand))
            return false;
        if (!obs.segClear(a, b, cart.halfWidth())) return false;
        if (!sweeps(obs, cart, loadBox(cart), a, b, heading, false)) return false;
        Coord2d landed = b.add(d.mul(cart.settle));
        return obs.ptClear(landed, MoveProfile.FOOT_RADIUS)
            && obs.segClear(stand, landed, MoveProfile.FOOT_RADIUS);
    }

    /**
     * Does the load get down this run in one piece?
     *
     * @param lenient tolerate collisions until the load is clear once. For the
     *                first step only, where the load may have been placed
     *                inside something and moving is the only way out of it.
     */
    /**
     * Does the load pass down this run?
     *
     * It used to be asked a hundred and ten times for a twenty-tile leg — the
     * outline rebuilt and its every edge tested, every two world units — and
     * measurement put two thirds of the entire search budget in here. Nothing
     * about a straight haul justifies that. The load holds ONE pose for the
     * whole run, because its pose is its direction of travel and that does not
     * change; so the ground it passes over is one shape, not a hundred samples
     * of one.
     *
     * That shape is the outline stretched along the run, and for a body that
     * keeps its heading it is exactly the outline's own bounding box with the
     * run length added to it. Which makes the whole question a rectangle: a
     * centre line from a little behind the start to a little past the end, and
     * a clearance of the load's half-width. One query.
     *
     * The extents are the load's own, in the load's own frame, and they do not
     * depend on the heading at all — rotating a point by an angle and then
     * projecting it back onto that same angle returns the number you started
     * with. So they are measured once for the cart and reused for every run in
     * the search.
     *
     * Terrain is not asked about here. The run's own clearance test already
     * walks it at the load's width, and asking twice was half the remaining
     * cost.
     */
    private static boolean sweeps(Obstacles.Field obs, Cart cart, double[] box,
                                  Coord2d a, Coord2d b, double ang, boolean lenient) {
        double cx = Math.cos(ang), cy = Math.sin(ang);
        double mid = (box[2] + box[3]) / 2, half = (box[3] - box[2]) / 2;
        double ox = -cy * mid, oy = cx * mid;

        // Started on top of something is forgiven, because a doorway can put it
        // there and the game suspends the collision until it moves. Started and
        // STAYING on top of it is not. Skipping a prefix of the run asks the
        // same question the step-by-step version did — is it clear once it is
        // under way — in two tests rather than a hundred.
        double[] from = lenient ? new double[]{0, 0.25, 0.5} : new double[]{0};
        for (double skip : from) {
            Coord2d s0 = a.add(b.sub(a).mul(skip));
            Coord2d s = new Coord2d(s0.x + (cx * box[0]) + ox, s0.y + (cy * box[0]) + oy);
            Coord2d e = new Coord2d(b.x + (cx * box[1]) + ox, b.y + (cy * box[1]) + oy);
            if (!obs.segClearOf(s, e, half)) continue;
            // And anything small enough to sit wholly inside the swept box,
            // which an edge test alone never touches.
            double nx = -cy * half, ny = cx * half;
            if (obs.anyCentreIn(new double[]{s.x + nx, e.x + nx, e.x - nx, s.x - nx},
                                new double[]{s.y + ny, e.y + ny, e.y - ny, s.y - ny}))
                continue;
            return true;
        }
        return false;
    }

    /**
     * The load's extent in its own frame: behind, ahead, right, left.
     *
     * Measured from the outline unrotated, which is the frame every run uses.
     */
    private static double[] loadBox(Cart cart) {
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        double rt = Double.MAX_VALUE, lf = -Double.MAX_VALUE;
        for (double[][] poly : cart.outlinePolys(new Coord2d(0, 0), 0)) {
            double[] xs = poly[0], ys = poly[1];
            for (int i = 0; i < xs.length; i++) {
                lo = Math.min(lo, xs[i]); hi = Math.max(hi, xs[i]);
                rt = Math.min(rt, ys[i]); lf = Math.max(lf, ys[i]);
            }
        }
        if (lo > hi) { lo = hi = rt = lf = 0; }
        return new double[]{lo, hi, rt, lf};
    }

    /** Obstacles only: terrain says where a body may BE, not which tiles its
     *  outline may overhang, and the load is longer than a tile. */
    private static boolean fits(Obstacles.Field obs, Cart cart, Coord2d at, double ang) {
        return fitsObjects(obs, cart, at, ang) && obs.groundOk(at, at, cart.halfWidth());
    }

    /** Objects only — the ground is asked about separately, because the two are
     *  forgiven differently. */
    private static boolean fitsObjects(Obstacles.Field obs, Cart cart, Coord2d at,
                                       double ang) {
        for (double[][] poly : cart.outlinePolys(at, ang)) {
            double[] xs = poly[0], ys = poly[1];
            for (int i = 0; i < xs.length; i++) {
                int j = (i + 1) % xs.length;
                if (!obs.segClearOf(new Coord2d(xs[i], ys[i]), new Coord2d(xs[j], ys[j]), 0.3))
                    return false;
            }
            if (obs.anyCentreIn(xs, ys)) return false;
        }
        return true;
    }

    /** Rings of standing spots tried when working a way round the load. Two
     *  would leave only the innermost and the leash itself, and in a passage the
     *  outer one is usually in the wall. */
    private static final int RINGS = 3;

    /**
     * Is the load standing ON the thing we came for?
     *
     * Asked of the load and the goal, and of nothing else. A cart parked in a
     * doorway is not arrived however near the doorway it is, because it is the
     * reason nobody can use it — that is the case worth catching, and it is
     * simply the load being where the goal is.
     *
     * Everything else is somebody else's question. Whether the puller can walk
     * to the goal from where they happen to be depends on walls and on which
     * side of the cart they are standing; folding that in here refuses hauls
     * that have plainly arrived because the last two tiles are awkward, and
     * there is an on-foot planner for the last two tiles.
     */
    private static boolean loadBlocks(Cart cart, Coord2d at, double ang, Coord2d goal) {
        for (double[][] poly : cart.outlinePolys(at, ang))
            if (Obstacles.poly(poly[0], poly[1]).dist(goal.x, goal.y)
                <= MoveProfile.FOOT_RADIUS)
                return true;
        return false;
    }

    /**
     * Everywhere the puller can get to without disturbing the load.
     *
     * Worked out once for a given load position, then asked many times — which
     * is the whole point. The old version answered one question at a time and
     * paid for a fresh search each time, so an expansion offering eight
     * directions ran eight searches over the same ground; a log line reading
     * "fifteen thousand moves tried, thirteen thousand refused for want of a
     * pulling side" is that cost and that answer, over and over.
     *
     * It also answered wrongly. It gave up the moment the straight line was
     * blocked by scenery rather than by the load, reasoning that going round the
     * load could not help — but going round the load is also going a different
     * way through the scenery, which is exactly what is needed in a passage
     * where the direct line clips a wall. That single short-circuit is what
     * turned "tight" into "impossible".
     */
    static final class Around {
        final Coord2d[] pt;
        final boolean[] ok;
        final Coord2d from;

        Around(Coord2d[] pt, boolean[] ok, Coord2d from) {
            this.pt = pt; this.ok = ok; this.from = from;
        }
    }

    /** Flood the ground round the load, from where the puller stands. */
    static Around around(Obstacles.Field obs, Cart cart, Coord2d at, double ang,
                         Coord2d from) {
        int n = ROUND * RINGS;
        Coord2d[] pt = new Coord2d[n];
        boolean[] usable = new boolean[n];
        int k = 0;
        for (int r = 0; r < RINGS; r++) {
            double rad = cart.extent() + MoveProfile.FOOT_RADIUS
                + ((cart.leash - cart.extent() - MoveProfile.FOOT_RADIUS) * r / (RINGS - 1.0));
            for (int i = 0; i < ROUND; i++) {
                Coord2d c = at.add(Coord2d.sc(i * 2 * Math.PI / ROUND, rad));
                pt[k] = c;
                usable[k] = obs.ptClear(c, MoveProfile.FOOT_RADIUS);
                k++;
            }
        }

        boolean[] seen = new boolean[n];
        int[] queue = new int[n];
        int head = 0, tail = 0;
        for (int i = 0; i < n; i++) {
            if (usable[i] && walk(obs, cart, at, ang, from, pt[i])) {
                seen[i] = true;
                queue[tail++] = i;
            }
        }
        while (head < tail) {
            int u = queue[head++];
            for (int v = 0; v < n; v++) {
                if (seen[v] || !usable[v]) continue;
                if (!walk(obs, cart, at, ang, pt[u], pt[v])) continue;
                seen[v] = true;
                queue[tail++] = v;
            }
        }
        return new Around(pt, seen, from);
    }

    /** Can the puller get to this spot, given where they can already get? */
    static boolean reaches(Obstacles.Field obs, Cart cart, Coord2d at, double ang,
                           Around a, Coord2d stand) {
        if (walk(obs, cart, at, ang, a.from, stand)) return true;
        for (int i = 0; i < a.pt.length; i++)
            if (a.ok[i] && walk(obs, cart, at, ang, a.pt[i], stand)) return true;
        return false;
    }

    private static boolean walk(Obstacles.Field obs, Cart cart, Coord2d at, double ang,
                                Coord2d a, Coord2d b) {
        return obs.segClear(a, b, MoveProfile.FOOT_RADIUS)
            && !crosses(cart, at, ang, a, b);
    }

    /**
     * Can the puller walk the last few paces, load parked where it stopped?
     *
     * A flood over quarter-tile ground, which is what walking is: round corners,
     * through gaps, never through the load — the parked cart is as solid to its
     * owner as any wall. Bounded to a box round the two points because that is
     * all that is being asked; this runs once, at the end of a search, not per
     * edge.
     *
     * Arriving is judged with a tile of slack. The doorstep of a cave mouth or a
     * shaft is often not standable ground itself, and demanding the flood land
     * exactly on it would refuse every doorway for being a doorway.
     */
    private static boolean strollable(Obstacles.Field obs, Cart cart,
                                      Coord2d loadAt, double ang,
                                      Coord2d from, Coord2d to) {
        double cell = MCache.tilesz.x / 4;
        double pad = GOOD_ENOUGH;
        double x0 = Math.min(from.x, to.x) - pad, x1 = Math.max(from.x, to.x) + pad;
        double y0 = Math.min(from.y, to.y) - pad, y1 = Math.max(from.y, to.y) + pad;
        int w = (int) Math.ceil((x1 - x0) / cell) + 1;
        int h = (int) Math.ceil((y1 - y0) / cell) + 1;
        if (w <= 0 || h <= 0 || (long) w * h > 40000) return false;

        java.util.List<double[][]> load = cart.outlinePolys(loadAt, ang);
        double near = MCache.tilesz.x;

        boolean[] seen = new boolean[w * h];
        int[] queue = new int[w * h];
        int head = 0, tail = 0;
        int sx = (int) ((from.x - x0) / cell), sy = (int) ((from.y - y0) / cell);
        if (sx < 0 || sy < 0 || sx >= w || sy >= h) return false;
        seen[(sy * w) + sx] = true;
        queue[tail++] = (sy * w) + sx;

        while (head < tail) {
            int i = queue[head++];
            int cx = i % w, cy = i / w;
            Coord2d p = new Coord2d(x0 + (cx * cell), y0 + (cy * cell));
            if (p.dist(to) <= near) return true;
            for (int k = 0; k < 4; k++) {
                int nx = cx + ((k == 0) ? 1 : (k == 1) ? -1 : 0);
                int ny = cy + ((k == 2) ? 1 : (k == 3) ? -1 : 0);
                if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                int j = (ny * w) + nx;
                if (seen[j]) continue;
                seen[j] = true;
                Coord2d n = new Coord2d(x0 + (nx * cell), y0 + (ny * cell));
                if (!obs.ptClear(n, MoveProfile.FOOT_RADIUS)) continue;
                if (!obs.groundOk(p, n, MoveProfile.FOOT_RADIUS)) continue;
                boolean inLoad = false;
                for (double[][] poly : load) {
                    if (Obstacles.poly(poly[0], poly[1]).dist(n.x, n.y, n.x, n.y)
                        <= MoveProfile.FOOT_RADIUS) { inLoad = true; break; }
                }
                if (inLoad) continue;
                queue[tail++] = j;
            }
        }
        return false;
    }

    /** Does this run pass through the load itself? */
    private static boolean crosses(Cart cart, Coord2d at, double ang, Coord2d a, Coord2d b) {
        for (double[][] poly : cart.outlinePolys(at, ang))
            if (Obstacles.poly(poly[0], poly[1]).dist(a.x, a.y, b.x, b.y)
                <= MoveProfile.FOOT_RADIUS)
                return true;
        return false;
    }


    /**
     * The single step that gets round the load, or null if none is needed.
     *
     * The SHORTEST such step, which matters more than it sounds. Taking the
     * first direction that happens to work means taking whichever way round the
     * loop counter reached first — east, usually — so a character standing one
     * step from where they need to be is sent the long way round the cart, or
     * straight past the back of it. Walk, turn about, run behind the load, get
     * blocked by it, think again.
     */
    private static Coord2d wayRound(Obstacles.Field obs, Cart cart, Coord2d at, double ang,
                                    Coord2d from, Coord2d to) {
        if (walk(obs, cart, at, ang, from, to)) return null;
        Coord2d best = null;
        double bestLen = Double.MAX_VALUE;
        for (int i = 0; i < ROUND; i++) {
            Coord2d via = at.add(Coord2d.sc(i * 2 * Math.PI / ROUND, cart.leash * 0.85));
            double len = from.dist(via) + via.dist(to);
            if (len >= bestLen) continue;
            if (!obs.ptClear(via, MoveProfile.FOOT_RADIUS)) continue;
            if (!walk(obs, cart, at, ang, from, via)) continue;
            if (!walk(obs, cart, at, ang, via, to)) continue;
            best = via;
            bestLen = len;
        }
        return best;
    }

}
