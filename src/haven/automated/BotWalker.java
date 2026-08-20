package haven.automated;

import haven.*;
import haven.automated.areas.BotAreaManager;
import haven.automated.areas.MarkedArea;

import static haven.MCache.tilesz;
import static haven.OCache.posres;
import haven.Locked;
import haven.MapFile;

import java.awt.Color;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Meta-pathfinder for long bot journeys.
 *
 * The ctrl+shift+click A* pathfinder is the local mover: excellent at rounding
 * gobs and terrain, but only within its ±44-tile grid. BotWalker plans ABOVE it:
 * a tile-level A* over the MCache (the same tile data the mining bot scans),
 * spanning every loaded grid, produces a route of arbitrary length; short
 * pf legs are then issued along that route. As walking streams new grids in,
 * the plan extends on the next leg — so destinations far beyond render
 * distance are reached by construction, not luck.
 *
 * Hazards (dangerous animals, user-marked Danger areas) are baked into the
 * tile plan as blocked circles. If a route exists only THROUGH a hazard (cave
 * chokepoint), the walker holds at a safe distance and waits for it to move —
 * it never gives up because of an animal.
 *
 * Run on the calling bot's thread; blocks until arrival, abort, or interrupt.
 */
public class BotWalker {
    private static final double TILE = tilesz.x; // 11.0

    /** Length of each local pf leg, in tiles along the planned route. */
    private static final int LEG_TILES = 8;
    /** Node expansion budget per tile-level plan (safety cap on CPU). */
    private static final int PLAN_BUDGET = 30_000;

    /** Soft keep-out distance (tiles) from hazards; plans route around this.
     *  A blocked walk waits until this ring is clear before resuming. */
    public double keepTiles = 12;
    /** Hard panic distance (tiles): mid-leg breach halts movement immediately. */
    public double panicTiles = 7;
    /** Path blocked by an animal for longer than this → hearth home and stop. */
    public long dangerTimeoutMs = 120_000;
    /** Treat other players as dangers too. */
    public boolean avoidPlayers = false;
    /**
     * Master switch for emergency behaviour. True (bot default): kiting,
     * cornered-escape sprints, cave-portal transits and hearth-home are all
     * available. False (manual/exploration walking): the route is still planned
     * AROUND animals and keeps its distance, but a fully blocked path simply
     * stops the walk with {@link Result#BLOCKED} — the player never gets
     * dragged into a flee, through a cave, or teleported home unexpectedly.
     */
    public boolean allowEscape = true;
    /** Arrival tolerance in tiles. */
    public double arriveTolTiles = 2;

    /** Don't re-issue a hold move unless it differs by this many tiles. */
    private static final double REPATH_TOL_TILES = 3;
    /** Poll cadence (ms) while walking or holding. */
    private static final int POLL_MS = 100;
    /** Hard guarantee: a held route is rebuilt from fresh animal positions at
     *  least this often, even if all ordinary hold state remains unchanged. */
    private static final long HOLD_ROUTE_RECHECK_MS = 30_000;

    // ── Breadcrumb trail (for rewind-out-of-a-dead-end) ────────────────────────
    /** Drop a breadcrumb roughly every this many tiles actually walked. */
    private static final double BREADCRUMB_MIN_TILES = 5;
    /** Cap so a very long journey doesn't grow this unboundedly. */
    private static final int MAX_TRAIL = 80;
    /** Maximum breadcrumb legs inspected per rewind recovery. */
    private static final int REWIND_STEPS = 3;
    private static final double TRACE_SAMPLE_TILES = 0.5;
    private static final int MAX_WALKED_LEGS = 80;
    /** Radius (tiles) of the no-go blob stamped on a stuck spot so the next plan
     *  routes a genuinely different way instead of straight back into it. */
    private static final int STUCK_AVOID_RADIUS = 4;
    /** Give up only after this many verified rewind/escape recovery rounds. */
    private static final int MAX_REWIND_ATTEMPTS = 5;

    public enum Result {
        ARRIVED, DANGER_TIMEOUT, STUCK, NO_PLAYER, INTERRUPTED,
        /** Internal: coordinate space changed (portal transit + return); the
         *  destination must be re-resolved and the walk restarted. */
        REROUTED,
        /** Escaped twice and the path stayed blocked — hearthed home, bot stops. */
        HEARTHED,
        /** allowEscape=false and the route is blocked by an animal: stopped in
         *  place and reported, with no fleeing/escaping/hearthing attempted. */
        BLOCKED
    }

    private enum PortalRouteResult { NOT_FOUND, TRANSITED, FAILED }

    private final GameUI gui;
    private boolean holding = false;
    private long nextHoldRouteRecheck = 0;
    private boolean holdRetreatDone = false;
    private boolean animalHoldActive = false;
    private String animalHoldMessage = null;
    /** Optional live-status consumer (the Bot Areas window label). Everything
     *  worth knowing lands here as well as in chat; countdowns update here
     *  continuously without spamming chat. */
    public java.util.function.Consumer<String> statusSink = null;

    /** UI-only status line (no chat). */
    private void status(String s) {
        if (statusSink != null) statusSink.accept(s);
    }

    /** Chat + UI status. */
    private void msg(String s, Color c) {
        gui.msg(s, c);
        status(s);
    }
    /** Positions actually walked through this walk, oldest first. */
    private final Deque<Coord2d> trail = new ArrayDeque<>();
    /** Actual sampled movement, grouped by local walking leg. */
    private final Deque<List<Coord2d>> walkedLegs = new ArrayDeque<>();
    private boolean replayingWalkedPath = false;
    private int rewindAttempts = 0;
    /** Flee targets that produced no movement (wall pockets the local pf can't
     *  reach); skipped on subsequent kite picks until we actually move again. */
    private final List<Coord2d> fleeBlacklist = new ArrayList<>();
    /** Tiles temporarily treated as walls after getting stuck there, forcing the
     *  planner onto a different route. Cleared on real forward progress. */
    private final Set<Coord> avoidTiles = new HashSet<>();
    /** Per-walk memory prevents the same failed ridge edge from creating an
     *  approach/retreat loop forever. */
    private final Map<String, Integer> cliffEdgeAttempts = new HashMap<>();
    private final Set<String> rejectedCliffEdges = new HashSet<>();
    /** Wall-clock stuck tracking: last time/place we moved a meaningful amount.
     *  Terrain-stuck is judged by "no movement for STUCK_TIMEOUT_MS", NOT by a
     *  per-leg counter — a cliff climb is a legitimate multi-second stationary
     *  stretch and must not be mistaken for being stuck. */
    private long lastAdvanceTime = 0;
    private Coord2d lastAdvancePos = null;
    private long lastNetProgressTime = 0;   // last time we got closer to the goal
    private static final long STUCK_TIMEOUT_MS = 45_000;     // frozen → wedged
    private static final long NET_STUCK_TIMEOUT_MS = 90_000; // moving but never nearer → reroute
    private static final double ADVANCE_TILES = 1.5;
    /** Adaptive leg length: shrinks when a leg makes poor NET progress (the local
     *  pf couldn't reach a far waypoint — typical of a cliff that must be climbed
     *  one step at a time) and regrows on clean progress. Lets the walker inch
     *  across a climb instead of chording a far click it can't complete. */
    private double legReachTiles = LEG_TILES;
    /** Consecutive legs with zero movement before we call it terrain-stuck and
     *  reroute — the "ping 5 times then try another way" behaviour. */
    private int frozenLegs = 0;
    private static final int FROZEN_LEG_LIMIT = 5;
    /** Sustained crawl usually means the local pathfinder is rubbing against a
     *  wall or ridge. Detect it before the ordinary 45-second stuck timeout. */
    private static final long SLOW_MOVE_WINDOW_MS = 4_000;
    private static final double SLOW_MOVE_MAX_TILES = 1.0;
    private static final double SLOW_MOVE_MIN_REMAINING_TILES = 3.0;

    /** Extra planning cost (in tiles) for stepping across a cliff: prefer routing
     *  around when a reasonable detour exists, but still cross when it's the only
     *  way. Not a wall — cliffs are climbable, just risky. */
    private static final double CLIFF_CROSS_COST = 40;
    /** Back away this far on the cliff normal before crossing. */
    private static final int CLIFF_APPROACH_TILES = 5;
    /** After actually climbing a cliff, keep going this many tiles in the climb
     *  direction before re-planning — standing at the cliff edge is what causes
     *  the post-climb stuck/thrash. */
    private static final double CLIFF_CLEAR_TILES = 5;
    /** A signed player-Z change of +20 or -20 units indicates a completed cliff
     *  climb/descent and pauses all further BotWalker movement. */
    private static final double Z_CHANGE_THRESHOLD = 20.0;
    private static final long Z_CHANGE_PAUSE_MS = 5_000;
    private Double lastPlayerZ = null;
    /** While true, planning/flee refuses water and swamp tiles — you don't
     *  escape an animal by wading into a bog. Set for kiting and escape. */
    private boolean avoidWetTiles = false;
    /** Arrival point of an escape portal transit on the FAR side; non-null means
     *  we're displaced to another level and must return through it to resume. */
    private Coord2d returnPortalArrival = null;
    /** When the outbound transit happened; gates the cool-off wait. */
    private long displacedSince = 0;
    /** Outbound portal escapes this walk; 2 blocked cycles = hearth home. */
    private int portalEscapes = 0;

    /** Cool-off after a portal escape before walking back in (animal calms/leaves). */
    private static final long PORTAL_RETRY_WAIT_MS = 120_000;

    // Portal-crossing memory lives in BotAreaManager: persisted to disk with
    // the areas, and fed both by bot transits (usePortal) and by the manager's
    // passive watcher that notices the player walking through portals manually.

    public BotWalker(GameUI gui) {
        this.gui = gui;
    }

    public Result walkToArea(MarkedArea area) throws InterruptedException {
        portalEscapes = 0;
        returnPortalArrival = null;
        int portalRouteAttempts = 0;
        PortalRouteResult lastPortalAttempt = PortalRouteResult.NOT_FOUND;
        while (true) {
            // Re-read the center on every (re)start: the area's absolute coords
            // are re-anchored by the manager after level transitions, so a
            // REROUTED walk must not reuse the stale pre-transit position.
            // Patience: after a portal transit the anchor grid has to stream in
            // and the 2s resolver pass has to see it — 5s was not enough and
            // ended walks with a spurious "not loaded" STUCK.
            // Resolve anywhere on the same explored segment — the target grid
            // need not be loaded; the persistent map places it and the tile A*
            // streams terrain in as it walks. This is what makes "walk to" reach
            // any distance on the same landmass.
            Coord2d c = resolveAreaAnywhere(area);
            if (c == null) {
                // Give the 2s resolver one quick pass — enough when the grid is
                // actually loaded and just hasn't been scanned yet.
                for (int i = 0; i < 6 && (c = resolveAreaAnywhere(area)) == null; i++) {
                    status("Checking where '" + area.name + "' is...");
                    Thread.sleep(500);
                }
            }
            if (c == null) {
                // Still unresolved → the area is on ANOTHER segment (inside a
                // cave / other level). Take a remembered portal route toward it
                // immediately — when the user says walk, we walk.
                lastPortalAttempt = PortalRouteResult.NOT_FOUND;
                if (portalRouteAttempts < 3) {
                    lastPortalAttempt = tryRememberedPortalRoute(area);
                }
                if (lastPortalAttempt == PortalRouteResult.TRANSITED) {
                    portalRouteAttempts++;
                    for (int i = 0; i < 60 && (c = resolveAreaAnywhere(area)) == null; i++) {
                        status("Transited — waiting for '" + area.name + "'s map grid ("
                            + (30 - i / 2) + "s left)...");
                        Thread.sleep(500);
                    }
                    if (c == null) continue; // maybe another hop gets us there
                }
            }
            if (c == null) {
                if (lastPortalAttempt == PortalRouteResult.FAILED) {
                    gui.error("Reached the remembered portal for '" + area.name
                        + "', but cave entry failed after retries.");
                    status("FAILED: remembered cave reached, but interaction did not transit");
                } else {
                    gui.error("Area '" + area.name + "' is on another map level (e.g. inside a cave) "
                        + "and no remembered portal route leads there yet. Walk through that cave/portal "
                        + "once so the route can be learned.");
                    status("FAILED: '" + area.name + "' is behind an unknown portal. Walk through it once to learn the route.");
                }
                return Result.STUCK;
            }
            Result r = walkTo(c);
            if (r != Result.REROUTED)
                return r;
            msg("BotWalker: back on track — resuming to '" + area.name + "'", Color.WHITE);
        }
    }

    /**
     * The destination's grid isn't on this level. Consult the session's learned
     * portal crossings: any crossing with one endpoint resolvable HERE and the
     * other endpoint NOT resolvable leads off-level — walk to the near endpoint
     * and transit. True if a transit happened (caller re-checks resolution).
     */
    private static final class PortalHop {
        final long fromSegment, toSegment;
        final long[] here, there;
        PortalHop(long fromSegment, long toSegment, long[] here, long[] there) {
            this.fromSegment = fromSegment;
            this.toSegment = toSegment;
            this.here = here;
            this.there = there;
        }
    }

    /** First crossing on the remembered segment-graph route from player level
     *  to destination level. A cave exit learned after marking an area therefore
     *  becomes the reverse entrance automatically on every later session. */
    private PortalHop firstPortalHopToward(long targetGridId) {
        Gob me = gui.map.player();
        if (me == null || gui.botAreaManager == null) return null;
        long[] playerAnchor = gridAnchor(me.rc);
        if (playerAnchor == null) return null;
        Long startSegment = mapSegment(playerAnchor[0]);
        Long targetSegment = mapSegment(targetGridId);
        if (startSegment == null || targetSegment == null
                || startSegment.longValue() == targetSegment.longValue())
            return null;

        Deque<Long> queue = new ArrayDeque<>();
        Set<Long> seen = new HashSet<>();
        Map<Long, PortalHop> enteredBy = new HashMap<>();
        queue.add(startSegment);
        seen.add(startSegment);

        while (!queue.isEmpty() && !seen.contains(targetSegment)) {
            long segment = queue.removeFirst();
            for (BotAreaManager.Crossing crossing : gui.botAreaManager.getCrossings()) {
                Long sa = mapSegment(crossing.a[0]);
                Long sb = mapSegment(crossing.b[0]);
                if (sa == null || sb == null || sa.longValue() == sb.longValue()) continue;
                long next;
                long[] here, there;
                if (sa.longValue() == segment) {
                    next = sb;
                    here = crossing.a;
                    there = crossing.b;
                } else if (sb.longValue() == segment) {
                    next = sa;
                    here = crossing.b;
                    there = crossing.a;
                } else {
                    continue;
                }
                if (!seen.add(next)) continue;
                enteredBy.put(next, new PortalHop(segment, next, here, there));
                queue.addLast(next);
            }
        }
        if (!seen.contains(targetSegment)) return null;

        PortalHop first = enteredBy.get(targetSegment);
        while (first != null && first.fromSegment != startSegment.longValue())
            first = enteredBy.get(first.fromSegment);
        return first;
    }

    private Long mapSegment(long gridId) {
        if (gui.mapfile == null || gui.mapfile.file == null) return null;
        MapFile file = gui.mapfile.file;
        try (Locked lk = new Locked(file.lock.readLock())) {
            MapFile.GridInfo info = file.gridinfo.get(gridId);
            return info == null ? null : info.seg;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private PortalRouteResult tryRememberedPortalRoute(MarkedArea area) throws InterruptedException {
        Gob me = gui.map.player();
        if (me == null || gui.botAreaManager == null) return PortalRouteResult.NOT_FOUND;
        Coord2d best = null;
        double bestD = Double.MAX_VALUE;
        PortalHop hop = firstPortalHopToward(area.gridId);
        if (hop != null) {
            best = resolveAnchorAnywhere(hop.here);
            if (best != null) bestD = best.dist(me.rc);
        } else if (mapSegment(area.gridId) == null) {
            // Legacy fallback while MapFile grid metadata is still loading.
            for (BotAreaManager.Crossing c : gui.botAreaManager.getCrossings()) {
                for (long[][] pair : new long[][][]{{c.a, c.b}, {c.b, c.a}}) {
                    Coord2d here = resolveAnchorAnywhere(pair[0]);
                    if (here == null || resolveAnchorAnywhere(pair[1]) != null) continue;
                    double d = here.dist(me.rc);
                    if (d < bestD) { bestD = d; best = here; }
                }
            }
        }
        if (best == null) return PortalRouteResult.NOT_FOUND;
        msg("BotWalker: '" + area.name + "' is on another level — taking the remembered portal ("
            + Math.round(bestD / TILE) + " tiles away)", Color.WHITE);
        Result r = walkTo(best);
        if (r != Result.ARRIVED && r != Result.REROUTED) return PortalRouteResult.FAILED;
        me = gui.map.player();
        if (me == null) return PortalRouteResult.FAILED;
        // Find the portal gob near the remembered endpoint and go through.
        Gob portal = null;
        double bd = 8 * TILE;
        for (Gob gob : Utils.getAllGobs(gui)) {
            try {
                Resource res = gob.getres();
                if (res == null || !ESCAPE_PORTALS.contains(res.name)) continue;
            } catch (Loading l) {
                continue;
            }
            double d = gob.rc.dist(best);
            if (d < bd) { bd = d; portal = gob; }
        }
        if (portal == null) {
            msg("BotWalker: no portal found at the remembered spot", Color.YELLOW);
            return PortalRouteResult.FAILED;
        }
        // An animal camping this portal blocks deliberate travel too: stand off
        // and wait up to the blocked timeout (2 min) for it to move before
        // giving up on this route attempt.
        long waitStart = System.currentTimeMillis();
        while (nearestWithin(dangers(), portal.rc, keepTiles) != null) {
            if (System.currentTimeMillis() - waitStart > dangerTimeoutMs) {
                msg("BotWalker: portal stayed blocked by an animal — giving up this route", Color.YELLOW);
                return PortalRouteResult.FAILED;
            }
            status("Animal at the portal — waiting for it to move ("
                + ((dangerTimeoutMs - (System.currentTimeMillis() - waitStart)) / 1000) + "s left)");
            me = gui.map.player();
            if (me == null) return PortalRouteResult.FAILED;
            Coord2d flee = fleePoint(me.rc, dangers());
            if (flee != null && me.rc.dist(flee) / TILE > FLEE_REPATH_TOL_TILES)
                runLeg(flee.floor(), dangers(), true);
            else {
                ensureStopped();
                Thread.sleep(1000);
            }
        }
        return usePortal(portal, false) != null
            ? PortalRouteResult.TRANSITED : PortalRouteResult.FAILED;
    }

    /** Walk to a world coordinate by chaining pf legs along a tile-level plan. */
    public Result walkTo(Coord2d dest) throws InterruptedException {
        long blockedSince = -1;
        boolean announcedBlock = false;
        trail.clear();
        walkedLegs.clear();
        replayingWalkedPath = false;
        rewindAttempts = 0;
        fleeBlacklist.clear();
        avoidTiles.clear();
        cliffEdgeAttempts.clear();
        rejectedCliffEdges.clear();
        lastAdvanceTime = System.currentTimeMillis();
        lastNetProgressTime = System.currentTimeMillis();
        lastAdvancePos = null;
        legReachTiles = LEG_TILES;
        frozenLegs = 0;
        nextHoldRouteRecheck = 0;
        holdRetreatDone = false;
        animalHoldActive = false;
        animalHoldMessage = null;

        while (true) {
            if (Thread.interrupted())
                throw new InterruptedException();
            Gob player = gui.map.player();
            if (player == null) return Result.NO_PLAYER;

            // Climbing a cliff: a multi-second animation with no movement. Stand
            // by until it finishes — issuing moves or counting it as no-progress
            // would mistake the climb for being stuck.
            if (isClimbing()) { waitWhileClimbing(); continue; }

            Coord2d pos = player.rc;

            // Wall-clock advance tracking: any real displacement (walking OR a
            // climb that finally carries us up) resets the stuck timer.
            if (lastAdvancePos == null || pos.dist(lastAdvancePos) / TILE > ADVANCE_TILES) {
                lastAdvancePos = pos;
                lastAdvanceTime = System.currentTimeMillis();
            }
            boolean stuckTimedOut = System.currentTimeMillis() - lastAdvanceTime > STUCK_TIMEOUT_MS;

            // ── Displaced through an escape portal? ──────────────────────────
            // dest belongs to the level we came FROM — nothing here can match
            // it. Sit out a cool-off (the animal needs time to calm down or
            // wander off), then go back through and report REROUTED so the
            // caller re-resolves the destination. If we end up escaping a
            // SECOND time, the path is genuinely contested — hearth home and
            // stop instead of ping-ponging through the portal forever.
            if (returnPortalArrival != null) {
                List<Hazard> ds = dangers();
                if (nearestWithin(ds, pos, ESCAPE_CLEAR_TILES) != null || inCombat()) {
                    // Animal followed us through / still on us: keep kiting here.
                    Result r = holdAtSafeDistance(pos, dest, ds, blockedSince, announcedBlock,
                            "waiting on far side of portal until it's safe to return");
                    if (r != null) return r;
                    if (blockedSince < 0) blockedSince = System.currentTimeMillis();
                    announcedBlock = true;
                } else if (portalEscapes >= 2) {
                    // Second blocked cycle and we're finally safe (hearth travel
                    // is refused while aggroed): give up on this route entirely.
                    msg("BotWalker: path still blocked after retry — hearthing home", Color.RED);
                    gui.act("travel", "hearth");
                    return Result.HEARTHED;
                } else if (System.currentTimeMillis() - displacedSince < PORTAL_RETRY_WAIT_MS) {
                    // Safe out here — wait out the cool-off before re-entering.
                    long left = (PORTAL_RETRY_WAIT_MS - (System.currentTimeMillis() - displacedSince)) / 1000;
                    if (!announcedBlock) {
                        msg("BotWalker: safe — cool-off " + left + "s before re-entering the portal", Color.WHITE);
                        announcedBlock = true;
                    }
                    status("Cool-off: re-entering portal in " + left + "s (animal needs time to leave)");
                    ensureStopped();
                    Thread.sleep(1000);
                } else if (nearestWithin(ds, returnPortalArrival, keepTiles + 2) != null) {
                    // A NEW animal is camping the portal mouth on THIS side —
                    // anything can appear at any time, also out here. Don't walk
                    // into it: stand off and run the same 2-minute blocked clock.
                    if (blockedSince < 0) blockedSince = System.currentTimeMillis();
                    status("Portal is blocked by an animal — waiting at safe distance ("
                        + Math.max(0, (dangerTimeoutMs - (System.currentTimeMillis() - blockedSince)) / 1000)
                        + "s until hearth)");
                    Result r = holdAtSafeDistance(pos, dest, ds, blockedSince, announcedBlock,
                            "an animal is at the portal — waiting at safe distance");
                    if (r != null) return r;
                    announcedBlock = true;
                    r = blockedHearthCheck(blockedSince);
                    if (r != null) return r;
                } else {
                    announcedBlock = false;
                    blockedSince = -1;
                    status("Heading back through the portal...");
                    if (returnThroughPortal()) {
                        returnPortalArrival = null;
                        return Result.REROUTED;
                    }
                    // Couldn't get back through yet — retry next iteration.
                    Thread.sleep(500);
                }
                continue;
            }

            if (pos.dist(dest) / TILE <= arriveTolTiles)
                return Result.ARRIVED;

            // Breadcrumb: every ~BREADCRUMB_MIN_TILES actually walked (forward
            // progress or kiting detours alike), so a rewind can retrace the real
            // path taken, not just a straight line back toward the start.
            if (trail.isEmpty() || trail.peekLast().dist(pos) / TILE >= BREADCRUMB_MIN_TILES) {
                trail.addLast(pos);
                if (trail.size() > MAX_TRAIL) trail.removeFirst();
            }

            List<Hazard> dangers = dangers();

            // A latched hold owns movement until its 30-second recheck. Without
            // this gate, the outer loop tries another safe prefix every 150 ms,
            // resets the announcement flag, then backs up again forever.
            if (animalHoldActive) {
                String holdMsg = animalHoldMessage == null
                    ? "path blocked by animal — waiting at safe distance"
                    : animalHoldMessage;
                Result r = holdAtSafeDistance(pos, dest, dangers, blockedSince, true, holdMsg);
                if (r != null) return r;
                if (blockedSince < 0) blockedSince = System.currentTimeMillis();
                announcedBlock = true;
                r = blockedHearthCheck(blockedSince);
                if (r != null) return r;
                continue;
            }

            // ── Destination itself unsafe → hold nearby until it clears ───────
            if (nearestWithin(dangers, dest, keepTiles) != null) {
                // Unsafe destination does not mean unsafe journey. Keep walking
                // along every clear prefix, stopping only at the keep-out edge.
                if (advanceSafely(pos, dangers,
                        planRoute(pos.floor(tilesz), dest.floor(tilesz), dangers))) {
                    blockedSince = -1;
                    announcedBlock = false;
                    continue;
                }
                Result r = holdAtSafeDistance(pos, dest, dangers, blockedSince, announcedBlock,
                        "destination blocked — holding at safe distance");
                if (r != null) return r;
                if (blockedSince < 0) blockedSince = System.currentTimeMillis();
                announcedBlock = true;
                r = blockedHearthCheck(blockedSince);
                if (r != null) return r;
                continue;
            }

            // ── Plan: tile-level A* over all loaded grids ─────────────────────
            Coord startTile = pos.floor(tilesz);
            Coord destTile = dest.floor(tilesz);

            Plan plan = planRoute(startTile, destTile, dangers);

            // Search budget exhaustion is not an animal block. Retry wider and
            // follow the best open A* frontier before considering a wait.
            if (!plan.canAdvance() && plan.end == PlanEnd.BUDGET)
                plan = planRoute(startTile, destTile, dangers, PLAN_BUDGET * 4);

            if (!plan.canAdvance()) {
                // Only an exhausted safe search plus a complete terrain-only
                // route proves the keep ring is the disconnecting obstacle.
                Plan free = planRoute(startTile, destTile, List.of());
                if (!free.canAdvance() && free.end == PlanEnd.BUDGET)
                    free = planRoute(startTile, destTile, List.of(), PLAN_BUDGET * 4);
                if (free.canAdvance()) {
                    // Follow its safe prefix. A distant or off-route animal must
                    // not freeze movement because only a later section is blocked.
                    if (advanceSafely(pos, dangers, free)) {
                        blockedSince = -1;
                        announcedBlock = false;
                        continue;
                    }
                    if (plan.end == PlanEnd.EXHAUSTED && free.reachedGoal()) {
                        Result r = holdAtSafeDistance(pos, dest, dangers, blockedSince, announcedBlock,
                                "path blocked by animal — waiting at safe distance");
                        if (r != null) return r;
                        if (blockedSince < 0) blockedSince = System.currentTimeMillis();
                        announcedBlock = true;
                        r = blockedHearthCheck(blockedSince);
                        if (r != null) return r;
                        continue;
                    }
                }
                // Partial, unloaded, or budget-limited terrain routes do not
                // prove an animal block. Recover/explore instead of standing.
                // Only escalate after a sustained no-movement stretch (rides out
                // climbs); nudge with unstuck in the meantime.
                if (stuckTimedOut) {
                    Result r = handleStuck();
                    if (r != null) return r;
                    continue;
                }
                AUtils.unstuck(gui);
                Thread.sleep(400);
                continue;
            }

            // (blockedSince is only reset on REAL progress, in the leg-outcome
            // branch below — a closest-approach plan "succeeds" even while an
            // animal blocks the route, and resetting here would restart the
            // 2-minute hearth clock every iteration.)

            // ── Execute: pf leg to a waypoint along the path ──────────────────
            // Farthest path tile within LEG_TILES whose straight segment from the
            // player keeps out of the hard panic zone (the local pf ignores our
            // hazards, so a corner-cut mustn't reach an animal). Null means even
            // the first hop hugs a hazard too tightly → hold and wait instead of
            // clicking uselessly in place.
            Coord wpTile = null;
            CliffCrossing cliff = firstCliffCrossing(pos, plan.path);
            if (cliff != null) {
                // No five-tile alignment/back-up phase. The direct helper keeps
                // the current lateral coordinate and clicks cardinally through.
                wpTile = cliff.exit;
            }
            if (wpTile == null && cliff == null)
                wpTile = pickWaypoint(pos, plan.path, dangers);
            if (wpTile == null && cliff == null && plan.end == PlanEnd.BUDGET) {
                plan = planRoute(startTile, destTile, dangers, PLAN_BUDGET * 4);
                if (plan.canAdvance())
                    wpTile = pickWaypoint(pos, plan.path, dangers);
            }
            if (wpTile == null && cliff == null && plan.canAdvance()) {
                // Closest/frontier fallbacks are sometimes only one tile long.
                // MIN_LEG_TILES rejects those even though they are the first
                // safe step around the buffer. Take that short A* step instead.
                wpTile = pickSafeMicroWaypoint(pos, plan.path, dangers);
                if (wpTile != null)
                    status("Routing around danger zone — taking short safe step");
            }
            if (wpTile == null) {
                // A long compressed segment may fail while a shorter terrain leg
                // remains safe. Try that safe prefix before entering hold mode.
                Plan free = planRoute(startTile, destTile, List.of());
                if (!free.canAdvance() && free.end == PlanEnd.BUDGET)
                    free = planRoute(startTile, destTile, List.of(), PLAN_BUDGET * 4);
                if (advanceSafely(pos, dangers, free)) {
                    blockedSince = -1;
                    announcedBlock = false;
                    continue;
                }
                if (plan.end == PlanEnd.EXHAUSTED && free.reachedGoal()) {
                    Result r = holdAtSafeDistance(pos, dest, dangers, blockedSince, announcedBlock,
                            "all safe detours exhausted — waiting for animal to move");
                    if (r != null) return r;
                    if (blockedSince < 0) blockedSince = System.currentTimeMillis();
                    announcedBlock = true;
                    r = blockedHearthCheck(blockedSince);
                    if (r != null) return r;
                } else {
                    status("Safe detour still unresolved — replanning instead of holding");
                    AUtils.unstuck(gui);
                    Thread.sleep(250);
                }
                continue;
            }
            double before = pos.dist(dest);

            if (cliff != null) {
                String edge = cliffEdgeKey(cliff.from, cliff.to);
                int attempt = cliffEdgeAttempts.merge(edge, 1, Integer::sum);
                status(attempt == 1
                    ? "Crossing cliff straight through - no alignment/backtracking"
                    : "Repeated cliff edge - retrying direct crossing once");
                Leg direct = crossCliffDirect(cliff, dangers);
                if (direct == Leg.NO_PLAYER) return Result.NO_PLAYER;
                if (direct == Leg.DANGER) {
                    cliffEdgeAttempts.put(edge, attempt - 1);
                    continue;
                }
                if (direct == Leg.PROGRESS) {
                    cliffEdgeAttempts.remove(edge);
                    continue;
                }
                if (attempt >= 2) {
                    rejectedCliffEdges.add(edge);
                    status("Same cliff loop failed twice - choosing a different crossing");
                } else {
                    status("Direct cliff crossing did not take - one direct retry allowed");
                }
                continue;
            }

            // If already inside panic range, this validated micro-step is an
            // egress; do not let normal panic polling cancel it before movement.
            boolean panicEgress = nearestWithin(dangers, pos, panicTiles) != null;
            // A deliberate cliff crossing may move slowly before the climb flag
            // appears. Do not mistake that for wall-rubbing and rewind it.
            Leg leg = runLeg(tileCenter(wpTile), dangers, panicEgress, cliff == null);
            if (leg == Leg.NO_PLAYER) return Result.NO_PLAYER;
            if (leg == Leg.DANGER) continue; // re-plan around it
            if (leg == Leg.SLOW) {
                Coord2d slowAt = gui.map.player() == null ? pos : gui.map.player().rc;
                recoverFromSlowMovement(slowAt, tileCenter2d(wpTile), dangers);
                continue;
            }

            Gob p2 = gui.map.player();
            if (p2 == null) return Result.NO_PLAYER;

            // ── Post-climb clearance ─────────────────────────────────────────
            // If that leg carried us across a cliff edge, do NOT stop at the
            // rim: push CLIFF_CLEAR_TILES further in the climb direction first.
            // Standing at the edge is what caused the up/down thrash — the next
            // plan would flip back over. Clearing away makes crossings stick.
            if (pos.dist(p2.rc) / TILE > 0.5 && crossedCliff(pos, p2.rc)) {
                if (cliff != null)
                    cliffEdgeAttempts.remove(cliffEdgeKey(cliff.from, cliff.to));
                Coord2d dir = p2.rc.sub(pos).norm();
                Coord2d clearSpot = p2.rc.add(dir.mul(CLIFF_CLEAR_TILES * TILE));
                status("Climbed a cliff — moving " + (int) CLIFF_CLEAR_TILES
                    + " tiles clear before continuing");
                runLeg(clearSpot.floor(), dangers());
                continue; // re-plan from the cleared position
            }

            double gained = before - p2.rc.dist(dest);

            // Progress = moved toward goal OR toward the plan's frontier (a
            // closest-approach plan can legitimately walk "sideways" while it
            // skirts a lake; measure by distance walked instead).
            double movedTiles = pos.dist(p2.rc) / TILE;
            if (gained > 1 * TILE)
                lastNetProgressTime = System.currentTimeMillis();
            boolean netStuck = System.currentTimeMillis() - lastNetProgressTime > NET_STUCK_TIMEOUT_MS;
            if (gained > 1 * TILE || movedTiles > 5) {
                blockedSince = -1;
                announcedBlock = false;
                frozenLegs = 0;
                legReachTiles = Math.min(LEG_TILES, legReachTiles + 2); // regrow
                // Real forward progress: once we clear the last stuck spot by a
                // margin, drop the avoid-blob so it can't wall off the goal.
                if (!avoidTiles.isEmpty() && farFromAvoid(p2.rc))
                    avoidTiles.clear();
            } else if (movedTiles > ADVANCE_TILES && !netStuck) {
                // We MOVED but didn't net progress toward the goal — classic
                // cliff-climb / awkward-terrain case where the local pf can't
                // complete a far click. Because we ARE moving this is neither a
                // stuck nor an animal block: inch across and stay patient.
                frozenLegs = 0;
                legReachTiles = Math.max(MIN_LEG_TILES, legReachTiles / 2);
                status("Working across tricky terrain (climb?) — taking it in short steps");
            } else {
                // FROZEN: the leg produced no movement at all. By now the plan is
                // already hazard-free (real animal blocks are caught before the
                // leg runs — the chokepoint hold and destination-unsafe hold),
                // so a dead leg here means TERRAIN is stopping us (a cliff the
                // local pf can't cross), NOT an animal. Blame terrain, not the
                // animal, and after a few dead legs reroute a different way.
                frozenLegs++;
                status("Can't move from here (" + frozenLegs + "/" + FROZEN_LEG_LIMIT
                    + ") — cliff/wall, no route through; will reroute if it persists");
                if (frozenLegs >= FROZEN_LEG_LIMIT || stuckTimedOut || netStuck) {
                    frozenLegs = 0;
                    lastNetProgressTime = System.currentTimeMillis(); // fresh window for the new route
                    markStuckSpot(tileCenter2d(wpTile)); // the unreachable target itself
                    Result r = handleStuck();
                    if (r != null) return r;
                } else if (leg == Leg.FAILED) {
                    AUtils.unstuck(gui);
                }
            }
        }
    }

    /**
     * Blocked by an animal for over dangerTimeoutMs (2 min): hearth home and
     * stop — but only once it's actually possible (hearth travel is refused
     * while aggroed) and safe to stand for the cast. Null = keep waiting.
     */
    private Result blockedHearthCheck(long blockedSince) {
        if (!allowEscape) return null; // never hearth the player home unasked
        if (blockedSince <= 0 || System.currentTimeMillis() - blockedSince <= dangerTimeoutMs)
            return null;
        Gob me = gui.map.player();
        if (me == null || inCombat() || nearestWithin(dangers(), me.rc, panicTiles + 1) != null)
            return null; // can't hearth yet — keep holding until we can
        msg("BotWalker: path blocked for over " + (dangerTimeoutMs / 60_000)
            + " min — hearthing home and stopping", Color.RED);
        gui.act("travel", "hearth");
        return Result.HEARTHED;
    }

    /**
     * We've hit NO_PROGRESS_LIMIT — often caused by kiting into a narrow pocket
     * that's fine while an animal is nearby but leaves no forward route once it's
     * gone. Before truly giving up, retrace the breadcrumb trail back out of
     * wherever we got wedged and let planning try again from open ground. Only
     * returns non-null (a terminal Result) once rewinding is exhausted too.
     */
    private Result handleStuck() throws InterruptedException {
        Gob me = gui.map.player();
        Coord2d stuckAt = me == null ? null : me.rc;
        if (rewindAttempts < MAX_REWIND_ATTEMPTS) {
            rewindAttempts++;
            if (rewind()) {
                // Only after exact retrace reaches known ground do we blacklist
                // the original jam and let FORWARD planning explore alternatives.
                if (stuckAt != null) markStuckSpot(stuckAt);
                status("Back on walked ground — planning a new forward route");
                return null;
            }
            status("No safe walked trace to rewind — forward replanning only ("
                + rewindAttempts + "/" + MAX_REWIND_ATTEMPTS + ")");
            Thread.sleep(300);
            return null;
        }
        gui.error("BotWalker: no way around — giving up");
        return Result.STUCK;
    }

    /** Stamp a small no-go blob on a stuck spot so planRoute avoids it. */
    private void markStuckSpot(Coord2d pos) {
        Coord t = pos.floor(tilesz);
        for (int dy = -STUCK_AVOID_RADIUS; dy <= STUCK_AVOID_RADIUS; dy++)
            for (int dx = -STUCK_AVOID_RADIUS; dx <= STUCK_AVOID_RADIUS; dx++)
                avoidTiles.add(t.add(dx, dy));
    }

    /** True once we're clear of every avoid-blob by more than its radius. */
    private boolean farFromAvoid(Coord2d pos) {
        Coord t = pos.floor(tilesz);
        for (Coord a : avoidTiles)
            if (Math.abs(a.x - t.x) <= STUCK_AVOID_RADIUS + 2
                    && Math.abs(a.y - t.y) <= STUCK_AVOID_RADIUS + 2)
                return false;
        return true;
    }

    /** Replay at most three ACTUAL walked legs in reverse. No A*, angle sweep,
     *  random click, or unvisited coordinate is allowed during rewind. */
    private boolean rewind() throws InterruptedException {
        if (walkedLegs.isEmpty()) return false;
        msg("BotWalker: stuck — backing up a bit to try another route", Color.YELLOW);
        Gob start = gui.map.player();
        if (start == null) return false;
        Coord2d stuckAt = start.rc;
        int legs = Math.min(REWIND_STEPS, walkedLegs.size());
        replayingWalkedPath = true;
        try {
            for (int i = 0; i < legs && !walkedLegs.isEmpty(); i++) {
                List<Coord2d> trace = walkedLegs.removeLast();
                for (int p = trace.size() - 2; p >= 0; p--)
                    if (!retraceExactPoint(trace.get(p)))
                        return false;
                Gob after = gui.map.player();
                if (after == null) return false;
                if (stuckAt.dist(after.rc) / TILE >= STUCK_AVOID_RADIUS + 2)
                    return true;
            }
        } finally {
            replayingWalkedPath = false;
        }
        return false;
    }

    /** A slow wall/ridge rub is recovered exactly like a careful backing move:
     *  retreat only over sampled ground, then blacklist the rubbing area so only
     *  the subsequent FORWARD plan is allowed to try a new line. */
    private boolean recoverFromSlowMovement(Coord2d slowAt, Coord2d target,
            List<Hazard> dangers) throws InterruptedException {
        status("Moving too slowly beside wall/cliff - repositioning");
        if (!rewind()) {
            // No old ground behind us (often the first leg). New coordinates are
            // allowed only as FORWARD recovery, so step sideways off the rubbing
            // edge and let the planner approach again from there.
            if (tryLateralReposition(target, dangers)) {
                status("Shifted clear of wall/cliff - replanning forward");
                return true;
            }
            status("No safe reposition available - replanning forward");
            return false;
        }
        markStuckSpot(slowAt);
        legReachTiles = Math.max(MIN_LEG_TILES, legReachTiles / 2);
        lastAdvanceTime = System.currentTimeMillis();
        lastNetProgressTime = System.currentTimeMillis();
        status("Repositioned on clear walked ground - trying a wider forward route");
        return true;
    }

    /** Forward-only side-step used when there is no walked path to rewind. */
    private boolean tryLateralReposition(Coord2d target, List<Hazard> dangers)
            throws InterruptedException {
        Gob me = gui.map.player();
        if (me == null) return false;
        Coord2d toward = target.sub(me.rc);
        if (toward.abs() < TILE) return false;
        toward = toward.norm();
        Coord2d side = new Coord2d(-toward.y, toward.x);
        Double currentZ = terrainZ(me.rc);
        for (int sign : new int[] {1, -1}) {
            Coord2d candidate = me.rc.add(side.mul(sign * 3 * TILE));
            Double candidateZ = terrainZ(candidate);
            if (!passable(mcache(), candidate.floor(tilesz))
                    || currentZ == null || candidateZ == null
                    || Math.abs(candidateZ - currentZ) > CAVE_Z_TOLERANCE
                    || crossedCliff(me.rc, candidate)
                    || !segmentClear(me.rc, candidate, dangers))
                continue;
            Coord2d before = me.rc;
            Leg step = runLeg(candidate.floor(), dangers, false);
            Gob after = gui.map.player();
            if (step != Leg.NO_PLAYER && after != null
                    && before.dist(after.rc) / TILE >= 1)
                return true;
        }
        return false;
    }

    /** Directly click the next recorded sample. Samples are dense, so straight
     *  movement between them lies on the path previously walked. */
    private boolean retraceExactPoint(Coord2d target) throws InterruptedException {
        Gob me = gui.map.player();
        if (me == null) return false;
        List<Hazard> ds = dangers();
        if (!segmentClear(me.rc, target, ds)
                && !segmentIsMonotonicEgress(me.rc, target, ds))
            return false;
        if (isClimbing()) waitWhileClimbing();
        waitAfterZChange();
        holding = false;
        gui.map.wdgmsg("click", Coord.z, target.floor(posres), 1, 0);
        long deadline = System.currentTimeMillis() + 3_000;
        int idle = 0;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_MS);
            me = gui.map.player();
            if (me == null) return false;
            if (me.rc.dist(target) / TILE <= 0.35) {
                waitAfterZChange();
                return true;
            }
            if (me.getv() > 0 || Boolean.TRUE.equals(me.imClimbing)) {
                idle = 0;
            } else if ((idle += POLL_MS) > 600) {
                return false;
            }
        }
        return false;
    }

    /** Walk one keep-safe prefix while a hazard blocks only a later route part. */
    private boolean advanceSafely(Coord2d pos, List<Hazard> dangers, Plan plan)
            throws InterruptedException {
        if (plan == null || plan.path == null || plan.path.isEmpty()) return false;
        Coord wp = pickWaypoint(pos, plan.path, dangers);
        if (wp == null)
            wp = pickSafeMicroWaypoint(pos, plan.path, dangers);
        if (wp == null) return false;
        status("Animal clear of current leg — continuing route");
        boolean panicEgress = nearestWithin(dangers, pos, panicTiles) != null;
        runLeg(tileCenter(wp), dangers, panicEgress);
        Gob after = gui.map.player();
        return after != null && pos.dist(after.rc) / TILE >= 1;
    }

    // ── Hold-and-wait ────────────────────────────────────────────────────────

    /** How much a fleeing hazard has to close the gap before we bother re-fleeing.
     *  Small and separate from REPATH_TOL_TILES: a real animal never stops
     *  advancing, so this needs to react well before it reaches panicTiles. */
    private static final double FLEE_REPATH_TOL_TILES = 1;

    /**
     * Hold near a hazard-blocked route — but "hold" means actively kiting, not
     * standing still: a real animal keeps closing the gap, so every time it
     * advances we back off to keep it at keepTiles. Only once it stops closing
     * in (or moves off) do we actually stand. Returns a terminal Result on
     * timeout, else null (caller continues its loop). Never counts as give-up.
     */
    private Result holdAtSafeDistance(Coord2d pos, Coord2d dest, List<Hazard> dangers,
                                      long blockedSince, boolean announced, String msg)
            throws InterruptedException {
        // Manual/exploration walking: routing around animals already happened in
        // the planner; reaching here means the path is genuinely blocked. Stop
        // and say so rather than kiting the player around the map.
        if (!allowEscape) {
            ensureStopped();
            msg("BotWalker: " + msg.replace("waiting at safe distance", "stopping here")
                                  .replace("holding at safe distance", "stopping here")
                                  .replace("standing by until it moves", "stopping here"), Color.YELLOW);
            return Result.BLOCKED;
        }
        boolean newHold = !animalHoldActive || animalHoldMessage == null
            || !animalHoldMessage.equals(msg);
        if (newHold) {
            msg("BotWalker: " + msg, Color.YELLOW);
            holdRetreatDone = false;
            nextHoldRouteRecheck = System.currentTimeMillis() + HOLD_ROUTE_RECHECK_MS;
        }
        animalHoldActive = true;
        animalHoldMessage = msg;

        long now = System.currentTimeMillis();
        if (nextHoldRouteRecheck == 0)
            nextHoldRouteRecheck = now + HOLD_ROUTE_RECHECK_MS;
        if (now >= nextHoldRouteRecheck) {
            nextHoldRouteRecheck = now + HOLD_ROUTE_RECHECK_MS;
            if (retryHeldRouteWithFreshDangers(dest)) {
                nextHoldRouteRecheck = 0;
                holdRetreatDone = false;
                animalHoldActive = false;
                animalHoldMessage = null;
                return null;
            }
            status("30-second safety check: route still blocked — monitoring animal");
        }
        // Live state for the Bot Areas window: what we're doing and how close
        // the nearest animal actually is right now.
        Hazard nearestNow = nearestWithinW(dangers, pos, Double.MAX_VALUE);
        if (nearestNow != null)
            status(String.format("Holding: animal %.0f tiles away (keep %d / panic %.1f)",
                nearestNow.distTo(pos) / TILE, (int) keepTiles, panicTiles));

        // One controlled backing move, using ONLY actual walked samples. Once
        // outside the visible danger buffer, remain still instead of selecting
        // a fresh flee point every tick and oscillating forward/backward.
        if (!holdRetreatDone) {
            holdRetreatDone = true;
            if (nearestWithin(dangers, pos, keepTiles + 2) != null) {
                status("Backing just outside animal buffer, then holding still");
                retreatOutsideDangerBuffer(dangers);
                Gob after = gui.map.player();
                if (after == null) return Result.NO_PLAYER;
                pos = after.rc;
            }
        }

        if (nearestWithin(dangers(), pos, panicTiles + 1) != null) {
            // The animal entered panic range after we stopped. Survival takes
            // priority; this is the only condition allowed to break the hold.
            animalHoldActive = false;
            animalHoldMessage = null;
            return emergencyEscape();
        }
        ensureStopped();
        status("Safe outside animal buffer — standing still until route recheck");
        Thread.sleep(150);
        return null;
    }

    /** Retrace at most three actual walked legs and stop as soon as every animal
     *  is beyond keep+2. No new coordinate is introduced while backing up. */
    private boolean retreatOutsideDangerBuffer(List<Hazard> dangers)
            throws InterruptedException {
        int legs = 0;
        replayingWalkedPath = true;
        try {
            while (legs < REWIND_STEPS && !walkedLegs.isEmpty()) {
                List<Coord2d> trace = walkedLegs.removeLast();
                legs++;
                for (int p = trace.size() - 2; p >= 0; p--) {
                    if (!retraceExactPoint(trace.get(p))) return false;
                    Gob me = gui.map.player();
                    if (me == null) return false;
                    if (nearestWithin(dangers(), me.rc, keepTiles + 2) == null) {
                        ensureStopped();
                        return true;
                    }
                }
            }
        } finally {
            replayingWalkedPath = false;
        }
        ensureStopped();
        return false;
    }

    /** Rebuild and execute one route leg from current player/animal positions.
     *  This is independent of the state that originally entered hold mode. */
    private boolean retryHeldRouteWithFreshDangers(Coord2d dest)
            throws InterruptedException {
        Gob me = gui.map.player();
        if (me == null) return false;
        Coord2d from = me.rc;
        List<Hazard> fresh = dangers();
        Plan plan = planRoute(from.floor(tilesz), dest.floor(tilesz), fresh,
                              PLAN_BUDGET * 4);
        if (!plan.canAdvance()) return false;
        Coord waypoint = pickWaypoint(from, plan.path, fresh);
        if (waypoint == null)
            waypoint = pickSafeMicroWaypoint(from, plan.path, fresh);
        if (waypoint == null) return false;

        status("30-second safety check: route open — continuing");
        boolean panicEgress = nearestWithin(fresh, from, panicTiles) != null;
        runLeg(tileCenter(waypoint), fresh, panicEgress);
        me = gui.map.player();
        return me != null && from.dist(me.rc) / TILE >= 0.25;
    }

    /** True if {@code cand} is within 2 tiles of a previously failed flee target. */
    private boolean fleeBlacklisted(Coord2d cand) {
        for (Coord2d b : fleeBlacklist)
            if (b.dist(cand) / TILE < 2) return true;
        return false;
    }

    // ── Emergency escape (cornered against a dead wall) ──────────────────────

    /** Hazard farther than this AND out of combat = escape succeeded.
     *  Kept comfortably beyond keepTiles so "safe" means genuinely clear. */
    private static final double ESCAPE_CLEAR_TILES = 12;
    /** Length of each flat-out escape leg. */
    private static final double ESCAPE_LEG_TILES = 12;
    /** How far to look for a cave/mine portal to duck through. */
    private static final double PORTAL_SCAN_TILES = 18;
    /** Cornered: reach for ANY cave/ladder within this radius, any direction. */
    private static final double CORNERED_PORTAL_TILES = 50;
    /** After using a portal, keep running this far from it (animals follow through). */
    private static final double POST_PORTAL_RUN_TILES = 20;
    /** Stage on the cave's facing line before interacting. Walking from this
     *  point to the cave then follows the cave gob's own angle. */
    private static final int CAVE_APPROACH_TILES = 5;
    private static final double CAVE_APPROACH_TOL_TILES = 1;
    private static final int CAVE_APPROACH_ATTEMPTS = 3;
    private static final double CAVE_Z_TOLERANCE = 5.0;
    private static final double CAVE_ENTRANCE_PROBE_TILES = 1.0;
    private static final double CAVE_ANGLE_TOLERANCE_DEG = 3.0;
    private static final int PORTAL_INTERACTION_ATTEMPTS = 3;
    private static final long PORTAL_INTERACTION_WAIT_MS = 6_000;
    /** Hard cap on one escape episode before handing back to the main loop. */
    private static final long ESCAPE_MAX_MS = 120_000;
    /** Drink when stamina drops below this while escaping... */
    private static final double DRINK_BELOW = 0.5;
    /** ...and stop drinking at this. */
    private static final double DRINK_TO = 0.9;

    /** Portals an escape may duck through: cave mouths, ladders, mineholes.
     *  Public: the manager's passive crossing watcher shares this list. */
    public static final Set<String> ESCAPE_PORTALS = new HashSet<>(List.of(
        "gfx/tiles/ridges/cavein", "gfx/tiles/ridges/cavein2", "gfx/tiles/ridges/caveout",
        "gfx/terobjs/ladder", "gfx/terobjs/minehole"));
    private static final Set<String> ANGLED_CAVE_PORTALS = Set.of(
        "gfx/tiles/ridges/cavein", "gfx/tiles/ridges/cavein2", "gfx/tiles/ridges/caveout");

    private boolean inCombat() {
        return gui.fv != null && !gui.fv.lsrel.isEmpty();
    }

    /**
     * Cornered with an animal on top of us: stop trying to be clever about the
     * route and RUN — any survivable direction, water and swamps excluded, cave
     * portals used if one is on the escape side — until the hazard is well away
     * and combat has dropped. Drinks water on the move when stamina runs low.
     * Returns null (caller's loop continues from wherever we ended up).
     */
    private Result emergencyEscape() throws InterruptedException {
        // Exploration walking never sprints/flees on the player's behalf.
        if (!allowEscape) {
            ensureStopped();
            msg("BotWalker: animal too close — stopping (escape disabled)", Color.YELLOW);
            return Result.BLOCKED;
        }
        msg("BotWalker: CORNERED — running for it!", Color.RED);
        long start = System.currentTimeMillis();
        avoidWetTiles = true;
        try {
            while (true) {
                if (Thread.interrupted())
                    throw new InterruptedException();
                Gob me = gui.map.player();
                if (me == null) return Result.NO_PLAYER;
                Coord2d pos = me.rc;

                Hazard threat = nearestWithin(dangers(), pos, ESCAPE_CLEAR_TILES);
                if (threat == null && !inCombat()) {
                    msg("BotWalker: escaped — safe again", Color.WHITE);
                    fleeBlacklist.clear();
                    return null;
                }
                if (System.currentTimeMillis() - start > ESCAPE_MAX_MS) {
                    msg("BotWalker: escape taking too long, re-planning", Color.YELLOW);
                    return null;
                }

                // Stamina: drink on the move. drinkTillFull is a no-op when no
                // water is carried, so this is safe to call unconditionally.
                IMeter.Meter stam = gui.getmeter("stam", 0);
                if (stam != null && stam.a < DRINK_BELOW)
                    AUtils.drinkTillFull(gui, DRINK_BELOW, DRINK_TO);

                Coord2d awayDir;
                if (threat != null) {
                    Coord2d hp = threat.nearestTo(pos);
                    awayDir = pos.sub(hp);
                    awayDir = (awayDir.abs() < 1e-6) ? new Coord2d(1, 0) : awayDir.norm();
                } else {
                    awayDir = new Coord2d(1, 0); // combat lingering but no visible threat
                }

                // A portal beats running: a level change breaks line of sight and
                // most pursuit. When cornered, reach for ANY cave/ladder within
                // 50 tiles in ANY direction and ROUTE to it around the animal —
                // not just ones straight away from the threat, which is exactly
                // the portal a corner tends to hide behind the animal. Skipped
                // while already displaced (a second hop would strand the return
                // bookkeeping on the wrong level — run on foot in that case).
                if (returnPortalArrival == null) {
                    Gob portal = findNearestPortal(pos, CORNERED_PORTAL_TILES);
                    if (portal != null) {
                        int away = Math.round((float) (portal.rc.dist(pos) / TILE));
                        status("Cornered — routing to a cave " + away + " tiles away to escape");
                        Boolean done = stepTowardPortal(portal);
                        if (done == null) continue;   // transited / made progress: re-evaluate
                        // done == false: portal unreachable safely (animal
                        // between us and it) → fall through to running away.
                    }
                }

                // Flat-out run: strict first, then relaxed, then "anything
                // survivable" (no net-gain requirement) — never just stand.
                Coord2d target = null;
                if (threat != null) {
                    Coord2d hp = threat.nearestTo(pos);
                    for (boolean[] mode : new boolean[][]{{false, true}, {true, true}, {true, false}}) {
                        target = fleeScan(pos, hp, awayDir, threat, dangers(), mode[0], mode[1]);
                        if (target != null) break;
                    }
                }
                if (target == null)
                    target = pos.add(awayDir.mul(ESCAPE_LEG_TILES * TILE));

                Coord2d before = pos;
                runLeg(target.floor(), dangers(), true);
                Gob after = gui.map.player();
                if (after != null && before.dist(after.rc) / TILE < 1) {
                    // That direction is a wall too — blacklist and try elsewhere.
                    fleeBlacklist.add(target);
                    AUtils.unstuck(gui);
                    Thread.sleep(200);
                }
            }
        } finally {
            avoidWetTiles = false;
        }
    }

    /** Nearest cave/ladder within {@code maxTiles}, ANY direction. */
    private Gob findNearestPortal(Coord2d pos, double maxTiles) {
        Gob best = null;
        double bestD = maxTiles * TILE;
        for (Gob gob : Utils.getAllGobs(gui)) {
            try {
                Resource res = gob.getres();
                if (res == null || !ESCAPE_PORTALS.contains(res.name)) continue;
            } catch (Loading l) {
                continue;
            }
            double d = gob.rc.dist(pos);
            if (d < bestD) { bestD = d; best = gob; }
        }
        return best;
    }

    /**
     * One leg toward {@code portal}, routing AROUND animals (hazard-aware plan).
     * Returns null when it either transited or at least moved (caller re-loops);
     * false when the portal is unreachable without walking into the panic zone
     * (animal sits between us and it) so the caller falls back to running away.
     */
    private Boolean stepTowardPortal(Gob portal) throws InterruptedException {
        Gob me = gui.map.player();
        if (me == null) return false;
        Coord2d pos = me.rc;
        if (pos.dist(portal.rc) / TILE <= 5) {
            Coord2d arrival = usePortal(portal, true);
            if (arrival != null) { runFromPortalExit(arrival); return null; }
            return false; // couldn't use it (already animal-guarded / failed)
        }
        List<Hazard> ds = dangers();
        Plan plan = planRoute(pos.floor(tilesz), portal.rc.floor(tilesz), ds);
        if (plan.path == null || plan.path.isEmpty())
            return false; // no route around the animals to this portal
        Coord wp = pickWaypoint(pos, plan.path, ds);
        if (wp == null)
            return false; // first hop already breaches panic → not safe
        Coord2d before = pos;
        runLeg(tileCenter(wp), ds, true);
        Gob after = gui.map.player();
        if (after != null && before.dist(after.rc) / TILE < 1) {
            fleeBlacklist.add(tileCenter2d(wp)); // dead hop — avoid re-picking it
            return false;
        }
        return null; // moved toward the portal; re-evaluate next iteration
    }

    /** Nearest usable portal within PORTAL_SCAN_TILES that is not back toward
     *  the threat (dot of its direction with awayDir must not be negative). */
    private Gob findEscapePortal(Coord2d pos, Coord2d awayDir) {
        Gob best = null;
        double bestD = PORTAL_SCAN_TILES * TILE;
        for (Gob gob : Utils.getAllGobs(gui)) {
            try {
                Resource res = gob.getres();
                if (res == null || !ESCAPE_PORTALS.contains(res.name)) continue;
            } catch (Loading l) {
                continue;
            }
            double d = gob.rc.dist(pos);
            if (d >= bestD) continue;
            Coord2d toPortal = gob.rc.sub(pos);
            if (toPortal.abs() > 1e-6 && toPortal.norm().dmul(awayDir) < 0)
                continue; // portal lies toward the animal — running there is suicide
            best = gob;
            bestD = d;
        }
        return best;
    }

    /** Position exactly five tiles down the cave's approach axis before use.
     *  XY, angle, and entrance-side Z must all match before interaction.
     */
    private static final class CaveApproach {
        final Coord2d stage;
        final double entranceZ, angle;
        final boolean shelfChange;
        CaveApproach(Coord2d stage, double entranceZ, double angle, boolean shelfChange) {
            this.stage = stage;
            this.entranceZ = entranceZ;
            this.angle = angle;
            this.shelfChange = shelfChange;
        }
    }

    /** Use only the cave-axis side where the player currently stands. That is
     *  the entrance shelf; the opposite axis is the elevated cave roof and must
     *  never become a fallback candidate. */
    private CaveApproach chooseCaveApproach(Gob portal, Gob me) {
        Coord2d axis = Coord2d.sc(portal.a, 1);
        Double playerZ = terrainZ(me.rc);
        Double portalZ = terrainZ(portal.rc);
        if (playerZ == null || portalZ == null) return null;
        double sign = me.rc.sub(portal.rc).dmul(axis) >= 0 ? 1 : -1;
        Coord2d side = axis.mul(sign);
        Coord2d stage = portal.rc.add(side.mul(CAVE_APPROACH_TILES * TILE));
        Coord2d probe = portal.rc.add(side.mul(CAVE_ENTRANCE_PROBE_TILES * TILE));
        Double stageZ = terrainZ(stage);
        Double entranceZ = terrainZ(probe);
        if (stageZ != null && entranceZ != null
                && passable(mcache(), stage.floor(tilesz))
                && Math.abs(stageZ - entranceZ) <= CAVE_Z_TOLERANCE
                && Math.abs(stageZ - playerZ) <= CAVE_Z_TOLERANCE
                && Math.abs(stageZ - portalZ) <= CAVE_Z_TOLERANCE
                && Math.abs(playerZ - portalZ) <= CAVE_Z_TOLERANCE) {
            double angle = Math.atan2(portal.rc.y - stage.y, portal.rc.x - stage.x);
            return new CaveApproach(stage, entranceZ, angle, false);
        }

        // Confirmed roof/top shelf: do not interact from here. Locate the ONE
        // axis end whose stage and probe match the cave gob's own Z, then path
        // down across the cliff to that entrance shelf.
        if (Math.abs(playerZ - portalZ) < Z_CHANGE_THRESHOLD) return null;
        CaveApproach lower = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        for (int entranceSign : new int[] {-1, 1}) {
            Coord2d entranceSide = axis.mul(entranceSign);
            Coord2d candidate = portal.rc.add(
                entranceSide.mul(CAVE_APPROACH_TILES * TILE));
            Coord2d candidateProbe = portal.rc.add(
                entranceSide.mul(CAVE_ENTRANCE_PROBE_TILES * TILE));
            Double candidateZ = terrainZ(candidate);
            Double probeZ = terrainZ(candidateProbe);
            if (candidateZ == null || probeZ == null
                    || !passable(mcache(), candidate.floor(tilesz))
                    || Math.abs(candidateZ - probeZ) > CAVE_Z_TOLERANCE
                    || Math.abs(candidateZ - portalZ) > CAVE_Z_TOLERANCE)
                continue;
            double distance = me.rc.dist(candidate);
            if (distance < bestDistance) {
                double angle = Math.atan2(portal.rc.y - candidate.y,
                                          portal.rc.x - candidate.x);
                lower = new CaveApproach(candidate, probeZ, angle, true);
                bestDistance = distance;
            }
        }
        return lower;
    }

    private boolean stageForCave(Gob portal, boolean escape) throws InterruptedException {
        Resource res;
        try {
            res = portal.getres();
        } catch (Loading l) {
            return false;
        }
        if (res == null || !ANGLED_CAVE_PORTALS.contains(res.name))
            return true;

        Gob initialPlayer = gui.map.player();
        if (initialPlayer == null) return false;
        CaveApproach approach = chooseCaveApproach(portal, initialPlayer);
        if (approach == null) {
            status("No cave approach on player's current Z shelf (+/-5)");
            return false;
        }
        Coord2d stage = approach.stage;
        double entranceZ = approach.entranceZ;
        double degrees = Math.toDegrees(approach.angle) % 360;
        if (degrees < 0) degrees += 360;
        int distance = CAVE_APPROACH_TILES;

        for (int attempt = 0; attempt < CAVE_APPROACH_ATTEMPTS; attempt++) {
            if (Thread.interrupted())
                throw new InterruptedException();
            Gob me = gui.map.player();
            if (me == null) return false;
            if (caveStageReached(me, portal, stage, entranceZ, approach.angle)) {
                status("Aligned with cave at " + Math.round(degrees)
                    + "\u00b0 and matching Z — entering");
                return true;
            }

            List<Hazard> ds = dangers();
            if (keepBlocked(ds, stage, keepTiles)
                    || (!escape && !segmentClear(me.rc, stage, ds)))
                break;

            status(approach.shelfChange
                ? "Above cave entrance - climbing down to entrance Z (" + (attempt + 1) + "/"
                    + CAVE_APPROACH_ATTEMPTS + ")"
                : "Positioning " + distance + " tiles from cave at "
                    + Math.round(degrees) + "\u00b0 on entrance Z (" + (attempt + 1) + "/"
                    + CAVE_APPROACH_ATTEMPTS + ")");
            Coord2d before = me.rc;
            Double beforeZ = terrainZ(before);
            Leg leg = runLeg(stage.floor(), ds, escape, !approach.shelfChange);
            if (leg == Leg.NO_PLAYER) return false;
            if (leg == Leg.SLOW) {
                Gob slowPlayer = gui.map.player();
                recoverFromSlowMovement(slowPlayer == null ? before : slowPlayer.rc, stage, ds);
                return false;
            }

            me = gui.map.player();
            if (me == null) return false;
            Double afterZ = terrainZ(me.rc);
            if (beforeZ != null && afterZ != null && isCliffZChange(beforeZ, afterZ)) {
                waitAfterZChange();
                if (Math.abs(afterZ - entranceZ) <= CAVE_Z_TOLERANCE) {
                    status("Climbed down onto cave entrance shelf - finishing approach");
                } else {
                    status("Cave approach reached wrong shelf - backing out");
                    recoverFromSlowMovement(me.rc, stage, ds);
                    return false;
                }
            }
            if (caveStageReached(me, portal, stage, entranceZ, approach.angle)) {
                status("Aligned with cave at " + Math.round(degrees)
                    + "\u00b0 and matching Z — entering");
                return true;
            }
            if (leg == Leg.FAILED || before.dist(me.rc) / TILE < 0.5)
                break;
        }

        status("Could not reach an angle-aligned cave approach");
        return false;
    }

    /**
     * Right-click the portal (server walks us there and uses it) and wait out
     * the level transition. Returns the ARRIVAL position on the far side once
     * the map swap is detected (player gob goes away and comes back / long
     * position jump), or null on timeout so the caller falls back to running.
     * A successful transit records {@link #returnPortalArrival} so the main
     * loop knows to come back and resume once safe.
     */
    private Coord2d usePortal(Gob portal, boolean escape) throws InterruptedException {
        return usePortal(portal, escape, escape);
    }

    private Coord2d usePortal(Gob portal, boolean escape, boolean skipAlignment)
            throws InterruptedException {
        // Normal travel uses precise five-tile angle staging. During an animal
        // escape OR the corresponding return trip, delay is more dangerous than
        // a rough approach: right-click immediately and go straight through.
        if (!skipAlignment && !stageForCave(portal, false))
            return null;
        waitAfterZChange();
        msg("BotWalker: " + (escape ? "escaping" : "traveling") + " through "
            + portal.getres().basename(), Color.YELLOW);
        long[] sideA = gridAnchor(portal.rc); // anchored before the level swap
        boolean transited = false;
        for (int attempt = 1; attempt <= PORTAL_INTERACTION_ATTEMPTS && !transited; attempt++) {
            Gob before = gui.map.player();
            if (before == null) return null;
            // Re-check raw terrain height at the last possible moment. Pathing may
            // have put us on top of the cave between staging and interaction.
            if (!portalEntryZMatches(portal, before))
                return null;
            Coord2d clickFrom = before.rc;
            long[] departure = gridAnchor(clickFrom);
            status("Right-clicking cave to enter (attempt " + attempt + "/"
                + PORTAL_INTERACTION_ATTEMPTS + ")");
            rightClickPortal(portal);

            boolean wentNull = false;
            long deadline = System.currentTimeMillis() + PORTAL_INTERACTION_WAIT_MS;
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(POLL_MS);
                Gob me = gui.map.player();
                if (me == null) { wentNull = true; continue; }
                if (wentNull || me.rc.dist(clickFrom) / TILE > 25) {
                    transited = true;
                    break;
                }
                // Some cave transitions keep the player gob and use nearby XY.
                // Confirm those by changed anchor plus unloaded departure grid.
                long[] current = gridAnchor(me.rc);
                if (departure != null && current != null
                        && current[0] != departure[0]
                        && !gridLoaded(departure[0])) {
                    transited = true;
                    break;
                }
            }
            if (!transited && attempt < PORTAL_INTERACTION_ATTEMPTS) {
                status("Cave entry not confirmed — retrying interaction");
                Thread.sleep(500);
            }
        }
        if (!transited) {
            status("Cave interaction failed after " + PORTAL_INTERACTION_ATTEMPTS + " attempts");
            return null;
        }
        Thread.sleep(1500); // let the new level stream in
        Gob me = gui.map.player();
        if (me == null) return null;
        waitAfterZChange();

        // Learn the crossing (both endpoints grid-anchored) — this is how later
        // walks know which portal leads toward an area on another level.
        long[] sideB = gridAnchor(me.rc);
        if (sideA != null && sideB != null && gui.botAreaManager != null)
            gui.botAreaManager.recordCrossing(sideA, sideB);

        if (escape) {
            if (returnPortalArrival == null) {
                // Outbound escape (not the return trip): start the cool-off
                // clock and count it toward the two-strikes hearth rule.
                displacedSince = System.currentTimeMillis();
                portalEscapes++;
            }
            returnPortalArrival = me.rc;
        }
        return me.rc;
    }

    /** Use MapView's gob pathfinder with mouse button 3, then interact with the
     *  cave gob at arrival. This is the same explicit right-click used manually. */
    private void rightClickPortal(Gob portal) {
        gui.map.pfRightClick(portal, -1, 3, 0, null);
    }

    /** Never right-click an angled cave from another shelf. Non-cave portals
     *  (ladders, mineholes, etc.) keep their existing interaction behaviour. */
    private boolean portalEntryZMatches(Gob portal, Gob me) {
        Resource res;
        try {
            res = portal.getres();
        } catch (Loading l) {
            return false;
        }
        if (res == null) return false;
        if (!ANGLED_CAVE_PORTALS.contains(res.name)) return true;

        // Compare directly with the cave gob's terrain height. Do not inspect or
        // fall back to the opposite axis (the elevated roof side).
        Double entranceZ = terrainZ(portal.rc);
        Double playerZ = terrainZ(me.rc);
        if (entranceZ == null || playerZ == null) {
            status("Cave Z not loaded yet - not entering");
            return false;
        }
        double gap = Math.abs(playerZ - entranceZ);
        if (gap > CAVE_Z_TOLERANCE) {
            status(String.format("Not entering cave: player/entrance Z differ %.1f (max %.1f)",
                gap, CAVE_Z_TOLERANCE));
            return false;
        }
        return true;
    }

    /** Grid-anchor a world position: {gridId, offX, offY}, or null while loading. */
    private long[] gridAnchor(Coord2d wc) {
        try {
            Coord tc = wc.floor(tilesz);
            MCache.Grid g = mcache().getgridt(tc);
            Coord off = tc.sub(g.ul);
            return new long[]{g.id, off.x, off.y};
        } catch (Loading l) {
            return null;
        }
    }

    private boolean gridLoaded(long id) {
        for (MCache.Grid g : mcache().loadedGrids())
            if (g.id == id) return true;
        return false;
    }

    /** Resolve a grid anchor against currently loaded grids; null = other level. */
    private Coord2d resolveAnchor(long[] a) {
        if (a == null) return null;
        for (MCache.Grid g : mcache().loadedGrids())
            if (g.id == a[0])
                return tileCenter2d(g.ul.add((int) a[1], (int) a[2]));
        return null;
    }

    /**
     * Resolve a grid anchor to live world coords even when the grid ISN'T
     * loaded — as long as it's in the same explored map segment as the player.
     * Uses the persistent MapFile: every explored grid's segment coordinate is
     * on record, so the target's live position is the player grid's position
     * plus the segment-coordinate delta (the tile A* then streams the terrain
     * in as it walks there). Returns null only when the grid is unknown or in a
     * different segment (a cave / other level — that needs a portal). This is
     * what lets "walk to" reach anywhere on the same landmass.
     */
    private Coord2d resolveAnchorAnywhere(long[] a) {
        if (a == null) return null;
        Coord2d loaded = resolveAnchor(a);
        if (loaded != null) return loaded;
        if (gui.mapfile == null || gui.mapfile.file == null) return null;
        Gob me = gui.map.player();
        if (me == null) return null;
        MapFile file = gui.mapfile.file;
        try (Locked lk = new Locked(file.lock.readLock())) {
            MCache.Grid pgrid = mcache().getgrid(me.rc.floor(tilesz).div(MCache.cmaps));
            if (pgrid == null) return null;
            MapFile.GridInfo pInfo = file.gridinfo.get(pgrid.id);
            MapFile.GridInfo tInfo = file.gridinfo.get(a[0]);
            if (pInfo == null || tInfo == null || pInfo.seg != tInfo.seg) return null;
            Coord targetUl = pgrid.ul.add(tInfo.sc.sub(pInfo.sc).mul(MCache.cmaps));
            return tileCenter2d(targetUl.add((int) a[1], (int) a[2]));
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e) {
            return null; // mapfile lookup can throw on partial data — treat as unknown
        }
    }

    /** An area's center resolved anywhere on the same segment (unloaded ok). */
    private Coord2d resolveAreaAnywhere(MarkedArea area) {
        Coord2d c = area.centerWorld();
        if (c != null) return c;
        long[] anchor = new long[]{area.gridId,
            area.gridOffset.x + area.size.x / 2, area.gridOffset.y + area.size.y / 2};
        return resolveAnchorAnywhere(anchor);
    }

    /**
     * Safe again on the wrong level: walk back to where the escape dropped us,
     * find the portal there, and go back through. True on a confirmed transit.
     */
    private boolean returnThroughPortal() throws InterruptedException {
        Coord2d arrival = returnPortalArrival;
        if (arrival == null) return false;
        msg("BotWalker: safe now — heading back through the portal", Color.WHITE);
        // Post-portal run went ~POST_PORTAL_RUN_TILES, well inside one pf leg.
        for (int tries = 0; tries < 6; tries++) {
            Gob me = gui.map.player();
            if (me == null) return false;
            if (me.rc.dist(arrival) / TILE <= 5) break;
            runLeg(arrival.floor(), dangers());
        }
        Gob me = gui.map.player();
        if (me == null) return false;
        // The return portal is the nearest portal gob to the arrival point.
        Gob portal = null;
        double best = 8 * TILE;
        for (Gob gob : Utils.getAllGobs(gui)) {
            try {
                Resource res = gob.getres();
                if (res == null || !ESCAPE_PORTALS.contains(res.name)) continue;
            } catch (Loading l) {
                continue;
            }
            double d = gob.rc.dist(arrival);
            if (d < best) { best = d; portal = gob; }
        }
        if (portal == null) {
            msg("BotWalker: can't find the return portal!", Color.YELLOW);
            return false;
        }
        // Last-moment check: an animal may have appeared at the mouth WHILE we
        // walked over. Backing out lets the displaced loop's blocked branch
        // (safe stand-off + 2-minute hearth clock) take it from here.
        if (nearestWithin(dangers(), portal.rc, keepTiles) != null) {
            status("An animal appeared at the portal — backing off");
            return false;
        }
        // escape=false: this transit must not count as a new escape.
        // skipAlignment=true: returning from an animal cool-off is part of the
        // emergency maneuver, so never enter the 5-tile/270-degree staging loop.
        return usePortal(portal, false, true) != null;
    }

    /** After a portal transit the animal can follow: sprint POST_PORTAL_RUN_TILES
     *  from the arrival point before declaring the transit useful. */
    private void runFromPortalExit(Coord2d arrival) throws InterruptedException {
        Gob me = gui.map.player();
        if (me == null) return;
        Hazard exitPoint = new PointHazard(arrival);
        long t0 = System.currentTimeMillis();
        // Standing ON the arrival point, there is no natural "away" direction —
        // and whatever direction we guess can be a wall (portal mouths sit in
        // cliff faces). Sweep bearings on every consecutive failed leg instead
        // of re-clicking the same dead one; VERIFY movement after each leg.
        double sweepDeg = 0;
        int failedLegs = 0;
        while (System.currentTimeMillis() - t0 < 45_000 && failedLegs < 10) {
            if (Thread.interrupted())
                throw new InterruptedException();
            me = gui.map.player();
            if (me == null) return;
            double got = me.rc.dist(arrival) / TILE;
            if (got >= POST_PORTAL_RUN_TILES) return;
            status("Escaped — running clear of the portal ("
                + Math.round(got) + "/" + POST_PORTAL_RUN_TILES + " tiles)");

            Coord2d awayDir = me.rc.sub(arrival);
            awayDir = (awayDir.abs() < 1e-6) ? new Coord2d(1, 0) : awayDir.norm();
            // Consecutive failures rotate the bearing — 55° steps visit all
            // sides without repeating until ~6.5 turns of the circle.
            awayDir = awayDir.rot(Math.toRadians(sweepDeg));

            // Directed run ONLY — no flee-fan here. The fan measures distance
            // from the exit point and happily picks spots closer to it when the
            // straight-out candidates fail, which walked us back and forth in
            // front of the cave. Outward legs, verified below, are all we need.
            Coord2d target = me.rc.add(awayDir.mul(ESCAPE_LEG_TILES * TILE));
            if (fleeBlacklisted(target)) {
                sweepDeg += 55;
                failedLegs++;
                continue;
            }

            Coord2d before = me.rc;
            runLeg(target.floor(), dangers(), true);

            me = gui.map.player();
            if (me == null) return;
            if (before.dist(me.rc) / TILE < 1) {
                // Didn't move: that bearing is a wall. Blacklist the exact spot
                // (so fleeScan skips it) and rotate the sweep for the next try.
                fleeBlacklist.add(target);
                sweepDeg += 55;
                failedLegs++;
                AUtils.unstuck(gui);
                Thread.sleep(200);
            } else {
                sweepDeg = 0;
                failedLegs = 0;
            }
        }
        // Timeout/out of bearings: proceed with whatever distance we managed —
        // the caller's safety checks still gate everything that happens next.
    }

    /** Fan of candidate flee angles (degrees off "straight away from the hazard"),
     *  tried nearest-to-straight first. Widens out to near-perpendicular so a
     *  wall directly behind us doesn't strand the search. */
    private static final double[] FLEE_ANGLES_DEG =
        {0, -20, 20, -40, 40, -65, 65, -90, 90, -120, 120};
    /** Candidate flee distances (tiles beyond the hazard's position), nearest first. */
    private static final double[] FLEE_DIST_MARGIN_TILES = {1, 3, 6};
    /** Node budget for validating a single flee candidate — small since it's a
     *  short local check, not a cross-map plan; keeps the fan search cheap. */
    private static final int QUICK_PLAN_BUDGET = 1500;

    /**
     * A standing spot away from the nearest hazard, recomputed from its CURRENT
     * position every call. Triggers at keepTiles — the same soft boundary the
     * route planner treats as "too close" — so we start backing off as soon as
     * an approaching animal enters that ring instead of waiting until it's
     * nearly on top of us. Once nothing is within keepTiles we stand (returns
     * pos unchanged), so a hazard that stops approaching or wanders off lets us
     * hold in place rather than creeping further back for no reason.
     *
     * Unlike a plain "walk directly away" vector, every candidate is checked
     * against actual terrain (passable tile) and validated with a short local
     * A* before it's accepted — that's what stops kiting from picking a spot
     * across water, into a wall, or down a pocket with no way back out.
     */
    private Coord2d fleePoint(Coord2d pos, List<Hazard> dangers) {
        Hazard v = nearestWithin(dangers, pos, keepTiles);
        if (v == null) {
            fleeBlacklist.clear(); // ring is clear — failures are stale
            return pos;            // just stand
        }

        Coord2d hp = v.nearestTo(pos);
        Coord2d awayBase = pos.sub(hp);
        awayBase = (awayBase.abs() < 1e-6) ? new Coord2d(1, 0) : awayBase.norm();

        // Pass 1 (strict): every step opens distance from the pursuer.
        // Pass 2 (relaxed): distance may dip while slipping AROUND the pursuer —
        // in a corner the only way out can be past the animal — as long as we
        // never come nearer than we already are (floored at panic range) and the
        // move nets real distance by its end. Only used when pass 1 finds nothing.
        for (boolean relaxed : new boolean[]{false, true}) {
            Coord2d cand = fleeScan(pos, hp, awayBase, v, dangers, relaxed, true);
            if (cand != null) return cand;
        }
        // Nothing validated in either pass: raw away point, unless that too has
        // already proven unwalkable — then stand rather than spam a dead click.
        Coord2d raw = hp.add(awayBase.mul((keepTiles + 1) * TILE));
        return fleeBlacklisted(raw) ? pos : raw;
    }

    /** One fan sweep over angles × distances; returns the first validated spot. */
    private Coord2d fleeScan(Coord2d pos, Coord2d hp, Coord2d awayBase,
                             Hazard fleeing, List<Hazard> dangers,
                             boolean relaxed, boolean requireGain) {
        MCache mc = mcache();
        Coord startTile = pos.floor(tilesz);
        for (double marginTiles : FLEE_DIST_MARGIN_TILES) {
            double distTiles = keepTiles + marginTiles;
            for (double angDeg : FLEE_ANGLES_DEG) {
                Coord2d dir = awayBase.rot(Math.toRadians(angDeg));
                Coord2d cand = hp.add(dir.mul(distTiles * TILE));
                Coord candTile = cand.floor(tilesz);

                if (fleeBlacklisted(cand)) continue;
                if (!passable(mc, candTile)) continue;
                if (!fleeSegmentOk(pos, cand, fleeing, dangers, relaxed, requireGain)) continue;
                // Confirm there's an actual walkable route there (not just a
                // clear straight line) — this is what catches dead-end pockets
                // before we ever step into one. Planned HAZARD-FREE: the normal
                // keep-ring blocking would wall off our own surroundings while
                // we're inside the ring, rejecting every escape; terrain is what
                // we're validating here, the hazard geometry is fleeSegmentOk's job.
                Plan check = planRoute(startTile, candTile, List.of(), QUICK_PLAN_BUDGET);
                if (check.path == null || check.path.isEmpty()) continue;
                Coord reached = check.path.get(check.path.size() - 1);
                if (!reached.equals(candTile)) continue; // budget ran out short — not confirmed

                return cand;
            }
        }
        return null;
    }

    /**
     * Flee-specific segment check — the ordinary segmentClear can't be used here:
     * it requires absolute clearance, which is unsatisfiable from inside the keep
     * ring and would freeze us exactly when running matters.
     *
     * Strict: distance to the pursuer never decreases along the move.
     * Relaxed: distance may dip (slipping around the animal out of a corner) but
     * never below where we already are, floored at panic range, and the endpoint
     * must net at least a tile of gained distance.
     * Both: never enter the panic radius of any OTHER hazard.
     */
    private boolean fleeSegmentOk(Coord2d pos, Coord2d to, Hazard fleeing,
                                  List<Hazard> dangers, boolean relaxed, boolean requireGain) {
        Coord2d seg = to.sub(pos);
        double len = seg.abs();
        if (len < 1e-6) return false;
        Coord2d dir = seg.div(len);
        double panicW = panicTiles * TILE;
        double startD = fleeing.distTo(pos);
        double floorD = Math.min(startD, panicW);
        double prevD = startD;
        for (double t = TILE; t <= len + 1e-6; t += TILE) {
            Coord2d p = pos.add(dir.mul(Math.min(t, len)));
            double d = fleeing.distTo(p);
            if (relaxed) {
                if (d < floorD - 1e-6) return false;  // closer than we already are
            } else {
                if (d < prevD - 1e-6) return false;   // any closing at all
                prevD = d;
            }
            for (Hazard h : dangers) {
                if (h == fleeing) continue;
                if (h.distTo(p) < panicW) return false; // fleeing into another hazard
            }
        }
        // Relaxed normally still has to net distance by the end; the escape
        // sweep drops that too (any survivable direction beats standing).
        return !relaxed || !requireGain || fleeing.distTo(to) > startD + TILE;
    }

    private MCache mcache() {
        return gui.ui.sess.glob.map;
    }

    /** Minimum useful leg length so we don't issue near-zero clicks. */
    private static final double MIN_LEG_TILES = 2;

    private static final class CliffCrossing {
        final Coord from, to, dir, stage, exit;
        CliffCrossing(Coord from, Coord to, Coord dir, Coord stage, Coord exit) {
            this.from = from;
            this.to = to;
            this.dir = dir;
            this.stage = stage;
            this.exit = exit;
        }
    }

    /** Direction-independent key: crossing A->B and B->A is the same ridge edge. */
    private static String cliffEdgeKey(Coord a, Coord b) {
        if (a.x < b.x || (a.x == b.x && a.y <= b.y))
            return a.x + "," + a.y + ":" + b.x + "," + b.y;
        return b.x + "," + b.y + ":" + a.x + "," + a.y;
    }

    /** Bypass local A* and issue one raw cardinal click from the CURRENT
     *  position. Keeping the lateral coordinate fixed means no alignment phase,
     *  no walking along the ridge, and no deliberate backing up. */
    private Leg crossCliffDirect(CliffCrossing crossing, List<Hazard> dangers)
            throws InterruptedException {
        Gob start = gui.map.player();
        if (start == null) return Leg.NO_PLAYER;
        Coord2d origin = start.rc;
        Coord2d dir = new Coord2d(crossing.dir.x, crossing.dir.y);
        Coord scan = origin.floor(tilesz);
        Coord directExit = null;
        for (int i = 0; i < LEG_TILES + CLIFF_CLEAR_TILES; i++) {
            Coord next = scan.add(crossing.dir);
            if (!passable(mcache(), next)) return Leg.FAILED;
            if (cliffBetween(mcache(), scan, next)) {
                // Require two clear tiles, then extend up to five when terrain
                // permits. This leaves the ridge cleanly without clicking into
                // a distant wall on the far shelf.
                for (int clear = 1; clear <= (int) CLIFF_CLEAR_TILES; clear++) {
                    Coord candidate = next.add(crossing.dir.mul(clear));
                    if (!passable(mcache(), candidate)) break;
                    directExit = candidate;
                }
                if (directExit == null
                        || next.dist(directExit) < 2)
                    return Leg.FAILED;
                break;
            }
            scan = next;
        }
        // The planned ridge is not directly ahead on our current cardinal line.
        // Do not move sideways to align; reject this attempt and find another edge.
        if (directExit == null) return Leg.FAILED;
        Coord2d exitCenter = tileCenter2d(directExit);
        Coord2d target = crossing.dir.x != 0
            ? new Coord2d(exitCenter.x, origin.y)
            : new Coord2d(origin.x, exitCenter.y);
        if (!segmentClear(start.rc, target, dangers)) return Leg.DANGER;

        Double originZ = terrainZ(origin);
        if (isClimbing()) waitWhileClimbing();
        waitAfterZChange();
        holding = false;
        gui.map.wdgmsg("click", Coord.z, target.floor(posres), 1, 0);

        long deadline = System.currentTimeMillis() + 15_000;
        long stillSince = System.currentTimeMillis();
        Coord2d last = origin;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_MS);
            Gob me = gui.map.player();
            if (me == null) return Leg.NO_PLAYER;
            if (nearestWithin(dangers(), me.rc, panicTiles) != null) {
                ensureStopped();
                return Leg.DANGER;
            }
            boolean crossed = crossedCliff(origin, me.rc);
            Double nowZ = terrainZ(me.rc);
            if (!crossed && originZ != null && nowZ != null)
                crossed = isCliffZChange(originZ, nowZ);
            if (crossed) {
                if (isClimbing()) waitWhileClimbing();
                waitAfterZChange();
                Gob after = gui.map.player();
                if (after != null && after.rc.dist(target) / TILE > 1)
                    runLeg(target.floor(), dangers, false);
                return Leg.PROGRESS;
            }
            if (me.rc.dist(last) / TILE >= 0.25) {
                last = me.rc;
                stillSince = System.currentTimeMillis();
            } else if (!Boolean.TRUE.equals(me.imClimbing)
                    && System.currentTimeMillis() - stillSince > 2_500) {
                ensureStopped();
                return Leg.FAILED;
            }
        }
        ensureStopped();
        return Leg.FAILED;
    }

    /** First planned cardinal ridge crossing, with points five tiles before and
     *  after it on the edge normal. */
    private CliffCrossing firstCliffCrossing(Coord2d pos, List<Coord> path) {
        MCache mc = mcache();
        Coord previous = pos.floor(tilesz);
        int scan = Math.min(path.size(), LEG_TILES + CLIFF_APPROACH_TILES
            + (int) CLIFF_CLEAR_TILES + 2);
        for (int i = 0; i < scan; i++) {
            Coord current = path.get(i);
            if (cliffBetween(mc, previous, current)) {
                Coord dir = current.sub(previous);
                // A* already rejects diagonal ridge crossings. Be defensive if
                // an old/partial plan nevertheless supplies one.
                if (Math.abs(dir.x) + Math.abs(dir.y) != 1)
                    return null;
                Coord stage = previous.sub(dir.mul(CLIFF_APPROACH_TILES));
                Coord exit = current.add(dir.mul((int) CLIFF_CLEAR_TILES));
                return new CliffCrossing(previous, current, dir, stage, exit);
            }
            previous = current;
        }
        return null;
    }

    /** Every tile from alignment point through post-cliff clearance must support
     *  one cardinal line. Otherwise this crossing is rejected entirely. */
    private boolean straightCliffCorridorPassable(CliffCrossing crossing) {
        MCache mc = mcache();
        Coord tile = crossing.stage;
        int steps = CLIFF_APPROACH_TILES + 1 + (int) CLIFF_CLEAR_TILES;
        for (int i = 0; i <= steps; i++, tile = tile.add(crossing.dir))
            if (!passable(mc, tile)) return false;
        return true;
    }

    /**
     * Farthest tile in {@code path} within LEG_TILES whose straight segment from
     * pos stays out of the panic zone, and at least MIN_LEG_TILES away so the
     * click actually moves us. Returns null if no such tile exists (pinned
     * against a hazard) — the caller then holds instead of clicking in place.
     */
    private Coord pickWaypoint(Coord2d pos, List<Coord> path, List<Hazard> dangers) {
        Coord chosen = null;
        // Near a hazard, cap the leg short so the walked straight line follows
        // the planned curve around the buffer instead of chording across its
        // corner. Otherwise use the adaptive reach (shrinks on a cliff so we
        // inch across, regrows on open ground for speed).
        int legCap = (int) Math.round(legReachTiles);
        if (nearestWithin(dangers, pos, keepTiles + LEG_TILES + 4) != null)
            legCap = 3;
        int limit = Math.min(legCap, path.size());
        // If the path crosses a cliff within reach, extend the waypoint to at
        // least CLIFF_CLEAR_TILES past the crossing — one click that carries
        // over AND beyond the rim, never a waypoint sitting on the edge.
        {
            MCache mc = mcache();
            Coord prev = pos.floor(tilesz);
            int scan = Math.min(limit + (int) CLIFF_CLEAR_TILES + 2, path.size());
            for (int i = 0; i < scan; i++) {
                Coord cur = path.get(i);
                boolean cliff;
                try {
                    cliff = cliffBetween(mc, prev, cur);
                } catch (RuntimeException e) {
                    break;
                }
                if (cliff) {
                    limit = Math.min(path.size(), i + 1 + (int) CLIFF_CLEAR_TILES);
                    break;
                }
                prev = cur;
            }
        }
        for (int i = 0; i < limit; i++) {
            Coord2d c = tileCenter2d(path.get(i));
            if (!segmentClear(pos, c, dangers))
                break; // corridor hits the panic zone — stop extending
            if (pos.dist(c) / TILE >= MIN_LEG_TILES)
                chosen = path.get(i);
        }
        // Whole leg is short but clear (near the goal): take the last tile.
        if (chosen == null) {
            Coord last = path.get(Math.min(limit, path.size()) - 1);
            if (segmentClear(pos, tileCenter2d(last), dangers)
                    && pos.dist(tileCenter2d(last)) / TILE > arriveTolTiles)
                chosen = last;
        }
        return chosen;
    }

    /** A one-tile A* frontier is still useful detour progress. The normal picker
     *  rejects sub-two-tile clicks for efficiency; this fallback accepts the
     *  farthest clear tile at least a quarter tile away so BotWalker never mistakes
     *  a short safe route-around step for a reason to stand still. */
    private Coord pickSafeMicroWaypoint(Coord2d pos, List<Coord> path, List<Hazard> dangers) {
        Coord chosen = null;
        int limit = Math.min(3, path.size());
        for (int i = 0; i < limit; i++) {
            Coord tile = path.get(i);
            Coord2d point = tileCenter2d(tile);
            if (!segmentClear(pos, point, dangers)
                    && !segmentIsMonotonicEgress(pos, point, dangers))
                break;
            if (pos.dist(point) / TILE >= 0.25)
                chosen = tile;
        }
        return chosen;
    }

    /** Permit only outward movement when actual player position starts slightly
     *  inside a keep ring. Ordinary segmentClear rejects t=0 and otherwise makes
     *  every escape step impossible. Distance from each overlapping hazard must
     *  never decrease, and endpoint must gain real clearance. */
    private boolean segmentIsMonotonicEgress(Coord2d from, Coord2d to,
                                              List<Hazard> dangers) {
        double keepEff = Math.max(panicTiles, keepTiles - CORNER_SLACK);
        List<Hazard> pressing = new ArrayList<>();
        for (Hazard h : dangers)
            if (h.withinKeep(from, keepEff))
                pressing.add(h);
        if (pressing.isEmpty()) return false;

        Coord2d seg = to.sub(from);
        double len = seg.abs();
        if (len < TILE * 0.25) return false;
        Coord2d dir = seg.div(len);
        Map<Hazard, Double> previous = new HashMap<>();
        for (Hazard h : pressing)
            previous.put(h, h.distTo(from));

        for (double t = 0; t <= len; t += TILE / 4) {
            Coord2d p = from.add(dir.mul(t));
            for (Hazard h : dangers) {
                if (pressing.contains(h)) {
                    double d = h.distTo(p);
                    if (d + TILE * 0.05 < previous.get(h))
                        return false;
                    previous.put(h, d);
                } else if (h.withinKeep(p, keepEff)) {
                    return false; // do not escape one animal by entering another
                }
            }
        }
        for (Hazard h : pressing)
            if (h.distTo(to) < h.distTo(from) + TILE * 0.10)
                return false;
        return true;
    }

    /** Corner slack (tiles): how far a leg's straight line may dip inside the keep
     *  ring to absorb the small overshoot between adjacent planned tiles. Small,
     *  because near-hazard legs are also capped short (see pickWaypoint) so the
     *  walked line hugs the planned curve instead of chording across a corner. */
    private static final double CORNER_SLACK = 1;

    /**
     * True if the straight segment pos→to keeps clear of every hazard's keep-out
     * zone (rect- or circle-shaped, matching what's drawn). Checked at keepTiles
     * minus a small corner slack (floored at panicTiles): the tile plan already
     * routes at keepTiles, so allowing that slight dip lets adjacent-tile legs
     * hug the planned corridor, while a head-on approach to a blocking hazard
     * still stops at the keep boundary rather than creeping to the panic line.
     */
    private boolean segmentClear(Coord2d pos, Coord2d to, List<Hazard> dangers) {
        if (dangers.isEmpty()) return true;
        double keepEff = Math.max(panicTiles, keepTiles - CORNER_SLACK);
        Coord2d seg = to.sub(pos);
        double len = seg.abs();
        if (len < 1e-6) return !keepBlocked(dangers, pos, keepEff);
        Coord2d dir = seg.div(len);
        // Sample every half-tile — a full-tile step can skip over a thin corner
        // of the keep rectangle.
        for (double t = 0; t <= len; t += TILE / 2) {
            if (keepBlocked(dangers, pos.add(dir.mul(t)), keepEff))
                return false;
        }
        return !keepBlocked(dangers, to, keepEff);
    }

    // ── Tile-level planning (the meta layer) ─────────────────────────────────

    /** Tile names the local pathfinder also treats as walls. */
    private static boolean blockedTileName(String name) {
        return name.equals("gfx/tiles/deep")
            || name.equals("gfx/tiles/cave")
            || name.equals("gfx/tiles/nil")
            || name.startsWith("gfx/tiles/rocks/");
    }

    private enum PlanEnd { REACHED, BUDGET, EXHAUSTED }

    private static final class Plan {
        /** Tile path from start (exclusive) to target/frontier, or null. */
        final List<Coord> path;
        final PlanEnd end;
        Plan(List<Coord> path, PlanEnd end) {
            this.path = path;
            this.end = end;
        }
        boolean reachedGoal() { return end == PlanEnd.REACHED; }
        boolean canAdvance() { return path != null && !path.isEmpty(); }
    }

    /** Full-budget plan toward a real destination. */
    private Plan planRoute(Coord start, Coord goal, List<Hazard> dangers) {
        return planRoute(start, goal, dangers, PLAN_BUDGET);
    }

    /**
     * A* over MCache tiles across every loaded grid. Unloaded tiles are
     * impassable (they become passable as walking streams grids in). If the
     * destination is unreachable within loaded map, returns the path to the
     * closest-approach tile instead — walking it loads more map, and the next
     * leg re-plans from there.
     */
    private Plan planRoute(Coord start, Coord goal, List<Hazard> dangers, int budget) {
        MCache mc = mcache();

        Map<Coord, Double> g = new HashMap<>();
        Map<Coord, Coord> parent = new HashMap<>();
        Set<Coord> closed = new HashSet<>();
        PriorityQueue<double[]> open = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
        // entries: {f, g, x, y}

        g.put(start, 0.0);
        open.add(new double[]{start.dist(goal), 0, start.x, start.y});

        Coord bestApproach = start;
        double bestH = start.dist(goal);
        int expanded = 0;

        while (!open.isEmpty() && expanded < budget) {
            double[] cur = open.poll();
            Coord c = new Coord((int) cur[2], (int) cur[3]);
            if (closed.contains(c)) continue;
            closed.add(c);
            expanded++;

            double h = c.dist(goal);
            if (h < bestH) { bestH = h; bestApproach = c; }
            if (c.equals(goal))
                return new Plan(backtrack(parent, c, start), PlanEnd.REACHED);

            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    if (dx == 0 && dy == 0) continue;
                    Coord n = c.add(dx, dy);
                    if (closed.contains(n)) continue;
                    if (!passable(mc, n)) continue;
                    // Cliffs are climbable but risky (post-climb stuck): a heavy
                    // cost makes the route go AROUND when a modest detour exists,
                    // yet still CROSS when the cliff is the only way. Diagonal
                    // cliff-corner crossings are refused outright — climbs should
                    // happen straight-on.
                    boolean cliff = cliffBetween(mc, c, n);
                    if (cliff && dx != 0 && dy != 0) continue;
                    if (cliff && rejectedCliffEdges.contains(cliffEdgeKey(c, n)))
                        continue;
                    // No corner-cutting: diagonal needs both orthogonals open.
                    if (dx != 0 && dy != 0
                        && (!passable(mc, c.add(dx, 0)) || !passable(mc, c.add(0, dy))
                            || cliffBetween(mc, c, c.add(dx, 0)) || cliffBetween(mc, c, c.add(0, dy))))
                        continue;
                    // Hazard keep-out zone, rect- or circle-shaped to match the
                    // drawn buffer (skipped when planning hazard-free).
                    if (!dangers.isEmpty()
                            && keepBlocked(dangers, tileCenter2d(n), keepTiles))
                        continue;
                    double step = (dx != 0 && dy != 0) ? 1.4142 : 1.0;
                    if (cliff) step += CLIFF_CROSS_COST;
                    double ng = g.get(c) + step;
                    Double old = g.get(n);
                    if (old != null && old <= ng) continue;
                    g.put(n, ng);
                    parent.put(n, c);
                    open.add(new double[]{ng + n.dist(goal), ng, n.x, n.y});
                }
            }
        }

        // Budget ended while A* still had candidates: continue toward its lowest
        // f frontier. Returning closest Euclidean approach instead gets trapped
        // on the near side of a keep ring and discards lateral detour progress.
        if (expanded >= budget) {
            while (!open.isEmpty()) {
                double[] next = open.poll();
                Coord frontier = new Coord((int) next[2], (int) next[3]);
                if (!closed.contains(frontier))
                    return new Plan(backtrack(parent, frontier, start), PlanEnd.BUDGET);
            }
        }

        // Open set genuinely exhausted in loaded map: stream toward the closest
        // reachable point. State remains EXHAUSTED so callers do not confuse this
        // partial fallback with a complete safe route.
        if (!bestApproach.equals(start))
            return new Plan(backtrack(parent, bestApproach, start), PlanEnd.EXHAUSTED);
        return new Plan(null, PlanEnd.EXHAUSTED);
    }

    private static List<Coord> backtrack(Map<Coord, Coord> parent, Coord end, Coord start) {
        List<Coord> rev = new ArrayList<>();
        for (Coord c = end; c != null && !c.equals(start); c = parent.get(c))
            rev.add(c);
        List<Coord> path = new ArrayList<>(rev.size());
        for (int i = rev.size() - 1; i >= 0; i--)
            path.add(rev.get(i));
        return path;
    }

    /** Water/swamp tiles: crossable in principle, but never a way to escape an
     *  animal — you're slower in them and cornered at the far side. */
    private static boolean wetTileName(String name) {
        if (!name.startsWith("gfx/tiles/")) return false;
        String base = name.substring("gfx/tiles/".length());
        return base.contains("water")   // water, shallowwater, swampwater, bogwater...
            || base.equals("swamp") || base.equals("bog") || base.equals("fen")
            || base.equals("mire") || base.equals("deep") || base.startsWith("odeep");
    }

    /** Loaded and not a wall/water/void tile. Unloaded (Loading) = impassable. */
    /**
     * True if a cliff (ridge height-break) separates adjacent tiles a and b —
     * i.e. you can't just walk between them. Uses the same rule the terrain
     * renderer uses to draw a ridge: the corner-height difference exceeds the
     * tile's ridge threshold (breakz). Unknown/unloaded → treat as a cliff
     * (conservative: don't route blindly over a possible drop).
     */
    private boolean cliffBetween(MCache mc, Coord a, Coord b) {
        try {
            double diff = Math.abs(mc.getfz(a) - mc.getfz(b));
            double thresh = Math.min(breakzOf(mc, a), breakzOf(mc, b));
            return diff > thresh;
        } catch (Loading l) {
            return true;
        }
    }

    /** Did the straight walk from a to b cross at least one cliff edge? */
    private boolean crossedCliff(Coord2d a, Coord2d b) {
        MCache mc = mcache();
        Coord2d seg = b.sub(a);
        double len = seg.abs();
        if (len < 1e-6) return false;
        Coord2d dir = seg.div(len);
        Coord prev = a.floor(tilesz);
        for (double t = TILE / 2; t <= len + 1e-6; t += TILE / 2) {
            Coord cur = a.add(dir.mul(Math.min(t, len))).floor(tilesz);
            if (!cur.equals(prev)) {
                try {
                    if (cliffBetween(mc, prev, cur)) return true;
                } catch (RuntimeException e) {
                    // unloaded mid-sample — can't tell; assume no
                }
                prev = cur;
            }
        }
        return false;
    }

    /** Ridge break threshold for the tile at tc; +inf for non-ridge tiles. */
    private double breakzOf(MCache mc, Coord tc) {
        try {
            Tiler t = mc.tiler(mc.gettile(tc));
            if (t instanceof haven.resutil.Ridges.RidgeTile)
                return ((haven.resutil.Ridges.RidgeTile) t).breakz();
        } catch (Loading l) {
        } catch (RuntimeException e) {
        }
        return Double.POSITIVE_INFINITY;
    }

    private boolean passable(MCache mc, Coord tc) {
        if (avoidTiles.contains(tc)) return false; // stuck-spot no-go blob
        try {
            int t = mc.gettile(tc);
            Resource res = mc.tilesetr(t);
            if (res == null) return false;
            if (blockedTileName(res.name)) return false;
            if (avoidWetTiles && wetTileName(res.name)) return false;
            return true;
        } catch (Loading l) {
            return false;
        }
    }

    private boolean isClimbing() {
        Gob me = gui.map.player();
        return me != null && Boolean.TRUE.equals(me.imClimbing);
    }

    /** Raw terrain Z, unaffected by Flat World rendering. */
    private Double terrainZ(Coord2d c) {
        try {
            return mcache().zsurf.getz(c);
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private boolean caveStageReached(Gob me, Gob portal, Coord2d stage, double entranceZ,
            double requiredAngle) {
        if (me.rc.dist(stage) / TILE > CAVE_APPROACH_TOL_TILES)
            return false;
        Coord2d toEntrance = portal.rc.sub(me.rc);
        double actualAngle = Math.atan2(toEntrance.y, toEntrance.x);
        double angleGap = Math.atan2(Math.sin(actualAngle - requiredAngle),
                                     Math.cos(actualAngle - requiredAngle));
        if (Math.abs(Math.toDegrees(angleGap)) > CAVE_ANGLE_TOLERANCE_DEG)
            return false;
        Double actualZ = terrainZ(me.rc);
        return actualZ != null && Math.abs(actualZ - entranceZ) <= CAVE_Z_TOLERANCE;
    }

    private Double playerZ() {
        Gob me = gui.map.player();
        if (me == null) return null;
        return terrainZ(me.rc);
    }

    /** Explicit signed test: both climbing up (+20) and down (-20) count. */
    private static boolean isCliffZChange(double from, double to) {
        double delta = to - from;
        return delta >= Z_CHANGE_THRESHOLD || delta <= -Z_CHANGE_THRESHOLD;
    }

    /** Wait five full seconds after the most recent settled Z change. If map
     *  placement updates the height again during the wait, restart the clock. */
    private void waitAfterZChange() throws InterruptedException {
        Double current = playerZ();
        if (current == null) return;
        if (lastPlayerZ == null) {
            lastPlayerZ = current;
            return;
        }
        if (!isCliffZChange(lastPlayerZ, current)) {
            lastPlayerZ = current;
            return;
        }

        double from = lastPlayerZ;
        double settled = current;
        lastPlayerZ = current;
        long stableSince = System.currentTimeMillis();
        int announcedSecond = -1;
        ensureStopped();

        while (true) {
            if (Thread.interrupted())
                throw new InterruptedException();
            long elapsed = System.currentTimeMillis() - stableSince;
            if (elapsed >= Z_CHANGE_PAUSE_MS)
                break;

            int seconds = (int) Math.ceil((Z_CHANGE_PAUSE_MS - elapsed) / 1000.0);
            if (seconds != announcedSecond) {
                status(String.format("Cliff Z changed %+.1f (%.1f to %.1f) — waiting %ds",
                    settled - from, from, settled, seconds));
                announcedSecond = seconds;
            }
            Thread.sleep(POLL_MS);

            Double next = playerZ();
            if (next != null && isCliffZChange(settled, next)) {
                from = settled;
                settled = next;
                lastPlayerZ = next;
                stableSince = System.currentTimeMillis();
                announcedSecond = -1;
            }
        }
        status("Elevation stable — continuing");
    }

    /** Block until the cliff-climb animation ends (bounded, so a stuck pose can't
     *  hang the walker forever). */
    private void waitWhileClimbing() throws InterruptedException {
        boolean announced = false;
        long t0 = System.currentTimeMillis();
        while (isClimbing() && System.currentTimeMillis() - t0 < 20_000) {
            if (Thread.interrupted()) throw new InterruptedException();
            if (!announced) {
                status("Climbing a cliff — waiting for the animation to finish");
                announced = true;
            }
            Thread.sleep(200);
        }
    }

    private static Coord tileCenter(Coord tc) {
        return new Coord(tc.x * 11 + 5, tc.y * 11 + 5);
    }

    private static Coord2d tileCenter2d(Coord tc) {
        return new Coord2d(tc.x * TILE + TILE / 2, tc.y * TILE + TILE / 2);
    }

    // ── Local pf leg execution ───────────────────────────────────────────────

    private enum Leg { PROGRESS, DANGER, SLOW, FAILED, NO_PLAYER }

    /** World-coord overload used by hold moves. */
    private Leg runLeg(Coord2d aim, List<Hazard> dangers) throws InterruptedException {
        return runLeg(aim.floor(), dangers, false);
    }

    private Leg runLeg(Coord aimC, List<Hazard> dangers) throws InterruptedException {
        return runLeg(aimC, dangers, false);
    }

    /**
     * One local A* leg (the ctrl+shift+click pathfinder), waited out with
     * danger polling. PROGRESS when it walked, FAILED when it found no path,
     * DANGER on a panic bail.
     *
     * {@code flee}: this leg IS the escape — the pursuer being close is the
     * premise, not an emergency. The panic-halt is disabled (stopping mid-flee
     * with an animal on your heels is how you die); the leg runs to completion
     * and the caller re-evaluates from the new position.
     */
    private Leg runLeg(Coord aimC, List<Hazard> dangers, boolean flee) throws InterruptedException {
        return runLeg(aimC, dangers, flee, false);
    }

    private Leg runLeg(Coord aimC, List<Hazard> dangers, boolean flee, boolean detectSlow)
            throws InterruptedException {
        List<Coord2d> trace = replayingWalkedPath ? null : new ArrayList<>();
        Gob traceStart = gui.map.player();
        if (trace != null && traceStart != null) trace.add(traceStart.rc);
        try {
        // Never fire a move mid-climb — wait the animation out first.
        if (isClimbing()) waitWhileClimbing();
        waitAfterZChange();
        holding = false;
        gui.map.pfLeftClick(aimC, null);

        Thread.sleep(200); // let the pf thread spawn
        if (gui.map.pfthread == null)
            return Leg.FAILED;

        int idle = 0;
        boolean moved = false;
        long slowWindowStart = System.currentTimeMillis();
        Coord2d slowWindowPos = traceStart == null ? null : traceStart.rc;
        while (true) {
            if (Thread.interrupted())
                throw new InterruptedException();
            Gob me = gui.map.player();
            if (me == null) return Leg.NO_PLAYER;
            sampleWalkedTrace(trace, me.rc);

            if (!flee && nearestWithin(dangers(), me.rc, panicTiles) != null) {
                if (gui.map.pfthread != null && gui.map.pfthread.isAlive())
                    gui.map.pfthread.interrupt();
                ensureStopped();
                waitAfterZChange();
                return Leg.DANGER;
            }

            boolean pfAlive = gui.map.pfthread != null && gui.map.pfthread.isAlive();
            // A cliff climb freezes position and velocity for several seconds
            // mid-leg — that's the animation playing, not being stuck. Count it
            // as active movement so the idle timeout doesn't fire during it.
            boolean climbing = Boolean.TRUE.equals(me.imClimbing);
            boolean moving = me.getv() > 0 || climbing;
            if (detectSlow && !climbing && slowWindowPos != null
                    && System.currentTimeMillis() - slowWindowStart >= SLOW_MOVE_WINDOW_MS) {
                double windowTiles = slowWindowPos.dist(me.rc) / TILE;
                double remainingTiles = me.rc.dist(new Coord2d(aimC.x, aimC.y)) / TILE;
                if (moving && windowTiles < SLOW_MOVE_MAX_TILES
                        && remainingTiles > SLOW_MOVE_MIN_REMAINING_TILES) {
                    if (gui.map.pfthread != null && gui.map.pfthread.isAlive())
                        gui.map.pfthread.interrupt();
                    ensureStopped();
                    return Leg.SLOW;
                }
                slowWindowStart = System.currentTimeMillis();
                slowWindowPos = me.rc;
            }
            if (!pfAlive && !moving) {
                waitAfterZChange();
                return moved ? Leg.PROGRESS : Leg.FAILED;
            }

            Thread.sleep(POLL_MS);
            if (moving) {
                moved = true;
                idle = 0;
            } else {
                idle += POLL_MS;
                if (idle > 5000) {
                    waitAfterZChange();
                    return moved ? Leg.PROGRESS : Leg.FAILED;
                }
            }
        }
        } finally {
            finishWalkedTrace(trace);
        }
    }

    /** Dense samples make each rewind click stay on geometry actually traversed. */
    private void sampleWalkedTrace(List<Coord2d> trace, Coord2d pos) {
        if (trace == null || pos == null) return;
        if (trace.isEmpty() || trace.get(trace.size() - 1).dist(pos) / TILE >= TRACE_SAMPLE_TILES)
            trace.add(pos);
    }

    private void finishWalkedTrace(List<Coord2d> trace) {
        if (trace == null) return;
        Gob me = gui.map.player();
        if (me != null) {
            Coord2d end = me.rc;
            if (trace.isEmpty() || trace.get(trace.size() - 1).dist(end) / TILE > 0.05)
                trace.add(end);
        }
        if (trace.size() < 2) return;
        walkedLegs.addLast(new ArrayList<>(trace));
        while (walkedLegs.size() > MAX_WALKED_LEGS)
            walkedLegs.removeFirst();
    }

    private void ensureStopped() {
        if (holding) return;
        holding = true;
        Gob player = gui.map.player();
        if (player != null && player.getattr(Moving.class) != null)
            gui.map.wdgmsg("gk", 27);
    }

    // ── Hazards ──────────────────────────────────────────────────────────────

    /** Something to keep clear of: a live animal (point) or a Danger area (rect). */
    public interface Hazard {
        Coord2d nearestTo(Coord2d p);
        default double distTo(Coord2d p) { return nearestTo(p).dist(p); }
        /**
         * Is world point {@code p} inside this hazard's keep-out zone at
         * {@code keepTilesN} tiles? Default is a circle (correct for a point
         * animal). Rect areas override with a RECTANGULAR expansion so the
         * blocked region matches the rectangular buffer drawn in the world —
         * otherwise the planner routes through the buffer's corners, which are
         * painted red but sit outside the circle.
         */
        default boolean withinKeep(Coord2d p, double keepTilesN) {
            return distTo(p) < keepTilesN * TILE;
        }
    }

    private static final class PointHazard implements Hazard {
        final Coord2d c;
        PointHazard(Coord2d c) { this.c = c; }
        public Coord2d nearestTo(Coord2d p) { return c; }
    }

    private static final class RectHazard implements Hazard {
        final MarkedArea a;
        RectHazard(MarkedArea a) { this.a = a; }
        public Coord2d nearestTo(Coord2d p) { return a.nearestWorld(p); }
        public boolean withinKeep(Coord2d p, double keepTilesN) {
            return a.withinKeepTiles(p, keepTilesN);
        }
    }

    /** Any hazard's keep-out zone (rect- or circle-shaped) covers point p. */
    private boolean keepBlocked(List<Hazard> dangers, Coord2d p, double keepTilesN) {
        for (Hazard h : dangers)
            if (h.withinKeep(p, keepTilesN)) return true;
        return false;
    }

    /** All live hazards currently loaded: dangerous animals + Danger test areas. */
    public List<Hazard> dangers() {
        List<Hazard> out = new ArrayList<>();
        List<Gob> snapshot = new ArrayList<>();
        synchronized (gui.map.glob.oc) {
            for (Gob gob : gui.map.glob.oc)
                snapshot.add(gob);
        }
        for (Gob gob : snapshot) {
            if (gob.id == gui.map.plgob) continue;
            Resource res = gob.getres();
            if (res == null || res.name == null) continue;
            String rn = res.name;
            if (rn.equals("gfx/borka/body")) {
                if (!avoidPlayers) continue;
            } else if (!haven.automated.movement.Hazards.dangerous(rn)) {
                // Through the framework's reading rather than the raw aggro
                // list, so this walker and the Steersman cannot disagree about
                // which animals are worth a detour. Two answers to that would
                // show up as Smart Walk swerving round a fox that Walk Here
                // strolls past, with nothing to say why.
                continue;
            }
            if (gob.knocked != null && gob.knocked) continue; // skip KO'd/dead
            out.add(new PointHazard(gob.rc));
        }
        // User-marked Danger areas act as stand-in animals for testing.
        if (gui.botAreaManager != null) {
            for (MarkedArea a : gui.botAreaManager.getAreas()) {
                if (a.type == MarkedArea.Type.DANGER && a.resolvedUl != null)
                    out.add(new RectHazard(a));
            }
            // DangerM: a live hazard that follows the mouse cursor, simulating a
            // walking animal so avoidance can be tested without a real one.
            // Reading the position fresh here (every dangers() call, i.e. every
            // ~100ms poll) is what makes it track in near-real time.
            if (gui.botAreaManager.dangerMActive()) {
                Coord2d p = gui.botAreaManager.dangerMPos();
                if (p != null) out.add(new PointHazard(p));
            }
        }
        return out;
    }

    /** Nearest hazard within {@code r} tiles of {@code p}, or null. */
    private Hazard nearestWithin(List<Hazard> dangers, Coord2d p, double r) {
        return nearestWithinW(dangers, p, r * TILE);
    }

    /** Same, but radius given in world units. */
    private Hazard nearestWithinW(List<Hazard> dangers, Coord2d p, double rw) {
        double best = rw;
        Hazard found = null;
        for (Hazard h : dangers) {
            double d = h.distTo(p);
            if (d < best) { best = d; found = h; }
        }
        return found;
    }

    /** Nearest hazard within keepTiles of the player, or null. */
    public Hazard nearestDanger() {
        Gob player = gui.map.player();
        if (player == null) return null;
        return nearestWithin(dangers(), player.rc, keepTiles);
    }
}
