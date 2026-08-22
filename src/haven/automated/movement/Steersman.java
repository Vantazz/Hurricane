package haven.automated.movement;

import haven.Coord;
import haven.Coord2d;
import haven.GameUI;
import haven.Gob;
import haven.Loading;
import haven.MCache;
import haven.Moving;
import haven.Utils;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static haven.OCache.posres;

/**
 * The closed-loop mover.
 *
 * The old local pathfinder planned once against a snapshot of the world, then
 * executed the resulting waypoint list blindly — clicking each one and sleeping
 * for its estimated travel time. Nothing re-examined the world during execution
 * (its {@code moveinterupted} flag is never set from outside the class), so an
 * animal that walked into the path could not be noticed. Every recovery
 * heuristic layered above it existed to infer, after the fact, that something
 * had gone wrong.
 *
 * This runs the opposite way round. Ten times a second it rebuilds {@link Nav}
 * from the world as it is now, replans, and steers toward a point a few tiles
 * ahead of itself. Nothing is ever committed to. "An animal walked into my path"
 * therefore is not an event to be handled — the next replan simply routes around
 * it — and neither is "I got stuck", which shows up as missing progress and is
 * answered by {@link PenaltyField} rather than by enumerated cases.
 *
 * Steering is pure pursuit: it clicks a moving carrot a few tiles along the
 * plan rather than clicking plan vertices and waiting for arrival. Keeping the
 * click short means the character never leaves our control for long enough to
 * walk into something we've since noticed.
 *
 * Blocks the calling thread until it finishes; interrupt to abort.
 */
public class Steersman {
    public enum Result {
        ARRIVED,
        /** No player gob (zoning, logout). */
        NO_PLAYER,
        /** The goal supplier had nothing for us long enough to give up. */
        NO_GOAL,
        /** No route exists through the world as currently known. */
        UNREACHABLE,
        /** A route exists but we could not make progress along it. */
        STUCK,
        INTERRUPTED
    }

    private static final double TILE = MCache.tilesz.x;
    /** How far around a portal the cliff is treated as opened. */
    private static final double MOUTH_CARVE_TILES = 3.5;

    // ── Tunables ─────────────────────────────────────────────────────────────

    /** Control period. 100ms is the reactivity budget the whole design buys. */
    public long tickMs = 100;
    /** Local window half-width in tiles. */
    public int localRadiusTiles = 28;
    /** How far ahead along the plan to aim the click. */
    /**
     * How far ahead along the plan to aim the click.
     *
     * Was four tiles, which meant a click roughly twice a second: the carrot
     * slid forward as fast as the character walked, so the aim had always
     * drifted past the re-click threshold by the next control tick. Every one
     * of those clicks cancels whatever action is running, and drinking never
     * survived a walk.
     *
     * The length was never what kept the walk safe -- string pulling is. The
     * aim only advances while line of sight to it holds, so a twenty-tile aim
     * is a twenty-tile straight walk the character can actually take, and the
     * plan is still rebuilt ten times a second underneath it. What the short
     * click bought was that a stale order could not run for long; that is now
     * bought properly, by checking each tick whether the order still holds.
     *
     * Kept inside the local window so the aim is always somewhere Nav can
     * still see well enough to judge.
     */
    public double carrotTiles = 20;
    /** Arrival tolerance. */
    public double arriveTolTiles = 2;
    /** Judge arrival by where the LOAD is, not the puller. For callers whose
     *  errand is to put a cart somewhere rather than to go somewhere. */
    public boolean arriveWithLoad = false;
    /** Gobs that travel with the character — a shouldered load, say —
     *  and so must not be planned around as though they stood still. */
    public java.util.Set<Long> carried = new java.util.HashSet<>();
    /**
     * Hazard rings, in tiles: inside hard is refused, cost tapers out to soft.
     *
     * Eight tiles was chosen for a walker somebody was watching. A bot is not
     * watched: it will stand chopping while a boar closes, and the cost of being
     * wrong is not a detour, it is the character. An animal crosses eight tiles
     * in a couple of seconds — less time than one replan — so the distance has
     * to cover the reaction as well as the gap.
     *
     * Generous on purpose. Ground refused near an animal is ground worked later;
     * ground entered beside one may be worked never.
     */
    public double hardTiles = 16;
    public double softTiles = 40;
    /**
     * Never come to REST closer than this to a hazard.
     *
     * Distinct from {@link #hardTiles} on purpose. Passing an animal at speed
     * through a gap is a risk worth taking when the route needs it; parking next
     * to one is not. Without this the walker would happily creep to the very lip
     * of the hard ring whenever the destination sat inside it — which is the
     * worst possible place to stand and wait.
     */
    public double standoffTiles = 13;
    /** Treat other players as hazards. */
    public boolean avoidPlayers = false;
    /** Refuse water and bog while fleeing — you don't escape anything by wading. */
    public boolean dryFlee = true;
    /** Give up after this long without getting meaningfully closer. */
    public long noProgressGiveUpMs = 90_000;
    /** How long an arrival must hold before it is believed. */
    public long arriveConfirmMs = 500;
    /** How long "the pocket we're in is sealed" must hold before it is believed.
     *  Long enough that a half-loaded window doesn't read as a wall. */
    public long sealedConfirmMs = 2_500;
    /** How long the local planner may return nothing at all before the walk is
     *  handed back up. Much shorter than {@link #noProgressGiveUpMs}, which
     *  covers a walk that is moving but getting nowhere; producing no route
     *  whatsoever is a far stronger signal and deserves a faster answer. */
    public long noRouteGiveUpMs = 8_000;
    /** Global route refresh period. */
    public long globalIntervalMs = 1_500;
    /** How far out to tell the global planner about walls. Well past the local
     *  window, since the point is to see an enclosure whole before aiming into
     *  it, and a palisade you are standing next to is already too late. */
    public int globalWallRadiusTiles = 120;

    /** Extra hazard providers; the standard two are installed by the ctor. */
    public final List<Hazards.Source> sources = new ArrayList<>();
    public final PenaltyField penalties = new PenaltyField();

    /** Live status for a UI label. */
    public Consumer<String> statusSink = null;

    // ── State ────────────────────────────────────────────────────────────────

    private final GameUI gui;
    private Nav nav;

    private Coord2d lastClick = null;
    private long lastClickAt = 0;
    private int deadClicks = 0;
    /** This tick's Nav and hazard distance, so {@link #steer} can ask whether
     *  the order it already gave is still a good one. */
    private Nav holdNav = null;
    private double holdHazardTiles = Double.POSITIVE_INFINITY;

    private Coord2d progressFrom = null;
    private long progressSince = 0;
    private double bestDist = Double.MAX_VALUE;
    private long bestAt = 0;
    private int stalls = 0;

    private List<Coord> globalPath = new ArrayList<>();
    private long globalAt = 0;
    private Coord globalGoalTile = null;

    private boolean fleeing = false;
    /** When we first read ourselves as being at the goal; 0 when we aren't. */
    private long arrivedSince = 0;
    /** When the surrounding pocket first read as sealed; 0 when it doesn't. */
    private long sealedSince = 0;
    /** When a haul first found no route at all; 0 when it has one. */
    private long noRouteSince = 0;
    /** Current footprint/climb rules; re-detected each tick. */
    private volatile MoveProfile profile = MoveProfile.ON_FOOT;

    /** What the walker currently thinks it's dragging around, for bots and UI. */
    public MoveProfile profile() { return profile; }

    /** Nearer than this and the click would ask for no movement at all. */
    private static final double MIN_CLICK = 2.0;
    /** Re-click when the aim has moved this far, or after {@link #CLICK_MAX_MS}. */
    private static final double RECLICK_TILES = 1.2;
    private static final long CLICK_MAX_MS = 600;
    /** Never click something too close to actually move us. */
    private static final double MIN_CARROT_TILES = 1.0;
    /** Shortest straight-line aim still worth taking over a corner-cutting one. */
    private static final double LOS_ACCEPT_TILES = 0.5;
    /** Floor on re-click spacing. Without this, a target the server refuses gets
     *  re-clicked every control tick — which is exactly what "ten little
     *  adjustments that do nothing" looks like from the outside. */
    private static final long CLICK_MIN_GAP_MS = 350;
    /** Consecutive clicks at the same spot with no movement before we stop
     *  believing that spot is reachable and aim elsewhere. */
    private static final int DEAD_CLICK_LIMIT = 3;
    /** Re-aim once the standing order has this little left to run. Short
     *  enough that the next order is issued before the character stops, so
     *  the walk stays continuous. */
    private static final double FINISH_TILES = 4.0;
    /** How far the new aim may sit off the line we are already walking before
     *  it counts as a different route rather than more of this one. */
    private static final double HOLD_DRIFT_TILES = 2.0;
    /** Fine control resumes this far outside the hard hazard ring. Nothing is
     *  held near an animal: the order would keep running for a couple of
     *  seconds, and two seconds is the whole reaction budget. */
    private static final double HOLD_HAZARD_MARGIN = 10.0;
    /** Progress is judged over this window. */
    private static final long PROGRESS_WINDOW_MS = 2_500;
    private static final double PROGRESS_MIN_TILES = 1.0;
    /**
     * Flee thresholds as DISTANCES past the hard ring, not as cost values.
     *
     * They used to be cost thresholds, which silently coupled them to
     * {@link Nav#hazardWeight} and to the width of the soft band: raising the
     * avoidance radius moved the flee trigger outwards too, so the planner would
     * route through a band the flee logic immediately ran away from, and the
     * walker dithered. In tiles the two can't drift apart.
     */
    private static final double FLEE_ENTER_PAST_HARD = 1.0;
    private static final double FLEE_EXIT_PAST_HARD = 5.0;

    /**
     * How near the nearest thing that could hurt us is, in tiles.
     *
     * Asked fresh, not read off the last plan. Bots spend most of their time NOT
     * walking — chopping, waiting for a tree to fall, putting something down —
     * and a danger check that only happens inside the walker guards them during
     * precisely the moments they are least in danger.
     *
     * @return distance in tiles, or a large number when nothing is about.
     */
    public double dangerTiles() {
        try {
            Gob me = (gui.map == null) ? null : gui.map.player();
            if (me == null) return Double.MAX_VALUE;
            syncTunables();
            return nearestHazardTiles(Hazards.collect(sources), me.rc);
        } catch (RuntimeException e) {
            return Double.MAX_VALUE;
        }
    }

    /**
     * How near something must be before a bot abandons what it is doing.
     *
     * Wider than the routing radius, because they answer different questions.
     * The routing radius is ground a route may not cross — a line on a map, and
     * a walker just outside it is fine, because it is already moving. A bot
     * standing in the open with an axe is not moving, and by the time something
     * reaches the edge of that same ring it is a second away.
     *
     * So: refuse to route within one ring, refuse to keep working within a
     * larger one.
     */
    public double alarmTiles = 26;

    /** Where the nearest danger is, so a caller can put ground between it and
     *  themselves rather than guessing a direction. */
    public Coord2d dangerAt() {
        try {
            Gob me = (gui.map == null) ? null : gui.map.player();
            if (me == null) return null;
            syncTunables();
            Coord2d worst = null;
            double near = Double.MAX_VALUE;
            for (Hazard z : Hazards.collect(sources)) {
                Coord2d c = z.centre();
                if (c == null) continue;
                double d = c.dist(me.rc);
                if (d < near) { near = d; worst = c; }
            }
            return worst;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Is something close enough that whatever we are doing should stop? */
    public boolean inDanger() {
        return dangerTiles() < alarmTiles;
    }

    /**
     * A point directly away from the nearest danger.
     *
     * Not routed and not checked against the map — deliberately. This is the
     * answer for the case where the map has already said it has nothing to
     * offer, and a refused click costs a tick while standing still costs
     * whatever is walking towards us.
     */
    private Coord2d awayFrom(List<Hazard> hazards, Coord2d pos) {
        Coord2d worst = null;
        double near = Double.MAX_VALUE;
        for (Hazard z : hazards) {
            Coord2d c = z.centre();
            if (c == null) continue;
            double d = c.dist(pos);
            if (d < near) { near = d; worst = c; }
        }
        if (worst == null) return null;
        Coord2d away = pos.sub(worst);
        if (away.abs() < 1e-6) away = new Coord2d(1, 0);
        return pos.add(away.mul((hardTiles * TILE) / away.abs()));
    }

    /** The two standard sources, kept so the public tunables stay live. */
    private final Hazards.Creatures creatures;
    private final Hazards.MarkedDanger marked;

    public Steersman(GameUI gui) {
        this.gui = gui;
        creatures = new Hazards.Creatures(gui, hardTiles, softTiles, avoidPlayers);
        marked = new Hazards.MarkedDanger(gui, hardTiles, softTiles);
        sources.add(creatures);
        sources.add(marked);
    }

    /** Push the public tunables into the standard sources before each collect,
     *  so changing them mid-walk actually takes effect. */
    private void syncTunables() {
        creatures.hardTiles = hardTiles;
        creatures.softTiles = softTiles;
        creatures.includePlayers = avoidPlayers;
        marked.hardTiles = hardTiles;
        marked.softTiles = softTiles;
    }

    /**
     * Say what is happening, somewhere it can be read.
     *
     * The label is overwritten as fast as the loop runs, so anything that lasts
     * a tenth of a second is a flicker nobody can catch — and those are exactly
     * the interesting ones, because a message that only appears for a moment is
     * a decision the walker made and immediately moved on from. Every CHANGE of
     * message is therefore also posted to chat, where it stays; repeats are not,
     * or a walk would fill the log with "Walking — 12 tiles to go".
     */
    private void status(String s) {
        if (statusSink != null) statusSink.accept(s);
        if (s == null) return;
        // Compared with the numbers taken out.
        //
        // A status label is overwritten faster than it can be read, so the ones
        // that matter have to reach the chat log to be quoted back at all. But
        // most of them carry a live figure — tiles remaining, cells reachable,
        // seconds waited — so comparing the whole string means every tick counts
        // as a new message and the log fills with the same sentence.
        //
        // What identifies a status is its wording. Post when THAT changes and
        // the log reads as a list of decisions.
        String key = s.replaceAll("[-+0-9.,]+", "#");
        if (key.equals(lastStatusKey)) return;
        lastStatusKey = key;
        // Not the progress counters. Those carry no decision at all.
        if (s.startsWith("Walking —") || s.startsWith("Hauling —")) return;
        if (gui != null) gui.msg(MoveDebug.stamp() + s, java.awt.Color.LIGHT_GRAY);
    }

    private String lastStatusKey = null;

    // ── Entry points ─────────────────────────────────────────────────────────

    public Result walkTo(Coord2d fixed) throws InterruptedException {
        return walkTo(() -> fixed);
    }

    /**
     * Walk until we reach whatever {@code goal} currently points at.
     *
     * The goal is a supplier rather than a value on purpose: marked objectives
     * are re-resolved from their grid anchor every pass, so a coordinate-space
     * re-anchor (leaving a cave, a long teleport) is absorbed here instead of
     * sending the walk to a stale absolute position.
     */
    public Result walkTo(Supplier<Coord2d> goal) throws InterruptedException {
        reset();
        long goalMissingSince = 0;

        try {
            while (true) {
                if (Thread.interrupted()) throw new InterruptedException();

                Gob me = gui.map == null ? null : gui.map.player();
                if (me == null) {
                    status("Waiting for the character...");
                    Thread.sleep(tickMs);
                    if (goalMissingSince == 0) goalMissingSince = System.currentTimeMillis();
                    if (System.currentTimeMillis() - goalMissingSince > 15_000)
                        return Result.NO_PLAYER;
                    continue;
                }
                Coord2d pos = me.rc;

                Coord2d dest = goal.get();
                if (dest == null) {
                    if (goalMissingSince == 0) goalMissingSince = System.currentTimeMillis();
                    status("Objective not resolvable yet...");
                    if (System.currentTimeMillis() - goalMissingSince > 20_000)
                        return Result.NO_GOAL;
                    Thread.sleep(tickMs);
                    continue;
                }
                goalMissingSince = 0;

                // Who has to be there.
                //
                // Normally the character: "walk to the doorway" means put the
                // character at the doorway, and a haul that stops with the load
                // on the threshold has the puller standing inside the cave.
                //
                // But a walk whose whole purpose is to POSITION the load is
                // asking about the load, and judging it by the character stops
                // it a settling-distance short every time — the puller arrives,
                // the cart is still trailing behind, and the caller who asked
                // for a cart in a particular spot gets one somewhere near it.
                // The haul planner aims the load at the goal and the progress
                // check measures the load; this was the one place that did not.
                Coord2d subject = pos;
                double tol = arriveTolTiles * TILE;
                if (arriveWithLoad && profile.cart != null) {
                    Gob ld = gui.ui.sess.glob.oc.getgob(profile.cart.gobId);
                    if (ld != null && ld.rc != null) subject = ld.rc;
                    // Only as a floor against nonsense, not as the tolerance.
                    //
                    // This used to be the settling distance, on the reasoning
                    // that a load cannot be parked closer than it settles. That
                    // was true while the last leg walked the puller ONTO the
                    // mark; it stopped being true once the puller walks past it
                    // by exactly that distance, which puts the load on the mark
                    // itself. Leaving the old floor in place means arriving two
                    // tiles out and calling it done — which looks, fairly, like
                    // no attempt at all.
                    //
                    // The puller walks to the spot and the load stops a settling
                    // distance behind them — that is the mechanic, not a failure
                    // of aim. Demanding the load land within half a tile of a
                    // point therefore asks for something that cannot happen: the
                    // character stands exactly on the spot, reports nought tiles
                    // to go, and waits for a cart that is already as close as a
                    // cart gets.
                    //
                    // So the tolerance is at least the settling distance. Where
                    // the load ends up is then a fact to plan around rather than
                    // a target to insist on.
                    tol = Math.max(tol, TILE * 0.75);
                }
                if (subject.dist(dest) <= tol) {
                    if (confirmArrival(pos, dest)) {
                        stop();
                        status("Arrived.");
                        return Result.ARRIVED;
                    }
                    stop();                       // hold still while it loads
                    Thread.sleep(tickMs);
                    continue;
                }
                arrivedSince = 0;

                Result step = tick(pos, dest);
                if (step != null) return step;
                Thread.sleep(tickMs);
            }
        } finally {
            stop();
            MoveDebug.clear();
        }
    }

    /**
     * Is this really an arrival, or does it only look like one?
     *
     * Two ways a walk ends early and wrongly, both of them a matter of reading
     * the world before it is there. Stepping onto a new level, the character has
     * a position some time before the ground around it does, and a goal resolved
     * against grids that haven't arrived can land anywhere — briefly, right on
     * top of us. And a goal anchored to an unloaded grid moves as that grid
     * loads, so a single sample inside the tolerance proves nothing.
     *
     * Requiring loaded ground under both ends, and requiring the reading to hold
     * for a moment, costs a fraction of a second and makes the answer mean what
     * it says.
     */
    private boolean confirmArrival(Coord2d pos, Coord2d dest) {
        MCache mc = (gui.map == null || gui.map.glob == null) ? null : gui.map.glob.map;
        if (mc == null || !loaded(mc, pos) || !loaded(mc, dest)) {
            arrivedSince = 0;
            status("Waiting for the ground to load...");
            return false;
        }
        long now = System.currentTimeMillis();
        if (arrivedSince == 0) {
            arrivedSince = now;
            return false;
        }
        return now - arrivedSince >= arriveConfirmMs;
    }

    private static boolean loaded(MCache mc, Coord2d w) {
        try {
            mc.gettile(w.floor(MCache.tilesz));
            return true;
        } catch (RuntimeException e) {      // includes Loading
            return false;
        }
    }

    /** Close enough to pick a dropped load back up. */
    public double liftReachTiles = 1.5;
    /** Give up on a load left further behind than this. */
    public double fetchRangeTiles = 40;
    /** Don't spam the carry action while the server thinks about it. */
    public long liftRetryMs = 1_200;
    /** How long to keep trying to take hold of a dropped load. */
    public long liftGiveUpMs = 12_000;

    /** How long a load may be absent from the gob list before it counts as
     *  gone rather than merely unloaded. Comfortably longer than a portal. */
    public long cartMissingGraceMs = 8_000;

    private boolean wasTowing = false;
    private boolean towHolding = false;

    /** Is the character carrying something on their shoulder? */
    private boolean handsFull() {
        try {
            Gob me = (gui.map == null) ? null : gui.map.player();
            return me != null && me.getPoses().contains("banzai");
        } catch (RuntimeException e) {
            return false;
        }
    }
    /** The load is gone and cannot be fetched from here. */
    private boolean towGone = false;
    /** Attempts made to shove clear of our own load on this walk. */
    private int pushes = 0;
    private static final int MAX_PUSHES = 4;
    /** Near enough that walking there needs no plan. */
    private static final double ARRIVED_ENOUGH = 1.5 * TILE;
    private long lostCart = 0;
    private long lastLiftAt = 0;
    private long missingSince = 0;
    private long liftingSince = 0;

    /**
     * Where to go to get a dropped load back, or null if there is nothing to
     * fetch.
     *
     * Losing the cart is not an error state to recover from with special
     * machinery — it is just a different place to walk to. Returning a goal
     * rather than taking over the loop means the fetch gets the same obstacle
     * avoidance, the same hazard handling and the same stuck detection as any
     * other walk, for free.
     */
    /**
     * Forget everything about the load, without concluding it was lost.
     *
     * Crossing a level re-sends every gob with a new id, so the cart that comes
     * out the far side is a different object as far as the client is concerned.
     * Left alone, the latch points at an id that no longer exists and the
     * recovery logic reads that as the cart having been left behind — sending
     * us back for something that is standing right beside us under a new name.
     * The attachment is intact; only our handle on it is stale.
     */
    public void forgetTow() {
        Cart.forget();
        wasTowing = false;
        towHolding = false;
        lostCart = 0;
    }

    private Coord2d towRecovery(Coord2d pos) {
        towHolding = false;
        // Not while we are carrying something.
        //
        // Fetching a load means walking to it and taking hold of it, and a pair
        // of hands already holding a log cannot take hold of anything. So the
        // whole errand is futile before it starts — and it is worse than futile,
        // because it abandons what we were doing to go and stand next to a cart
        // clicking at it. Asked to put a log down in the delivery area, the
        // character instead walks off to the cart and tries to pick that up,
        // which is exactly as sensible as it sounds.
        if (handsFull()) { wasTowing = false; lostCart = 0; return null; }
        if (profile.cart != null) {
            // Towing (again). Anything we were chasing is now in hand.
            wasTowing = true;
            lostCart = 0;
            liftingSince = 0;
            return null;
        }
        if (wasTowing && lostCart == 0) {
            Long last = Cart.lastTowed();
            lostCart = (last == null) ? 0 : last;
            // Only once we know what we are going back for.
            //
            // Cleared regardless, a single tick that could not name the load —
            // the object cache still filling after a doorway, say — ends the
            // matter for good: the flag is down, the loss is never raised again,
            // and the walk carries on to the objective without the cart it was
            // sent to move, quite silently.
            if (lostCart != 0) wasTowing = false;
            // NOT blamed on the place it was being dragged to. A load coming
            // off the rope usually means the pull was carried out badly, not
            // that the route was impossible — and a gateway the cart genuinely
            // fits through, struck off after one clumsy attempt, is a route
            // permanently lost for a fault that was never the route's.
            if (lostCart != 0) status("Lost the cart — going back for it");
        }
        if (lostCart == 0) return null;

        Gob load = gui.ui.sess.glob.oc.getgob(lostCart);
        if (load == null) {
            // Not loaded right now. Around a level change that is true of
            // everything for a second or two, and the cart is coming back under
            // this same id — so wait before concluding it is gone.
            if (missingSince == 0) missingSince = System.currentTimeMillis();
            if (System.currentTimeMillis() - missingSince < cartMissingGraceMs) {
                stop();
                towHolding = true;
                return null;
            }
            // Gone, and going on without it is not an option.
            //
            // A haul is a job with a subject. Delivering the character to the
            // objective having left the load behind a doorway is not a partial
            // success, it is the walk having quietly changed what it was for —
            // and it reports as an ordinary arrival, so nothing upstairs ever
            // learns the cart is two levels back.
            status("The cart isn't here — it didn't come through with us");
            missingSince = 0;
            lostCart = 0;
            towGone = true;
            Cart.forget();
            return null;
        }
        missingSince = 0;
        if (load.rc.dist(pos) > fetchRangeTiles * TILE) {
            // So far back that fetching it is its own journey; say so rather
            // than walking off the edge of the plan.
            status("The cart is too far back to fetch on the way");
            lostCart = 0;
            towGone = true;
            Cart.forget();
            return null;
        }
        if (load.rc.dist(pos) <= liftReachTiles * TILE) {
            long now = System.currentTimeMillis();
            if (liftingSince == 0) liftingSince = now;
            // Trying is not the same as waiting forever.
            //
            // Standing next to a cart clicking it, indefinitely, is the worst of
            // both: the haul is not happening and neither is anything else, and
            // from outside it is indistinguishable from a hang. If it has not
            // taken in this long it is not going to for a reason clicking again
            // will not discover, so let go and let the walk carry on or fail
            // honestly.
            if (now - liftingSince > liftGiveUpMs) {
                status("Could not pick the " + "cart" + " back up");
                liftingSince = 0;
                lostCart = 0;
                Cart.forget();
                return null;
            }
            if (now - lastLiftAt > liftRetryMs) {
                lastLiftAt = now;
                status("Picking the cart back up");
                Cart.lift(gui, load);
            }
            // Stand still and let it take.
            //
            // This used to alternate lifting with a step away, to find out
            // whether the lift had worked — because attachment could only be
            // read from the load moving. It can be read from the load's own
            // state now, so the step is not a test any more, it is just walking
            // off before the lift has landed and walking back again: pick it
            // up, wander away, come back, pick it up.
            stop();
            towHolding = true;
            return null;
        }
        return load.rc;
    }

    /** Backstop refresh for a haul route that is still valid but stale. Long on
     *  purpose: a valid plan followed steadily beats a better plan re-chosen
     *  every few hundred milliseconds, because the character can only follow one
     *  of them at a time. Invalidity replans immediately regardless. */
    public long cartReplanMs = 4_000;
    /** Drifted this far off the planned route and it is no longer ours. */
    private static final double CART_OFFPLAN_TILES = 2.0;
    /** A waypoint nearer than this has been reached. */
    /**
     * How near a route corner counts as the load having got there.
     *
     * Generous, because these are via-points and not destinations. A corner
     * exists to say which side of an obstacle to pass; arriving half a tile wide
     * of one has answered that question completely. Holding the load to a tight
     * tolerance on a point that was never the objective leaves it grinding at a
     * corner it has already rounded.
     */
    private static final double CART_REACHED_TILES = 1.0;
    /** Close enough to a pull mark to count as standing on it. */
    private static final double NUDGE_TILES = 0.6;
    /** Bearing error not worth walking to correct. Generous, because the load
     *  is aimed by where the puller stands and a few degrees of it changes
     *  nothing that the next move will not fix anyway. */
    private static final double ALIGN_TOL = Math.toRadians(25);
    /** How far the haul goal must move before it counts as a different goal. */
    private static final double CART_GOAL_SLACK = 6.0;

    private Coord2d cartAim = null;
    private boolean wasTowingLog = false;
    private long haulLoggedAt = 0;
    private long failLoggedAt = 0;
    private long noPlanLoggedAt = 0;
    private boolean lastRanOut = false;
    /** Goal and load position of a search that ran to exhaustion and found
     *  nothing. Held so the same question is not asked again from the same
     *  place, and dropped the moment either moves. */
    private Coord2d settledNoFor = null, settledNoFrom = null;
    /** How long to sit on a settled "no" before handing it upstairs. Short:
     *  the searching has already been done. */
    public long settledGiveUpMs = 1_200;
    /** How long to keep hoping when every search is running out of time rather
     *  than finishing. Long, because a timeout says nothing about the world —
     *  but finite, because standing still says nothing to anybody. */
    public long noAnswerGiveUpMs = 30_000;
    /** Whether the current haul goal is one already searched and refused. */
    private boolean settledNo = false;

    private long cartAt = 0;
    private Coord2d cartPathFor = null;
    /** Polygons the last haul route was searched against. Reported in the
     *  status because "no way through" and "nothing was in the way because
     *  nothing was collected" look identical from outside. */
    private int cartObstacles = 0;
    /** Geometry the current haul route was searched against, kept so each step
     *  can be re-checked against it without re-collecting every tick. */
    /** One report per walk, on the first haul route planned. */
    private boolean cartLogged = false;

    /**
     * Where to click, when the thing being moved is the load rather than us.
     *
     * The route belongs to the CART. It is the body that has to fit — the
     * character is three units across and can go very nearly anywhere, so
     * planning their route and then working out where the cart ends up asks the
     * question in the order that makes it hard, and answers it about the body
     * that was never in doubt. Worse, it is unstable: the load's pose is a
     * consequence of the whole run behind it, so a small change in a player
     * waypoint swings the cart somewhere quite different, the check rejects it,
     * a new player route appears, and the two take turns invalidating each other
     * for as long as you care to watch.
     *
     * Planned the other way round it is neither hard nor unstable. A hauled load
     * points along its direction of travel, so a route for the cart is a
     * polyline it can sweep down, and the character's job is simply to be at the
     * far end of the rope: a leash's worth of the route ahead of where the cart
     * is now. The plan is fixed, and the pull point slides smoothly along it as
     * the cart makes progress.
     *
     * @return where to click, or null if there is no route the load can take
     */
    private Coord2d towWaypoint(Nav nav, Coord2d pos, Coord2d aim0, Coord2d local,
                                List<Gob> gobs) {
        Cart cart = profile.cart;
        Gob load = gui.ui.sess.glob.oc.getgob(cart.gobId);
        if (load == null) return null;
        Coord2d cartNow = load.rc;

        // Standing inside the load is a state, and the only move out of it is
        // out.
        //
        // It happens coming through a doorway: both of you are put down on the
        // far side and the game is content to leave the puller within the cart's
        // own outline, having not walked into it. Nothing else is content with
        // it. Every plan routes the character round the load because the load is
        // solid, and a route round a shape you are standing in the middle of
        // begins by crossing its edge — so the click is refused, nothing moves,
        // the stand spot is tried further round, refused again, and the pair
        // stand there trading a step-north-one-tile click back and forth for as
        // long as anyone watches.
        //
        // Planning cannot help, and should not be asked: a search rooted at a
        // puller inside the load is answering about a position that is not a
        // legal one to plan from. Step clear first, and plan from where that
        // leaves us.
        if (insideLoad(cart, load, pos)) {
            Coord2d away = pos.sub(cartNow);
            // Dead centre: no direction is "out", so take the one across the
            // load's own axis, which is its narrowest way to the air.
            if (away.abs() < 1e-6) away = Coord2d.sc(load.a + (Math.PI / 2), 1);
            Coord2d outward = cartNow.add(away.mul(cart.standOff() / away.abs()));
            long t = System.currentTimeMillis();
            if (t - insideLoggedAt > 2000) {
                insideLoggedAt = t;
                status("Standing inside the cart — stepping clear");
            }
            // Inside the leash, so the load stays put while we walk out of it,
            // and outside the outline, so we are actually clear when we get
            // there. That is what standOff is: just outside the cart, near
            // enough not to disturb it.
            return outward;
        }

        // The destination, held still. Only when it is beyond planning range is
        // a stand-in used, on the straight line towards it, left alone until the
        // load has eaten most of the distance to it.
        Coord2d aim;
        boolean horizon;
        double range = cartPlanRange * 0.8;
        if (cartNow.dist(aim0) <= range) {
            aim = aim0;
            cartAim = null;
            horizon = false;
        } else {
            horizon = true;
            if (cartAim == null || cartNow.dist(cartAim) < range * 0.4
                || cartAim.dist(aim0) > cartNow.dist(aim0)) {
                // Towards the way there, not towards the destination.
                //
                // A stand-in on the straight line is a point chosen with no
                // reference to what is between here and it, so when a wall is in
                // the way the stand-in is behind the wall — and driving the load
                // at it means driving the load into the corner nearest the wall,
                // which is a thing that reads on screen as walking into a corner
                // for no reason. It is worse than useless afterwards: from the
                // corner nothing is reachable, the haul reports no route, and a
                // ladder that was perfectly fine is written off.
                //
                // The walker already worked out which way one actually goes —
                // that is what the local goal IS, a point on the route round
                // whatever is in the way. Its own route is drawn for a body with
                // no width, so it is no use as a PATH for a load; as a bearing
                // it is exactly right, and how to travel it at the load's true
                // width is the haul planner's business anyway.
                Coord2d toward = (local != null) ? local : aim0;
                Coord2d away = toward.sub(cartNow);
                if (away.abs() < 1e-6) { away = aim0.sub(cartNow); }
                cartAim = (away.abs() <= range)
                    ? toward
                    : cartNow.add(away.mul(range / away.abs()));
            }
            aim = cartAim;
        }

        long now = System.currentTimeMillis();
        // The field is a snapshot taken around one spot on one level. Walk far
        // enough from where it was taken and the far end of the route is off the
        // edge of it -- where nothing has been gathered, so everything reads
        // clear. Step through a portal and it is worse than empty: it still
        // holds the last level's walls, at coordinates that mean nothing here,
        // so the line to the cart is pronounced clear and walked straight into.
        //
        // Both are the same fault, that the snapshot no longer describes where
        // we are, and both are caught by asking that rather than by trusting it
        // to age out.
        Long seg = level();
        boolean moved = (fieldAt == null) || (pos.dist(fieldAt) > cartPlanRange * 0.5);
        boolean crossed = (seg != null) && (fieldSeg != null) && !seg.equals(fieldSeg);
        boolean stray = moved || crossed;
        // Nor asking one that has already been answered from here.
        settledNo = settledNoFor != null
            && settledNoFor.dist(aim) < TILE
            && settledNoFrom.dist(cartNow) < TILE;
        boolean settled = settledNo;

        // Not while the world is still arriving.
        //
        // A plan is only as good as the snapshot it was drawn from, and the
        // snapshot right after a doorway or a pickup is a handful of the things
        // that will eventually be there — forty-two obstacles where there turn
        // out to be four hundred. Everything downstream is then perfectly
        // correct about a world that does not exist, which is a route drawn
        // straight through a fence that had not loaded yet.
        //
        // Two rules, and they are different. Do not START a search while the
        // count is still moving, because whatever it produces describes a moment
        // already gone. And REPLACE a plan once the count has moved away from
        // what it was planned against, because the plan is now about somewhere
        // else. Neither is a timer; both are the same question asked of the
        // world itself.
        int near = 0;
        for (Gob g : gobs) {
            if (g.rc == null) continue;
            if (g.rc.dist(pos) <= cartPlanRange) near++;
        }
        boolean arriving = (near != lastNear);
        lastNear = near;
        boolean drifted = (fieldGobs >= 0) && Math.abs(near - fieldGobs) > FIELD_DRIFT;

        // A moving animal makes the field out of date, whatever the plan says.
        //
        // Hazards are baked into the haul field as no-go ground when it is
        // gathered, and it is gathered only when a plan is replaced — which, now
        // that plans are followed to the end, can be many seconds. For a fence
        // that is fine. For a boar it means hauling a cart along a route drawn
        // around where the boar used to be, and noticing only when it is close
        // enough to flee from.
        //
        // Where the dangerous things are is part of what the field describes, so
        // their having moved makes it stale exactly as our own having moved does.
        long beastMark = hazardMark(pos);
        boolean beastsMoved = (hazardsAt != beastMark);
        hazardsAt = beastMark;

        // Never two searches at once. One is already answering this question.
        boolean stale = !solving && !settled && !arriving && (stray
            || drifted
            || moves.isEmpty()
            || cartPathFor == null || cartPathFor.dist(aim) > TILE
            || offPlan(cartNow)
            || stuckOnPlan(now));

        if (stale) {
            List<Obstacles.Poly> polys =
                Obstacles.near(gobs, pos, cartPlanRange, gui.map.plgob, profile.ignore);

            // Animals.
            //
            // A regression, and a bad one: hauling plans against this field, and
            // this field is geometry. Hazards were only ever expressed as a cost
            // gradient inside Nav, which the haul route does not consult — so
            // every carefully avoided beast became invisible the moment a cart
            // was picked up, and the only thing left protecting anyone was the
            // flee trigger, which by design does not fire until you are already
            // close enough to be worried.
            //
            // Put in as plain no-go ground, at the radius that is already
            // refused on foot. Then the load's route and every click along it
            // avoid them for the same reason they avoid a wall, and nothing
            // needs to know an animal is different from a fence.
            for (Hazard hz : Hazards.collect(sources)) {
                Coord2d c = hz.centre();
                if (c == null || c.dist(pos) > cartPlanRange) continue;
                double r = Math.max(hz.hardRadius(), hardTiles * TILE);
                double[] hx = new double[10], hy = new double[10];
                for (int i = 0; i < 10; i++) {
                    double a = i * 2 * Math.PI / 10;
                    hx[i] = c.x + (Math.cos(a) * r);
                    hy[i] = c.y + (Math.sin(a) * r);
                }
                polys.add(Obstacles.poly(hx, hy));
            }
            // Cave mouths sit in cliff faces, so the ridge around one has to
            // stay open or the only way in reads as sealed -- see Obstacles.
            List<Coord2d> mouths = new ArrayList<>();
            for (Gob g : haven.Utils.getAllGobs(gui)) {
                try {
                    haven.Resource res = g.getres();
                    if (res != null && haven.automated.world.Portals.isPortalRes(res.name))
                        mouths.add(g.rc);
                } catch (RuntimeException e) {      // includes Loading
                }
            }
            Obstacles.Field obs = Obstacles.index(polys)
                .terrain(gui.map.glob.map, false, !profile.cliffs)
                .openAt(mouths, MOUTH_CARVE_TILES * TILE);
            haulObs = obs;
            fieldGobs = near;
            fieldAt = pos;
            fieldSeg = seg;
            cartObstacles = obs.size();
            MoveDebug.obstacles(obs.polys());

            // Search on a worker, and keep hauling meanwhile.
            //
            // A search takes a few seconds in cluttered ground, and it was run
            // right here, on the thread that issues the clicks — so the
            // character stood perfectly still for every one of them. The log
            // shows it plainly: gaps of three, five seconds, each followed by
            // "replanned=true". Time spent standing still is time a bot is not
            // working, and it was being spent to answer a question whose old
            // answer was still perfectly good.
            //
            // A stale plan is not a wrong plan; it is one that might be
            // improved. So the improvement is computed alongside, and adopted
            // when it is ready. The character never waits for it.
            final Obstacles.Field field = obs;
            final Cart c0 = cart;
            final Coord2d p0 = pos, l0 = cartNow, g0 = aim;
            final boolean h0 = horizon;
            final double a0 = load.a;
            cartPathFor = aim;
            planFrom = cartNow;
            planLine = null;
            cartAt = now;
            solving = true;
            final int gen = solveGen;
            Thread worker = new Thread(() -> {
                CartSolve r = CartSolve.solve(field, c0, l0, a0, p0, g0, h0);
                synchronized (Steersman.this) {
                    if (gen == solveGen) solved = r;
                }
                solving = false;
            }, "cart-solve");
            worker.setDaemon(true);
            solveThread = worker;
            worker.start();
        }

        // Adopt a finished search, whenever it happens to finish.
        CartSolve sol;
        synchronized (this) { sol = solved; solved = null; }
        if (sol != null) {
            moves = new ArrayList<>(sol.moves);
            // The route as a line in the world, kept whole. What is consumed is
            // the list of things left to do; what says whether we are still on
            // the route is where the route runs, and that does not shorten as we
            // drive along it.
            planLine = new ArrayList<>();
            planLine.add(planFrom);
            for (CartSolve.Move m : sol.moves) planLine.add(m.cart);
            planReached = sol.reached;
            haulDone = sol.reached && sol.moves.isEmpty();
            planMovedAt = now;
            planLeft = sol.moves.size();
            lastRanOut = sol.ranOut;
            // A search that ran to exhaustion has answered the question.
            //
            // Re-asking it costs another two and a half seconds and cannot
            // return anything else: the same load, in the same place, wanting
            // the same spot, against the same walls. Four of those in a row is
            // most of the time spent going nowhere, and none of it buys a
            // different answer. Remember the "no", and forget it the moment
            // anything it depended on moves.
            // Out of time is not the same as out of room — unless the frontier
            // never went anywhere, and then it is.
            //
            // The clock says nothing about the world, which is why a timeout was
            // given a long rope. But a search that spent its whole budget and
            // could not find the load three tiles of ground in any direction is
            // not a search that needed longer. It is a load in a pen, and every
            // re-run of it is the same two and a half seconds spent deriving the
            // same nothing — byte for byte the same counters, five times over,
            // while the character stands still.
            //
            // Which is exactly why walking up to the wall and asking again
            // answers instantly: from close by the pen is the whole search, it
            // exhausts, and exhausting is already understood. The same fact was
            // available from further off; only the reason for stopping differed.
            boolean noGround = (cartNow.dist(aim) - sol.closest) < CartSolve.PROGRESS;
            if (!sol.reached && sol.moves.isEmpty() && (!sol.ranOut || noGround)) {
                settledNoFor = aim;
                settledNoFrom = cartNow;
            } else {
                settledNoFor = null;
            }

            if (!sol.reached && now - failLoggedAt > 3000) {
                failLoggedAt = now;
                gui.msg(MoveDebug.stamp() + String.format(
                    "cart-solve %s: %d obstacles | %d/%d nodes in %d sample(s), %d runs | load would not "
                    + "fit %d | nowhere to stand %d | no way round the load %d | "
                    + "nowhere to finish %d | pull line blocked %d | closest %.1ft"
                    + " || ms: nodes %d fit %d stand %d round %d sweep %d finish %d",
                    sol.moves.isEmpty() ? (sol.ranOut ? "RAN OUT OF TIME" : "FAILED")
                                        : "PARTIAL — driving it anyway",
                    haulObs.size(), sol.expanded, sol.nodes, sol.rounds, sol.tried, sol.blockedLoad,
                    sol.noStand, sol.noWayRound, sol.noFinish, sol.noPullLine,
                    sol.closest / TILE,
                    sol.msNodes, sol.msFit, sol.msStand, sol.msRound, sol.msSweep,
                    sol.msFinish),
                    java.awt.Color.ORANGE);
            }
            if (!cartLogged) {
                cartLogged = true;
                gui.msg(MoveDebug.stamp() + String.format(
                    "cart-solve: %d obstacles | leash %.1f | settle %.1f | half-width %.1f "
                    + "| %d moves reached=%s (%d expanded)",
                    haulObs.size(), cart.leash, cart.settle, cart.halfWidth(),
                    sol.moves.size(), sol.reached, sol.expanded), java.awt.Color.WHITE);
            }
        }
        // Retire a move once the load has arrived where that move was to put it.
        //
        // Including the last one. Keeping a final move alive for ever was a way
        // of guaranteeing something to point at, and it guaranteed a plan that
        // could never finish: the load settles a foot short of the mark, the
        // puller is already standing on the pulling spot with nothing left to
        // walk to, and the two of them hold that pose until something else
        // intervenes. What used to intervene was a four-second replan on a
        // timer, so removing the timer left the pose permanent — one move left,
        // nobody moving, no clicks issued at all.
        //
        // A spent plan is not an awkward state to be avoided. It is the ordinary
        // end of every plan, it means "ask again from here", and everything
        // below already knows how to handle having none.
        while (!moves.isEmpty()
               && moves.get(0).cart.dist(cartNow) < CART_REACHED_TILES * TILE)
            moves.remove(0);
        // Arrived is a fact about the plan that has just been finished, so it is
        // decided here rather than when the plan was adopted — at which point
        // there were moves left and the answer was always no.
        haulDone = planReached && moves.isEmpty();

        // Nothing to follow, and it matters a great deal whether that is because
        // the world was searched and found wanting, or because nothing has been
        // searched yet. They were reported identically, so a walk that gave up
        // before its first search looked exactly like one that had exhausted the
        // level.
        if (moves.isEmpty() && now - noPlanLoggedAt > 2000) {
            noPlanLoggedAt = now;
            gui.msg(MoveDebug.stamp() + String.format(
                "haul: no plan to follow — %s",
                solving ? "a search is running"
                        : (stale ? "one has just been started" : "none was needed")),
                java.awt.Color.ORANGE);
        }
        if (moves.isEmpty()) {
            // Nothing left to drag is not the same as nowhere to drag it.
            //
            // A solve that reports reached with an empty plan means the load is
            // already where it needs to be -- which is the ordinary result once
            // the destination is close, a doorway a couple of tiles away being
            // the obvious case. Treating that as no route turns the last two
            // steps of a successful haul into "no way through for the cart",
            // and the caller quite reasonably concludes the level is a dead end
            // and gives up on a door it is standing next to.
            //
            // The load is done; the character still has to walk the rest, so
            // hand back the destination, checked against the load like any
            // other step.
            // The load is done; the character walks the rest themselves, and
            // the walker routes them there with the load solid like anything
            // else. No guard needed, and none wanted: a guard here could only
            // report failure, and failure here means "arrived but blocked",
            // which is not a thing.
            if (haulDone) {
                // Walk PAST the goal, by exactly the distance the load trails.
                //
                // This is where a cart fails to arrive where it was sent, and it
                // is arithmetic rather than routing. The haul planner aims the
                // LOAD at the goal and stops when it is near enough; the last
                // leg is then the character walking the remainder themselves —
                // and walking to the goal puts the CHARACTER on it, with the
                // load stopped a settling distance behind. Every call that asks
                // for a cart in a particular place gets one a settle short of
                // it, every time, and no amount of re-asking moves it: the
                // character is already standing exactly where it was told.
                //
                // The load ends up where the puller finishes, less the settle.
                // So finish that much further on and the load lands on the mark.
                if (arriveWithLoad) {
                    Gob ld = gui.ui.sess.glob.oc.getgob(cart.gobId);
                    if (ld != null && ld.rc != null) {
                        Coord2d d = aim.sub(ld.rc);
                        if (d.abs() > 1e-6)
                            return aim.add(d.mul(cart.settle / d.abs()));
                    }
                }
                return aim;
            }
            return null;
        }

        CartSolve.Move m = moves.get(0);

        // Round the load, stand, pull — and once the pull has begun, it has
        // begun.
        //
        // This used to be worked out afresh each tick from whichever of the two
        // marks was nearer, on the reasoning that a remembered phase can fall
        // out of step with the world. It cannot survive contact with a walk: the
        // puller starts ON the standing mark and walks away from it towards the
        // pulling one, so for the whole first half of every pull they are still
        // nearer the mark they just left. Nearest-wins therefore sends them
        // back to it, they arrive, it sends them out again, and the load creeps
        // forward a couple of feet per cycle while the character paces.
        //
        // Which phase we are in is real state — it is a fact about what has
        // already been done — and it belongs in a variable, cleared when the
        // move it refers to is replaced.
        if (m != pulling) { pulling = null; }
        if (pulling == null && pos.dist(m.stand) < NUDGE_TILES * TILE) pulling = m;

        // Already in a position to pull? Then the standing is done.
        //
        // The mark is a fixed distance out from the load, and the puller is
        // usually further out than that — they end every pull a settling
        // distance behind wherever they stopped. Sending them to the mark then
        // means walking BACK towards the load to stand nearer it, for no reason
        // at all: any spot on the right side and inside the leash pulls exactly
        // as well. That walk back is the reversal in the log — forwards at 135°,
        // then two tiles at 315°, then forwards again.
        //
        // What matters is the bearing they are at, because that is the direction
        // the load will go. Nothing else about where they stand does.
        if (pulling == null) {
            Coord2d want = m.cart.sub(cartNow);
            Coord2d rel = pos.sub(cartNow);
            // Bearing decides it, and bearing alone.
            //
            // This used to also insist the puller was within the leash, on the
            // reasoning that further out means the load is already moving. It
            // does — and that is a reason to KEEP pulling, not to stop. The
            // measured leash sits right on the separation held while hauling
            // (2.2 against 2.2 in the log), so the test failed every other tick
            // through the middle of a perfectly good pull and sent the character
            // back towards the load to stand nearer it. Every remaining reversal
            // was one of those, and each one is logged an inch outside the
            // figure: 2.3, 2.5, 2.5.
            if (want.abs() > 1e-6 && rel.abs() > 1e-6) {
                double off = Math.atan2(rel.y, rel.x) - Math.atan2(want.y, want.x);
                if (Math.abs(Math.atan2(Math.sin(off), Math.cos(off))) <= ALIGN_TOL)
                    pulling = m;
            }
        }

        // The way round, once, and then never again for this move.
        //
        // This used to pick between the way round and the standing mark by
        // whichever was nearer, which fails the same way choosing between
        // standing and pulling did: the character walks away from the point
        // they just reached, so for a while it is still the nearest, and they
        // are sent back to it. Two marks on opposite sides of the load produce
        // exactly what the log shows — north, south, north, south, at a bearing
        // that flips by 180° while the load sits still.
        //
        // Reaching it is a fact about what has been done, so it is remembered.
        if (m != rounded && m.via != null && pos.dist(m.via) < NUDGE_TILES * TILE)
            rounded = m;

        Coord2d target;
        if (pulling == m) {
            target = m.pull;
        } else if (m.via != null && rounded != m) {
            target = m.via;                     // still on the wrong side of it
        } else {
            // Stand somewhere else on the same bearing, if this spot is refused.
            //
            // What the load cares about is the DIRECTION it is pulled from; how
            // far out along that line the puller stands is free, anywhere inside
            // the leash. So a standing mark the server will not walk to is not a
            // reason to abandon the move — it is a reason to pick a different
            // point on the same ray. Re-solving instead, as this did, produces
            // the identical plan from the identical world, aims at the identical
            // refused spot, and does so for as long as anyone watches.
            target = standAt(m, cartNow, cart, standTry);
        }
        boolean set = (pulling == m);
        if (m != standFor) { standFor = m; standTry = 0; }

        // Whatever the settling distance is really worth, the load owes the rest
        // of it; add that to where the puller stands rather than trusting the
        // figure.
        if (set && pos.dist(m.pull) < NUDGE_TILES * TILE) {
            Coord2d d = m.cart.sub(cartNow);
            double owed = d.abs();
            // Checked, like everything else. An extension past the planned pull
            // is ground nobody has looked at.
            if (owed > CART_REACHED_TILES * TILE) {
                Coord2d more = m.pull.add(d);
                if (haulObs.ptClear(more, MoveProfile.FOOT_RADIUS)
                    && haulObs.segClear(pos, more, MoveProfile.FOOT_RADIUS))
                    target = more;
            }
        }

        // Last of all, and it must be last: everything above chooses WHERE to
        // go, and this is the only thing that says how to set off. Run before
        // the nudge, as it was, the nudge puts the target straight back through
        // the load again.
        // Not through the load, whatever the plan said.
        //
        // The plan's way round was worked out from where the load was when it
        // was drawn up. The load has since been dragged, so the line from where
        // the puller stands NOW to where they are going may cross it even though
        // the planned one did not. It is one polygon and it is the only obstacle
        // missing from the field everything else was planned against, so it gets
        // asked about every tick rather than once.
        // No way to set off towards it from here: say so rather than setting
        // off anyway. The caller already knows what to do with no answer, and
        // the next solve starts from a position we can actually leave.
        // No local guard here any more. Where to go is this layer's answer;
        // how to get there is the walker's, and it has the load in its world.
        // The guard that used to sit here returned null when it could not find
        // a clear line, and null meant "no route for the load" — so a blocked
        // first step condemned the whole haul.

        List<Coord2d> shown = new ArrayList<>();
        List<Coord2d> route = new ArrayList<>();
        for (CartSolve.Move mv : moves) { shown.add(mv.pull); route.add(mv.cart); }
        MoveDebug.route(route);
        MoveDebug.walked(shown);
        MoveDebug.step(target, m.cart);

        if (now - haulLoggedAt > 1000) {
            haulLoggedAt = now;
            gui.msg(MoveDebug.stamp() + String.format(
                "haul: %s | %d moves left | replanned=%s | me->target %.1ft "
                + "| me->cart %.1ft | cart->move %.1ft",
                set ? "PULL" : "STAND", moves.size(), stale,
                pos.dist(target) / TILE, pos.dist(cartNow) / TILE,
                cartNow.dist(m.cart) / TILE), java.awt.Color.WHITE);
        }
        return target;
    }



    /** The geometry the current haul was solved against, kept so the follower
     *  can ask the same questions of it that the planner did. */
    private Obstacles.Field haulObs = Obstacles.index(new ArrayList<>());
    /** The last solve reached the goal with nothing left for the load to do. */
    private boolean haulDone = false;
    /** Where and on which level {@link #haulObs} was gathered. */
    private Coord2d fieldAt = null;
    private Long fieldSeg = null;

    /** The level we are on, so a snapshot from another one can be spotted. */
    private Long level() {
        try {
            return gui.ui.sess.glob.map.getgridt(
                gui.map.player().rc.floor(MCache.tilesz)).id;
        } catch (RuntimeException e) {      // includes Loading
            return null;
        }
    }

    /** The solved haul: stand-then-pull pairs, load positions attached. */
    private List<CartSolve.Move> moves = new ArrayList<>();
    /**
     * The search, and its answer, handed between threads.
     *
     * Deliberately minimal: a flag saying one is running, and a slot for the
     * result. The worker touches nothing else — it is handed a finished obstacle
     * field and four numbers and returns a plan. Nothing it reads can change
     * underneath it, so there is nothing to lock beyond the handover itself.
     */
    private volatile boolean solving = false;
    /** Bumped when an answer stops being wanted, so a late one is dropped
     *  rather than acted on. */
    private volatile int solveGen = 0;
    private CartSolve solved = null;
    private Thread solveThread = null;

    /** Where the load was when this solution was worked out. */
    private Coord2d planFrom = null;
    private List<Coord2d> planLine = null;
    private long insideLoggedAt = 0;
    /** Gobs within planning range last tick, and when the field was gathered.
     *  The world filling in is a fact about the world, and the only honest way
     *  to notice it is to watch it. */
    private int lastNear = -1, fieldGobs = -1;
    /** How much the neighbourhood may change before a plan drawn against the
     *  old one stops describing where we are. */
    private static final int FIELD_DRIFT = 8;

    /**
     * Where the walk starts, when where we stand is not somewhere it can.
     *
     * The character can be standing on ground the grid calls blocked — wedged
     * between a minehole's footprint and the cart, in a gap narrower than the
     * radius the grid is built for. Every route needs a free cell to leave from,
     * so the nearest one is taken, and "nearest" is measured through walls: with
     * the cart a foot to the west, the nearest free cell is very often the one
     * just past it.
     *
     * The route then begins on the far side of the load and the first click is a
     * straight line at it. The server refuses, nothing moves, the spot is tried
     * further round and refused again — a character pinned against a cart
     * walking into it, when a step to the side would have freed them.
     *
     * A cell only stands in for where we are if we can actually get to it from
     * here, which is a question with an answer: line of sight over the same
     * grid. Nearest of those that pass, and none of them is on the other side of
     * anything.
     */
    private int freeStart(Nav nav, Coord2d pos, int maxRadius) {
        int cx = nav.cx(pos.x), cy = nav.cy(pos.y);
        if (!nav.inside(cx, cy)) return -1;
        int start = nav.idx(cx, cy);
        if (!nav.blocked(start)) return start;

        // Spread out from where we stand, over free ground only.
        //
        // A sight line from here was the first attempt and it cannot work: the
        // reason we need a stand-in at all is that this cell is blocked, so
        // every line out of it starts by crossing a blocked cell and every
        // candidate is refused. Which is a hold with no way out of it, announced
        // once and then held for as long as anyone watches — six moves ready to
        // go, the first mark a tile and a bit away, and no click issued.
        //
        // Where we are standing is passable to us whatever the grid says, since
        // we are demonstrably in it. Nothing else gets that exemption, so the
        // spread crosses no wall and cannot come out the far side of the cart.
        int side = (2 * maxRadius) + 1;
        boolean[] visited = new boolean[side * side];
        int[] queue = new int[side * side];
        int head = 0, tail = 0;
        visited[(maxRadius * side) + maxRadius] = true;
        queue[tail++] = (maxRadius * side) + maxRadius;
        while (head < tail) {
            int q = queue[head++];
            int lx = q % side, ly = q / side;
            for (int k = 0; k < 8; k++) {
                int nx = lx + ((k == 0 || k == 4 || k == 5) ? 1 : (k == 1 || k == 6 || k == 7) ? -1 : 0);
                int ny = ly + ((k == 2 || k == 4 || k == 6) ? 1 : (k == 3 || k == 5 || k == 7) ? -1 : 0);
                if (nx < 0 || ny < 0 || nx >= side || ny >= side) continue;
                int nq = (ny * side) + nx;
                if (visited[nq]) continue;
                visited[nq] = true;
                int gx = cx + (nx - maxRadius), gy = cy + (ny - maxRadius);
                if (!nav.inside(gx, gy)) continue;
                int i = nav.idx(gx, gy);
                if (nav.blocked(i)) continue;   // walls stay walls
                return i;                       // nearest free ground we can reach
            }
        }
        return -1;
    }

    /** Is the puller standing within the load's own outline? */
    private boolean insideLoad(Cart cart, Gob load, Coord2d pos) {
        try {
            for (double[][] poly : cart.outlinePolys(load.rc, load.a))
                if (Obstacles.poly(poly[0], poly[1]).dist(pos.x, pos.y, pos.x, pos.y)
                    <= MoveProfile.FOOT_RADIUS)
                    return true;
        } catch (RuntimeException e) {          // includes Loading
        }
        return false;
    }
    private boolean planReached = false;
    private int planLeft = -1;
    private long planMovedAt = 0;

    /**
     * Has the plan stopped getting anywhere?
     *
     * The timer this replaces fired on every plan alike, so one being followed
     * perfectly well was torn up and re-searched along with one that was going
     * nowhere. What deserves replacing is not an old plan but a stuck one, and
     * the difference is visible: a plan being executed retires a move now and
     * then. One that has not in several seconds has met something the search did
     * not know about — a spot the server will not accept, a load that will not
     * settle where it was predicted to — and no amount of waiting will finish
     * it, because nothing is being attempted.
     */
    private boolean stuckOnPlan(long now) {
        if (moves.isEmpty()) return false;
        if (moves.size() != planLeft) {
            planLeft = moves.size();
            planMovedAt = now;
            return false;
        }
        return (planMovedAt != 0) && (now - planMovedAt > cartReplanMs);
    }

    /**
     * Has the load left the route it was given?
     *
     * Which is a question about the route, not about where the route started.
     * Measured from the starting point, a load doing exactly as it was told is
     * "off plan" the moment it completes its first pull — the pulls are two or
     * three tiles each and the threshold is two — so every plan was torn up and
     * re-searched within a second or so of being made. Each fresh search aimed
     * at a stand-in that had itself moved, came back pointing somewhere else,
     * and the character turned round and followed it: a plan a second, most of
     * them reversals, which is the erratic shuffling and not any confusion about
     * where to go.
     */
    /**
     * A cheap signature of where the dangerous things are.
     *
     * Rounded to whole tiles, so ordinary jitter does not force a replan while a
     * real move does. Only what is near enough to matter is counted.
     */
    private long hazardMark(Coord2d pos) {
        long h = 1;
        try {
            for (Hazard z : Hazards.collect(sources)) {
                Coord2d c = z.centre();
                if (c == null || c.dist(pos) > cartPlanRange + (softTiles * TILE)) continue;
                h = (h * 31) + Math.round(c.x / TILE);
                h = (h * 31) + Math.round(c.y / TILE);
            }
        } catch (RuntimeException e) {
            return hazardsAt;                   // unreadable: not a change
        }
        return h;
    }

    private long hazardsAt = 0;

    private boolean offPlan(Coord2d loadAt) {
        if (planLine == null || planLine.size() < 2) return false;
        double best = Double.MAX_VALUE;
        for (int i = 0; i + 1 < planLine.size(); i++)
            best = Math.min(best, ptSeg(loadAt, planLine.get(i), planLine.get(i + 1)));
        return best > CART_OFFPLAN_TILES * TILE;
    }
    /** Which standing spot on the current move's ray is being tried. */
    private int standTry = 0;
    private CartSolve.Move standFor = null;
    /** Points on the ray before the route itself is doubted. */
    private static final int STAND_TRIES = 4;

    /**
     * A place to stand that pulls the load the way this move wants.
     *
     * Anywhere on the ray from the load through the move's standing mark will
     * do, provided it is inside the leash: the load takes its direction from
     * where the puller IS, and nothing from how far along that line they are.
     * So when a spot cannot be reached, walk the ray rather than give up on it.
     */
    private static Coord2d standAt(CartSolve.Move m, Coord2d cartNow, Cart cart, int nth) {
        if (nth <= 0) return m.stand;
        Coord2d ray = m.stand.sub(cartNow);
        double len = ray.abs();
        if (len < 1e-6) return m.stand;
        ray = ray.mul(1 / len);
        // Outwards first — more room out there, and it is still inside the
        // circle — then inwards, but never inside the load's own body.
        double[] tries = { 1.25, 0.8, 1.45, 0.65 };
        double f = tries[Math.min(nth, tries.length) - 1];
        double want = Math.max(cart.extent() + MoveProfile.FOOT_RADIUS,
                               Math.min(cart.leash, len * f));
        return cartNow.add(ray.mul(want));
    }
    /** The move whose pull is under way, if one is. Identity, so replacing the
     *  plan clears it without anyone having to remember to. */
    private CartSolve.Move pulling = null;
    /** The move whose way-round has been walked. Same trick, same reason. */
    private CartSolve.Move rounded = null;

    /** How near a doorway counts as standing on it. */
    private static final double ON_PORTAL_TILES = 1.5;
    /** How far to move before the doorway behind us becomes solid again. */
    private static final double OFF_PORTAL_TILES = 2.0;

    private Coord2d portalSince = null;
    private java.util.Set<Long> portalFree = java.util.Collections.emptySet();

    /**
     * Doorways to treat as passable because we are standing in one.
     *
     * Coming up a minehole or through a door puts the character on top of the
     * thing they came through, and it is solid. Every free cell within reach is
     * then part of that same obstacle, the planner reports no standable ground,
     * and the walk stops before it starts — beside a hole it could simply have
     * stepped off.
     *
     * The doorway is not really an obstacle to someone already on it. It becomes
     * one again the moment they have moved clear, which is the only point at
     * which walking into it would be a mistake rather than a description of
     * where they already are.
     */
    /**
     * Somewhere to stand that is off the doorway and reachable from it.
     *
     * Scored on getting clear of the thing we are standing in; filtered on the
     * map, which still holds the walls and the cart even though it no longer
     * holds this. Both matter: away from the hole and into a fence is no better
     * than staying put.
     */
    private Coord2d stepOffPortal(Nav nav, Coord2d pos, List<Gob> gobs) {
        // Mine holes only.
        //
        // They are the one doorway you end up standing INSIDE: a hole in open
        // floor, solid to everything except the character who just came up it.
        // A ladder, a door and a cave mouth are all stood AT, and stepping off
        // them buys nothing but a wasted manoeuvre at the start of every
        // transit.
        Coord2d centre = null;
        double near = Double.MAX_VALUE;
        for (Gob g : gobs) {
            if (g.rc == null || !portalFree.contains(g.id)) continue;
            try {
                haven.Resource res = g.getres();
                if (res == null || !haven.automated.world.Portals.isMinehole(res.name))
                    continue;
            } catch (Loading l) {
                continue;
            }
            double d = g.rc.dist(pos);
            if (d < near) { near = d; centre = g.rc; }
        }
        if (centre == null) return null;

        Coord2d best = null;
        double bestScore = -1;
        for (int i = 0; i < 16; i++) {
            Coord2d d = Coord2d.sc(i * 2 * Math.PI / 16, 1);
            for (double r = (ON_PORTAL_TILES + 1) * TILE; r <= (ON_PORTAL_TILES + 3) * TILE;
                 r += TILE) {
                Coord2d c = pos.add(d.mul(r));
                int cell = nav.cellAt(c);
                if (cell < 0 || nav.blocked(cell)) continue;
                if (!nav.losFree(pos, c)) continue;
                double score = c.dist(centre);
                if (score > bestScore) { bestScore = score; best = c; }
            }
        }
        return best;
    }

    private java.util.Set<Long> standingOnPortal(Coord2d pos, List<Gob> gobs) {
        if (portalSince != null && pos.dist(portalSince) > OFF_PORTAL_TILES * TILE) {
            portalSince = null;
            portalFree = java.util.Collections.emptySet();
            return portalFree;
        }
        if (portalSince != null) return portalFree;

        java.util.Set<Long> found = new java.util.HashSet<>();
        for (Gob g : gobs) {
            if (g.rc == null || g.rc.dist(pos) > ON_PORTAL_TILES * TILE) continue;
            try {
                haven.Resource res = g.getres();
                if (res == null || res.name == null) continue;
                if (haven.automated.world.Portals.isPortalRes(res.name)) found.add(g.id);
            } catch (Loading l) {
            }
        }
        portalSince = pos;
        portalFree = found;
        return portalFree;
    }

    /** How far out to gather collision geometry for a haul route. */
    public double cartPlanRange = 40 * MCache.tilesz.x;
    /** Sampling along a run when dragging the load through it, in world units.
     *  Well under the load's own size, so it cannot step over a fence post. */
    private static final double LEG_SAMPLE = 2.0;

    /**
     * Does the load make it along this straight run?
     *
     * Where the load starts the run is what {@code inDir} settles. Down any run
     * longer than the leash the load converges to lying exactly a leash behind,
     * along the run's own direction — so the previous run's direction is the
     * only history that matters, and there is no need to carry a whole path
     * around to know where the cart is. At the very start of a route the real
     * cart position is known outright, which is better still.
     */


    private static double ptSeg(Coord2d p, Coord2d a, Coord2d b) {
        double dx = b.x - a.x, dy = b.y - a.y;
        double len2 = dx * dx + dy * dy;
        double t = (len2 < 1e-12) ? 0 : ((p.x - a.x) * dx + (p.y - a.y) * dy) / len2;
        t = Math.max(0, Math.min(1, t));
        return Math.hypot(p.x - (a.x + t * dx), p.y - (a.y + t * dy));
    }

    /**
     * Can we get there across ground we can currently see?
     *
     * A single rebuild-and-ask, for callers choosing between options before
     * committing to a walk. The answer is deliberately lopsided: false means
     * provably not — the free ground around us is a closed pocket that doesn't
     * contain the target — and true means anything else, including "too far away
     * to say". Only the negative is worth acting on.
     */
    /**
     * The nearest ground one can actually stand on to a target.
     *
     * A pure addition; nothing already here behaves differently for it.
     *
     * Callers routinely hand over a point they have never checked — the middle
     * of a marked rectangle, say, which is very often inside the object the
     * rectangle was marked for. No route to a point inside furniture can exist,
     * so asking for one burns the whole no-route timer and then reports the
     * objective unreachable. This is the same snapping {@link #reachableNow}
     * already does internally before judging; it simply was not available to
     * anything that wanted to walk there.
     *
     * @return standable ground, or the target unchanged if it is already
     *         standable, outside the local window, or nothing better is near.
     */
    public Coord2d standableNear(Coord2d target, int withinCells) {
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null || target == null) return target;
        MCache mc = gui.map.glob.map;
        if (nav == null || nav.radiusTiles != localRadiusTiles)
            nav = new Nav(mc, localRadiusTiles);
        List<Gob> gobs;
        try {
            gobs = Utils.getAllGobs(gui);
        } catch (Loading l) {
            return target;
        }
        syncTunables();
        profile = MoveProfile.detect(gui);
        nav.rebuild(me.rc, gobs, gui.map.plgob, Hazards.collect(sources), penalties,
                    false, profile);
        int start = freeStart(nav, me.rc, 6);
        int cell = nav.cellAt(target);
        if (cell < 0) return target;             // outside the window; leave it be
        if (!nav.blocked(cell)) return target;   // already fine
        int free = (start < 0) ? nav.nearestFree(cell, withinCells)
                               : nav.nearestFreeFrom(start, cell, withinCells);
        if (free < 0) free = nav.nearestFree(cell, withinCells);
        if (free < 0) return target;
        Coord2d at = nav.world(free);
        return (at == null) ? target : at;
    }

    public boolean reachableNow(Coord2d target) {
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null || target == null) return true;
        MCache mc = gui.map.glob.map;
        if (nav == null || nav.radiusTiles != localRadiusTiles)
            nav = new Nav(mc, localRadiusTiles);
        List<Gob> gobs;
        try {
            gobs = Utils.getAllGobs(gui);
        } catch (Loading l) {
            return true;
        }
        syncTunables();
        profile = MoveProfile.detect(gui);
        nav.rebuild(me.rc, gobs, gui.map.plgob, Hazards.collect(sources), penalties,
                    false, profile);
        int start = nav.nearestFree(nav.cellAt(me.rc), 6);
        int goal = nav.cellAt(target);
        if (start < 0 || goal < 0) return true;          // outside the window
        goal = nav.nearestFree(goal, 8);
        if (goal < 0) return true;
        return !nav.sealedBetween(start, goal);
    }

    private void reset() {
        // On while a walk is running. There is no case where seeing the route
        // is unwanted and a case where not seeing it costs an evening.
        MoveDebug.enabled = true;
        MoveDebug.clear();
        arrivedSince = 0;
        sealedSince = 0;
        moves.clear();
        pulling = null;
        rounded = null;
        // How long the LAST walk went without a route is not evidence about this
        // one. Left standing, it is already past its limit the moment a new walk
        // starts, so the very first tick returns UNREACHABLE — every doorway in
        // turn declared impossible in a millisecond, without a step taken or a
        // search consulted. That is the "(UNREACHABLE)" against every entry in
        // the log, five of them inside two seconds.
        noRouteSince = 0;
        // Stop caring about the search in flight — do not kill it.
        //
        // Interrupting looked tidy and was a disaster. A walk is restarted
        // whenever the layer above tries a different doorway, which in a bad
        // moment is half a dozen times in twenty milliseconds; each restart
        // killed the running search, each killed search came back with nothing,
        // and nothing was read as "no route for the load" — so every doorway in
        // turn was declared unreachable without a single state ever being
        // expanded. The log said it plainly: zero states, zero runs, every
        // rejection count zero.
        //
        // A search is about a position, not about a walk. Let it finish; a
        // token decides whether its answer is still wanted.
        solveGen++;
        solveThread = null;
        solving = false;
        synchronized (this) { solved = null; }
        cartAt = 0;
        cartPathFor = null;
        planFrom = null;
        planLine = null;
        lastNear = -1;
        fieldGobs = -1;
        planReached = false;
        planLeft = -1;
        planMovedAt = 0;
        pushes = 0;
        cartAim = null;
        // Whose "no" it was matters. Held across a reset it answers for a
        // destination nobody asked about: the next leg heads somewhere entirely
        // different, matches a stale refusal, and is abandoned in a second flat
        // without a search being run or a step being taken.
        settledNoFor = null;
        settledNoFrom = null;
        settledNo = false;
        cartLogged = false;
        portalSince = null;
        portalFree = java.util.Collections.emptySet();
        penalties.clear();
        lastClick = null;
        lastClickAt = 0;
        deadClicks = 0;
        progressFrom = null;
        progressSince = 0;
        bestDist = Double.MAX_VALUE;
        bestAt = System.currentTimeMillis();
        stalls = 0;
        globalPath = new ArrayList<>();
        globalAt = 0;
        globalGoalTile = null;
        fleeing = false;
        // A leftover ctrl+shift+click route would fight us for the same character.
        if (gui.map != null && gui.map.pf != null) {
            gui.map.pf.terminate = true;
            if (gui.map.pfthread != null) gui.map.pfthread.interrupt();
        }
    }

    // ── One control cycle ────────────────────────────────────────────────────

    /** @return a terminal {@link Result}, or null to keep going. */
    private Result tick(Coord2d pos, Coord2d dest) {
        MCache mc = gui.map.glob.map;
        if (nav == null || nav.radiusTiles != localRadiusTiles)
            nav = new Nav(mc, localRadiusTiles);

        syncTunables();
        List<Hazard> hazards = Hazards.collect(sources);
        MoveDebug.hazards(hazards);
        boolean dry = fleeing && dryFlee;

        List<Gob> gobs;
        try {
            gobs = Utils.getAllGobs(gui);
        } catch (Loading l) {
            return null;
        }
        // Re-detected every tick rather than latched at the start: you can pick
        // up or drop a cart mid-walk, and the footprint has to follow.
        profile = MoveProfile.detect(gui);
        profile = profile.plusIgnore(standingOnPortal(pos, gobs));
        // Anything the caller carries moves with us and is not scenery.
        if (!carried.isEmpty()) profile = profile.plusIgnore(carried);

        // Where the load is, published before any decision is taken. It is an
        // observation, not a conclusion, and it must not stop being reported
        // just because the thing that usually reports it has given up.
        Gob shown = (profile.cart == null) ? null
                    : gui.ui.sess.glob.oc.getgob(profile.cart.gobId);
        MoveDebug.loadNow((shown == null) ? null : shown.rc);

        // Which mode the walker is in, said out loud the moment it changes.
        //
        // Status lines are overwritten faster than they can be read, so a walk
        // that flips between hauling and walking several times a second looks
        // simply erratic — and every explanation for erratic movement that
        // assumes the haul planner is running is then a search in the wrong
        // place. If this flickers, no amount of work on the route matters.
        boolean towing = (profile.cart != null);
        if (towing != wasTowingLog) {
            wasTowingLog = towing;
            gui.msg("haul: mode -> " + (towing ? "TOWING" : "ON FOOT")
                    + (shown == null ? " (load gob missing)" : ""),
                    towing ? java.awt.Color.WHITE : java.awt.Color.ORANGE);
        }

        // A cart that fouls something is simply left where it stuck, and nothing
        // in the protocol announces it: the character walks on and the load is
        // just gone. So it is noticed here, by the profile emptying out while a
        // walk was under way, and dealt with before anything else — carrying on
        // to the objective without the thing we set out to move is never right.
        Coord2d fetch = towRecovery(pos);
        if (towGone) { towGone = false; stop(); return Result.STUCK; }
        if (towHolding) return null;            // standing at it, waiting for the lift
        if (fetch != null) dest = fetch;
        // The load is solid to the character. It is kept out of the field the
        // load's OWN route is planned against, and has no business being out of
        // the character's.
        nav.rebuild(pos, gobs, gui.map.plgob, hazards, penalties, dry,
                    profile.withLoadSolid());

        // Where we plan FROM has to be on our side of the wall too.
        //
        // nearestFree rings outward and takes the first unblocked cell, with no
        // regard for whether it can be reached from where we are standing.
        // Pressed against a cupboard or a wall — exactly where a bot ends up
        // after walking to something to use it — that is frequently the cell on
        // the far side. Every route is then planned from a pocket we are not in,
        // which is why the reachable count comes back tiny and every candidate
        // goal reads as sealed off.
        //
        // freeStart spreads over free ground only, so its answer is always
        // somewhere we could walk from, and it is identical to nearestFree
        // whenever the cell we occupy is not blocked. The cart path has used it
        // for this reason for some time; the on-foot path never got it.
        int start = freeStart(nav, pos, 6);
        if (start < 0) {
            // Boxed in entirely — usually an animal standing on us. Hold; the
            // next rebuild sees it move.
            //
            // Said with the numbers behind it. "Enclosed" on its own has cost
            // several evenings: the character is plainly standing in the open,
            // so it reads as the walker being broken, when every time it has
            // been a radius charged against the wrong thing. The two clearances
            // say which — room from the ground, and room from objects — and the
            // profile says what each is being measured against.
            stop();
            status(String.format(
                "Enclosed — waiting for a way out (%s; room here: %.1f from terrain, "
                + "%.1f from objects)",
                profile, nav.clearanceAt(pos), nav.objectClearanceAt(pos)));
            return null;
        }

        // Before choosing any direction at all: is the objective shut off?
        //
        // Asked here rather than after a route comes back short, because a route
        // that comes back short still points somewhere and the walker will
        // dutifully go there. Walking to the outside of the fence around the
        // thing you want is not progress, and every second spent doing it is a
        // second not spent on the way round through the level above. As soon as
        // it can be proved, it should be acted on.
        // Not while hauling.
        //
        // This asks whether the CHARACTER can walk to the destination across
        // ground that now, correctly, has their own cart standing in it. Neither
        // half of that is the question a haul turns on. The character routinely
        // cannot walk straight there — the load is in the way, or the route is
        // the load's and theirs is whatever serves it — and the load's own
        // reachability is settled by the solver, which reports it properly. Left
        // in, it declares a perfectly good haul walled off from a body that was
        // never going to walk that way.
        if (!fleeing && profile.cart == null && nav.cellAt(dest) >= 0) {
            int goalCell0 = nav.nearestFree(nav.cellAt(dest), 8);
            if (goalCell0 >= 0 && nav.sealedBetween(start, goalCell0)) {
                if (sealedSince == 0) sealedSince = System.currentTimeMillis();
                stop();
                status("The objective is walled off from here");
                if (System.currentTimeMillis() - sealedSince >= sealedConfirmMs)
                    return Result.UNREACHABLE;
                return null;
            }
            sealedSince = 0;
        }

        // Objective selection. Fleeing is the same search with a different
        // target, not a separate mode with its own machinery.
        double nearest = nearestHazardTiles(hazards, pos);
        holdNav = nav;
        holdHazardTiles = nearest;
        if (!fleeing && nearest < hardTiles + FLEE_ENTER_PAST_HARD) fleeing = true;
        else if (fleeing && nearest > hardTiles + FLEE_EXIT_PAST_HARD) fleeing = false;
        double danger = nav.hazardAt(pos);

        Coord2d aim;
        if (fleeing) {
            int refuge = nav.refuge(start, 12_000);
            if (refuge < 0) {
                // No refuge in the window is not a reason to wait.
                //
                // "Cornered" was written for a pen with one exit — hold still,
                // the walker cannot help. It now fires for a quite different
                // reason: the keep-out is wide enough to cover the whole window,
                // so every cell scores as dangerous and none qualifies as
                // refuge. Standing still is then the one response guaranteed to
                // be wrong, because the thing being avoided is walking towards
                // us.
                //
                // Away is always a direction, whatever the grid thinks. Straight
                // out from whatever is nearest, and ask again next tick from
                // further off — by which time the window has moved with us and
                // may contain somewhere better.
                Coord2d bolt = awayFrom(hazards, pos);
                if (bolt == null) {
                    stop();
                    status("Cornered — holding");
                    return null;
                }
                steer(bolt);
                status(String.format("Running — %s is %.0f tiles off",
                                     nearestLabel(hazards, pos), nearest));
                return progressCheck(pos, dest, true);
            }
            aim = nav.world(refuge);
            status(String.format("Avoiding %s — moving clear", nearestLabel(hazards, pos)));
        } else {
            Coord2d local = localGoal(mc, pos, dest, hazards, gobs);
            if (local == null) {
                status("No route to the objective in the known map");
                if (System.currentTimeMillis() - bestAt > noProgressGiveUpMs)
                    return Result.UNREACHABLE;
                stop();
                return null;
            }
            aim = local;
        }

        // Towing is planned as one problem rather than walked as one and checked
        // as another; see CartSolve. Only when that produces nothing does this
        // fall back to routing the character alone.
        if (profile.cart != null && !fleeing) {
            // The real destination, not the local aim.
            //
            // That aim is a point lifted off the coarse GRID route and clipped
            // to the window — a route drawn for a body with no width, which
            // bends around things on its own terms and can sit well off the
            // direct line. Handed to the haul planner it becomes the place the
            // load is told to go, so the load sets off ten metres the wrong way
            // for reasons belonging to a different planner entirely. This one
            // does its own obstacle avoidance, at the load's true width, in
            // continuous space; what it wants is the destination.
            // Get off the doorstep before doing anything else.
            //
            // Coming out of a minehole leaves the character standing in its
            // footprint, and it has to be excused from the map or nothing can be
            // planned from inside it. Excusing it makes it INVISIBLE, though,
            // not passable — the server still refuses every step that crosses
            // it. So the route is drawn straight through the hole we are
            // standing in, the click is refused, the spot is tried further
            // round and refused again, and with the cart parked on the other
            // side there is nowhere the pair of them leaves to go.
            //
            // Standing in it is allowed; routing through it is not. So the
            // first move is off it, chosen against the load and the walls
            // rather than through them, and everything after that is ordinary.
            if (!portalFree.isEmpty()) {
                Coord2d off = stepOffPortal(nav, pos, gobs);
                if (off != null) {
                    steer(off);
                    status("Standing in the doorway — stepping off it");
                    return progressCheck(pos, dest, true);
                }
            }

            Coord2d wp = towWaypoint(nav, pos, dest, aim, gobs);
            if (wp == null) {
                // No route the load can follow. Falling back to the route that
                // ignores the load is not a lesser answer, it is the wrong one:
                // that planner will happily walk a gap the character fits
                // through and the cart does not, which is precisely how the
                // cart ends up wedged in it.
                stop();
                // Only when it is one. While a search is running there is no
                // finding to report, and reporting one anyway puts "no way
                // through" in the log a tenth of a second into a walk that
                // turns out fine — which is exactly the line anyone reads when
                // they want to know whether it spotted the wall.
                if (!solving)
                    status(String.format("No way through for the %s (%d obstacles in view)",
                                         profile.cart.name(), cartObstacles));
                // Hand it back quickly rather than standing here.
                //
                // The commonest reason a haul finds no route is that the goal is
                // not on this level at all — through a door, up a ladder — and
                // no amount of searching this level's ground will ever reach it.
                // Waiting out the no-progress timer means a minute and a half of
                // exhaustive searching, several times over, before anyone
                // upstairs is told to consider the doorway. The same signal the
                // walker on foot uses serves here: no route at all, for a few
                // seconds running, is an answer.
                // Only a search that finished counts towards giving up — and
                // "no clock running" has to mean the check is skipped, not that
                // the clock reads zero.
                //
                // Zero is not a time. Comparing against it asks whether the
                // present moment is more than eight seconds after the epoch,
                // which it is by some decades, so clearing the clock and then
                // testing it returns UNREACHABLE instantly. Every doorway
                // refused in a millisecond, with a search still running that
                // nobody waited for.
                // A search cut short is weak evidence, not none.
                //
                // Treating it as none stopped the clock outright, which is right
                // until every search is cut short — and then nothing ever
                // escalates, the walk never hands back, and the character stands
                // on the spot it started from for as long as anyone lets it,
                // announcing a timeout every five seconds. Never getting an
                // answer is its own answer; it just deserves a longer hearing
                // than a search that finished and said no.
                long t = System.currentTimeMillis();
                {
                    if (noRouteSince == 0) noRouteSince = t;
                    // A finished search that found nothing is not a hint, it is
                    // the answer. The long clock is for uncertainty — a plan not
                    // ready, a world still loading — and spending it on a
                    // settled "no" is eight seconds of standing about before
                    // anyone is told to try a different doorway.
                    long wait = settledNo ? settledGiveUpMs
                              : lastRanOut ? noAnswerGiveUpMs : noRouteGiveUpMs;
                    if (t - noRouteSince > wait) return Result.UNREACHABLE;
                }
                return progressCheck(pos, dest, false);
            }
            noRouteSince = 0;
            // The server has refused this spot several times running, so it is
            // not somewhere we can go, whatever the geometry says.
            //
            // That verdict used to go only to the penalty field, which the haul
            // planner does not consult — so it re-derived the same target from
            // the same world, and the character clicked at a wall indefinitely.
            // Remembering the spot as an obstacle is what makes the refusal
            // count: the next solve routes around it like anything else solid,
            // which is exactly what it has turned out to be.
            if (aimIsDead()) {
                // Re-solve, and nothing more.
                //
                // This used to also record the spot as permanently solid, which
                // sounded like learning and was a way to lose. A refused click
                // near the load is usually momentary — the load itself in the
                // way, a step not yet finished — and every one of them dropped
                // another block around the very ring of standing spots the next
                // solve needs. A few of those and no direction has anywhere to
                // stand at all: one state expanded, eight directions tried,
                // eight refused, total stall. Better to try again and loop than
                // to wall ourselves in with our own conclusions.
                penalties.stamp(wp.floor(MCache.tilesz), 45);
                deadClicks = 0;
                lastClick = null;
                // The plan is fine; the spot is not. Try another point on the
                // same ray before doubting the route — and only re-solve once
                // the ray itself has been exhausted.
                if (standTry < STAND_TRIES) {
                    standTry++;
                    status("That spot won't take — standing further round");
                } else {
                    standTry = 0;
                    cartAt = 0;
                    status("That spot won't take — re-solving");
                }
                return progressCheck(pos, dest, false);
            }
            // Getting to the spot is ordinary walking, so it is done by the
            // ordinary walker.
            //
            // The haul layer's job is to say WHERE the character must stand;
            // everything about getting there — routing round posts, hugging a
            // corner, refusing a gap too narrow — is the same problem the
            // on-foot planner already solves, and it solves it well. Steering
            // straight at the spot instead, as this did, meant the click line
            // was never planned: a target behind a fence was walked at, the
            // walk stopped on the fence, and a bespoke hop search bolted on to
            // patch that had its own failure to report. That failure then
            // escalated into "no way through for the cart" and threw away a
            // perfectly good haul — which is a plan being discarded because the
            // first two tiles of it were awkward.
            int hs = freeStart(nav, pos, 6);
            int hg = nav.nearestFree(nav.cellAt(wp), 8);
            if (hg < 0) hg = nav.cellAt(wp);
            Nav.Path hp = (hs < 0 || hg < 0) ? null : nav.route(hs, hg, 40_000);

            // An empty route means two different things.
            //
            // Usually: there is no way through, and holding still is right.
            // Sometimes: there is nowhere to go, because the place we are
            // routing to is the place we are standing — the route is empty
            // for the happiest possible reason. Treating those alike is a
            // character standing in fifteen tiles of open grass announcing
            // that it cannot find a way to its own feet, for as long as
            // anyone watches.
            //
            // A pulling spot within a step of us needs no route. Take the step.
            if ((hp == null || !hp.any()) && pos.dist(wp) <= ARRIVED_ENOUGH) {
                steer(wp);
                status(String.format("Hauling — %.0f tiles to go (%d moves, %d obstacles)",
                                     pos.dist(dest) / TILE, moves.size(), cartObstacles));
                return progressCheck(pos, dest, true);
            }
            if (hp == null || !hp.any()) {
                // Nowhere to set off from, which normally means wedged — the
                // cart on one side, something solid on the other, in a gap the
                // grid does not believe in. Holding there is not waiting for
                // anything: nothing about it changes on its own, and the same
                // plan comes back from every re-solve because the world it was
                // drawn from has not moved either.
                //
                // The load is the half of the wedge we own. Push off it.
                // Pushing off only counts while it is achieving something.
                //
                // The manoeuvre assumes the cart is the thing pinning us and
                // that stepping away from it frees us. When that is true it
                // works in one or two goes. When it is not — pinned between the
                // cart and something else, or given a destination we are already
                // standing on — it produces a click that is refused, and asking
                // again produces the same refused click, twice a second, for as
                // long as anyone lets it.
                //
                // It is a nudge, not a strategy: a handful of attempts, and then
                // the ordinary stuck handling gets to have its say instead.
                Gob ld = gui.ui.sess.glob.oc.getgob(profile.cart.gobId);
                if (ld != null && ++pushes <= MAX_PUSHES) {
                    Coord2d off = pos.sub(ld.rc);
                    if (off.abs() < 1e-6) off = Coord2d.sc(ld.a + (Math.PI / 2), 1);
                    steer(ld.rc.add(off.mul(profile.cart.standOff() / off.abs())));
                    status("Wedged against the cart — pushing off it");
                    return progressCheck(pos, dest, true);
                }
                stop();
                status("Waiting for a way to the pulling spot");
                return progressCheck(pos, dest, false);
            }
            steer(carrot(nav, hp, pos));
            status(String.format("Hauling — %.0f tiles to go (%d moves, %d obstacles)",
                                 pos.dist(dest) / TILE, moves.size(), cartObstacles));
            return progressCheck(pos, dest, true);
        }

        // A stand-in for a blocked goal has to be on OUR side of what blocks it.
        //
        // The aim is frequently inside something — the middle of an area marked
        // for the cupboards standing in it is inside a cupboard — and a plain
        // ring scan for free ground happily lands behind that cupboard, in a
        // pocket with no route to it. Hence "no way through here" two tiles from
        // an objective with a clear approach.
        int goalCell = nav.nearestFreeFrom(start, nav.cellAt(aim), 8);
        if (goalCell < 0) goalCell = nav.nearestFree(nav.cellAt(aim), 8);
        if (goalCell < 0) goalCell = nav.cellAt(aim);
        Nav.Path path = nav.route(start, goalCell, 40_000);

        if (!path.any()) {
            // A* couldn't improve on standing still: we're walled in right here,
            // not misrouted somewhere far off. Penalising the distant aim would
            // be blaming the wrong ground and is how a walker ends up lurching
            // backwards for no reason. Hold instead — the world moves — and let
            // the progress check escalate if this really persists.
            globalAt = 0;
            stop();
            if (fleeing) {
                sealedSince = 0;
                status("No clear ground — holding");
                return progressCheck(pos, dest, false);
            }

            Nav.Reach r = nav.reach(start, goalCell);
            if (sealedSince == 0) sealedSince = System.currentTimeMillis();
            long stuckFor = System.currentTimeMillis() - sealedSince;

            // Proof beats patience: a bounded pocket that doesn't contain the
            // objective settles the question outright, and a palisade will not
            // move however long we stand at it.
            if (r.sealed() || nav.sealedBetween(start, goalCell)) {
                status(String.format("Walled in — no way through (%d cells, all of it in view)",
                                     r.cells));
                return (stuckFor >= sealedConfirmMs) ? Result.UNREACHABLE : null;
            }

            // Not proof: the free ground runs off the edge of what we can see,
            // so a way round may exist further out. But A* has produced nothing
            // at all — not a bad route, no route — and repeating that for
            // several seconds on a settled map is its own answer. Hand it up
            // rather than sit here: the caller has options this layer has not,
            // like leaving the level entirely and coming back in elsewhere.
            status(String.format("No way through here (%d cells reachable, %.0fs)",
                                 r.cells, stuckFor / 1000.0));
            if (stuckFor >= noRouteGiveUpMs) return Result.UNREACHABLE;
            return progressCheck(pos, dest, false);
        }
        sealedSince = 0;

        if (!fleeing) {
            Nav.Path safe = trimToStandoff(nav, path);
            if (safe == null) {
                // Everything ahead is inside the standoff band and the plan ends
                // there — i.e. the objective sits on top of an animal. Wait it
                // out at a respectful distance rather than creeping to the lip
                // of the hard ring, which is the worst place to stand.
                stop();
                status("Objective is too close to " + nearestLabel(hazards, pos)
                    + " — holding at " + Math.round(standoffTiles) + " tiles until it moves");
                return progressCheck(pos, dest, false);
            }
            path = safe;
        }

        // Nothing towing-related below here: hauling is handled entirely by the
        // cart-route branch above, which returns either way. The old approach —
        // route the character, then trim and shorten to protect the load — is
        // gone rather than kept as a fallback, because two models of the same
        // thing drift apart and the one that is wrong is always the one that
        // runs.
        Coord2d carrot = carrot(nav, path, pos);
        if (aimIsDead()) {
            // The server has refused this spot several times running. Believe it
            // immediately instead of waiting out the progress window — that wait
            // is what used to fill with pointless repeat clicks.
            penalties.stamp(carrot.floor(MCache.tilesz), 45);
            deadClicks = 0;
            lastClick = null;
            globalAt = 0;
            status("That way won't take — routing around it");
            return progressCheck(pos, dest, false);
        }
        MoveDebug.route(nav.worldPath(path));
        MoveDebug.step(carrot, null);
        steer(carrot);
        if (!fleeing)
            status(String.format("Walking — %.0f tiles to go%s", pos.dist(dest) / TILE,
                                 danger > 1 ? "  (giving an animal room)" : ""));
        return progressCheck(pos, dest, true);
    }

    // ── Aim selection ────────────────────────────────────────────────────────

    /**
     * Where the local window should head. If the destination is inside the
     * window that's simply the destination; otherwise it's the far end of the
     * coarse global route, clipped to the window.
     */
    private Coord2d localGoal(MCache mc, Coord2d pos, Coord2d dest, List<Hazard> hazards,
                              List<Gob> gobs) {
        double edge = (localRadiusTiles - 4) * TILE;
        if (pos.dist(dest) < edge)
            return dest;

        Coord goalTile = dest.floor(MCache.tilesz);
        long now = System.currentTimeMillis();
        boolean stale = (now - globalAt > globalIntervalMs)
            || globalPath.isEmpty()
            || !goalTile.equals(globalGoalTile);
        if (stale) {
            // Walls, at the resolution this planner works at. Rebuilt with the
            // route rather than every tick: it costs a rasterisation of every
            // loaded hitbox, and the answer does not change in 100ms.
            Set<Coord> walls = Structures.blocked(gobs, pos, globalWallRadiusTiles,
                                                  gui.map.plgob, profile.ignore);
            TilePlan plan = TilePlan.plan(mc, pos.floor(MCache.tilesz), goalTile,
                                          hazards, penalties, false, 30_000, walls,
                                          profile.afloat);
            globalPath = plan.tiles;
            globalGoalTile = goalTile;
            globalAt = now;
        }

        // Furthest point on the global route still inside the window.
        Coord2d pick = null;
        for (Coord t : globalPath) {
            Coord2d w = new Coord2d((t.x + 0.5) * TILE, (t.y + 0.5) * TILE);
            if (pos.dist(w) <= edge) pick = w;
            else if (pick != null) break;
        }
        if (pick != null) return pick;

        // No usable global route (map not streamed, or genuinely blocked): head
        // straight at the destination, clipped to the window, and let the local
        // planner and the penalty field discover the detour.
        if (globalPath.isEmpty()) {
            Coord2d dir = dest.sub(pos);
            double len = dir.abs();
            if (len < 1e-6) return dest;
            return pos.add(dir.div(len).mul(edge));
        }
        return null;
    }

    /**
     * Drop trailing cells that sit inside the standoff band.
     *
     * The distinction this draws is between PASSING an animal and STOPPING next
     * to one. Only the tail is trimmed, so a route that crosses the danger band
     * and comes out the far side stays intact — transiting a chokepoint is a
     * legitimate risk the cost gradient already prices. But a route that ENDS in
     * the band is a route to nowhere good: that only happens when the goal is
     * unreachable and A* handed back its closest approach, which lands exactly
     * on the hazard ring. Walking that is how you end up circling an animal and
     * then strolling straight into it.
     *
     * @return the trimmed path, or null if nothing outside the band remains.
     */
    private Nav.Path trimToStandoff(Nav nav, Nav.Path path) {
        double limit = standoffCost(nav);
        int end = path.cells.length;
        while (end > 0 && nav.hazardAt(path.cells[end - 1]) > limit)
            end--;
        if (end == path.cells.length) return path;
        if (end == 0) return null;
        int[] cut = new int[end];
        System.arraycopy(path.cells, 0, cut, 0, end);
        return new Nav.Path(cut, false);
    }

    /** Hazard cost corresponding to standing {@link #standoffTiles} from a hazard. */
    private double standoffCost(Nav nav) {
        double span = Math.max(1e-6, softTiles - hardTiles);
        double f = 1.0 - ((standoffTiles - hardTiles) / span);
        if (f <= 0) return 0;
        return nav.hazardWeight * f * f;
    }

    /** Distance in tiles to the nearest hazard, or +inf if there are none. */
    private double nearestHazardTiles(List<Hazard> hazards, Coord2d p) {
        double best = Double.POSITIVE_INFINITY;
        for (Hazard h : hazards)
            best = Math.min(best, h.distAt(p, 0));
        return best / TILE;
    }

    /**
     * The pursuit target: the furthest point along the plan we can walk to in a
     * STRAIGHT LINE, up to {@link #carrotTiles} away.
     *
     * String pulling, and it is what makes the clicks trustworthy. A click is
     * not a path — the server routes to it however it likes — so aiming at a
     * point around a bend asks it to walk through the very obstacle the plan was
     * avoiding. Advancing only while line of sight holds means every click is
     * one the character can simply walk, and the plan's detours are expressed as
     * a sequence of such clicks rather than hoped for.
     */
    private Coord2d carrot(Nav nav, Nav.Path path, Coord2d pos) {
        double limit = carrotTiles * TILE;
        double minStep = MIN_CARROT_TILES * TILE;

        Coord2d los = null;     // furthest straight-line-reachable point
        Coord2d along = null;   // fallback: a short hop along the path itself
        boolean losOpen = true;
        double acc = 0;
        Coord2d prev = pos, last = pos;

        for (int c : path.cells) {
            Coord2d w = nav.world(c);
            acc += w.dist(prev);
            prev = w;
            last = w;
            if (along == null && acc >= minStep && nav.losFree(pos, w)) along = w;
            if (losOpen) {
                if (pos.dist(w) > limit || !nav.losFree(pos, w)) losOpen = false;
                else los = w;
            }
            if (!losOpen && along != null) break;
        }

        // Prefer the straight-line target whenever it's far enough to actually
        // move us. The bar is deliberately well below minStep: now that routes
        // thread real gaps rather than detouring around bounding boxes, tight
        // corners are common, and a short guaranteed-walkable click beats a
        // longer one that cuts the corner and gets refused.
        if (los != null && pos.dist(los) >= LOS_ACCEPT_TILES * TILE) return los;
        // Genuinely degenerate: follow the path itself for a step.
        //
        // Its cells are free by construction — but a click is not a walk along
        // the path, it is a straight line at the point, and the line between two
        // free cells is only free if nothing sits in the corner between them.
        // Around a bend, something usually does. Which is what happens with a
        // cart parked a tile away: the route quite correctly goes round it, the
        // straight-line target is refused for being inside it, and this fallback
        // then clicks a point on the far side of it in a straight line THROUGH
        // it. Refused, every tick, at a bearing nowhere near the load — because
        // the load is not where we are aiming, it is what we are aiming across.
        //
        // So the hop is checked like everything else. A short legal click always
        // beats a long illegal one; the character gets round the corner in two
        // moves instead of none.
        if (along != null) return along;
        if (los != null) return los;

        // Nothing on the route can be seen from here — so take the FIRST step of
        // it, not the last.
        //
        // Returning the far end was a straight-line click at the destination
        // with no regard for what is between, which is precisely what routing
        // exists to avoid. It only happens when the line of sight test fails
        // from where we stand, and the commonest reason for that is standing
        // inside something: a body carrying a log is inside the log's own
        // hitbox, so every sight line begins blocked and every point on the
        // route is rejected. The walker then abandons the route it just drew and
        // walks at the goal through a cart.
        //
        // The first cell of a route is adjacent and free by construction. It
        // cannot be a bad click, and it makes progress; the next tick asks
        // again from somewhere the view is not obstructed by ourselves.
        for (int c : path.cells) return nav.world(c);
        return last;
    }

    // ── Output ───────────────────────────────────────────────────────────────

    /**
     * Issue a move only when the aim has actually changed, or the previous click
     * is old, or we've stopped. Re-clicking every tick would flood the server for
     * no benefit — the character keeps walking toward the last click on its own.
     */
    /**
     * Is the order we already gave still worth leaving alone?
     *
     * The character walks toward the last click on its own. Every replacement
     * click cancels the action in progress, so an order that is still correct
     * is worth far more than a marginally better one, and the question is not
     * "where would I aim now" but "has anything happened that the standing
     * order does not account for".
     *
     * Four things end it, and each is a real change rather than a threshold on
     * the aim: the walk is nearly done, something has come between us and the
     * spot, a hazard has come near, or the route has bent away from the line
     * we are on.
     *
     * Static and free of client state so it can be checked; see
     * {@code haven.checks.SteerCheck}.
     *
     * @param aim     where we would click if we were clicking now
     * @param clicked where we told the character to go last time
     * @param clear   line of sight from here to {@code clicked} is still free
     * @param hazardTiles distance to the nearest hazard, in tiles
     * @param hazardRing  inside this, fine control resumes
     */
    static boolean holdOrder(Coord2d me, Coord2d aim, Coord2d clicked,
                             boolean moving, boolean hauling, boolean clear,
                             double hazardTiles, double hazardRing) {
        if (me == null || aim == null || clicked == null) return false;
        // Not moving is the plainest evidence the order is finished or was
        // refused; either way it is not running any more.
        if (!moving) return false;
        // A cart is steered, not sent. Its whole control problem is the angle
        // between the puller and the load, which changes continuously.
        if (hauling) return false;
        if (!clear) return false;
        if (hazardTiles < hazardRing) return false;
        if (me.dist(clicked) <= FINISH_TILES * TILE) return false;

        double ax = aim.x - me.x, ay = aim.y - me.y;
        double cx = clicked.x - me.x, cy = clicked.y - me.y;
        // Ahead, not behind. A plan that has doubled back leaves the old click
        // on the same infinite line as the new aim, and would otherwise read as
        // perfect agreement while pointing the opposite way.
        if ((ax * cx) + (ay * cy) <= 0) return false;
        double len = Math.hypot(ax, ay);
        if (len < 1e-6) return false;
        // Sideways offset, not distance. The carrot slides forward as we walk,
        // so it is always further from the last click than it was -- distance
        // cannot tell more-of-the-same-road from a different road. Offset from
        // the line can: rounding a corner swings the aim off it, and that is
        // exactly the moment to re-issue.
        return (Math.abs((ay * cx) - (ax * cy)) / len) <= HOLD_DRIFT_TILES * TILE;
    }

    private void steer(Coord2d to) {
        long now = System.currentTimeMillis();
        Gob me = gui.map.player();
        // A click on the spot you are standing on is not a move.
        //
        // It costs a message, it stops whatever walk was under way, and it
        // starts the refusal counter ticking on a target that was never refused
        // — the character is simply already there. Cheap to notice and it turns
        // a wasted round trip into nothing at all.
        if (me != null && me.rc != null && me.rc.dist(to) < MIN_CLICK) return;
        boolean moving = (me != null) && (me.getattr(Moving.class) != null);
        // Let a good order run. This is what keeps a walk down to one click
        // every dozen tiles or so instead of two a second, and it is the
        // difference between drinking on the move and never finishing a sip.
        if (me != null && me.rc != null && lastClick != null
            && holdOrder(me.rc, to, lastClick, moving, profile.cart != null,
                         (holdNav == null) || holdNav.losFree(me.rc, lastClick),
                         holdHazardTiles, hardTiles + HOLD_HAZARD_MARGIN))
            return;
        // Any change of aim counts while hauling. The distance threshold exists
        // to stop a jittering carrot being re-clicked every tick; a waypoint is
        // not a carrot — it is a decision, and consecutive corners are often
        // close together, so holding the old click until the aim has drifted a
        // tile is a stop at every corner of the route.
        double reclick = (profile.cart != null) ? 0.05 : RECLICK_TILES;
        boolean aimMoved = (lastClick == null) || (to.dist(lastClick) > reclick * TILE);
        boolean due = aimMoved || (now - lastClickAt > CLICK_MAX_MS) || !moving;
        if (!due) return;
        // Hard floor on spacing: re-issuing a refused click every control tick
        // achieves nothing but noise, and reads as flailing.
        if (now - lastClickAt < CLICK_MIN_GAP_MS) return;

        if (aimMoved) deadClicks = 0;
        else if (!moving) deadClicks++;

        gui.map.wdgmsg("click", Coord.z, to.floor(posres), 1, 0);
        report(me, to);
        lastClick = to;
        lastClickAt = now;
    }

    /**
     * Every click, written down.
     *
     * The one thing that is unarguably true about a walk is where it was told to
     * go, and it is the one thing nothing was recording. Everything else in the
     * log is what the planner INTENDED; this is what the character was actually
     * asked to do, which is the only place a plan and its execution can be
     * compared.
     */
    private void report(Gob me, Coord2d to) {
        try {
            Coord mt = me.rc.floor(MCache.tilesz), tt = to.floor(MCache.tilesz);
            Coord d = tt.sub(mt);
            double brg = Math.toDegrees(Math.atan2(to.y - me.rc.y, to.x - me.rc.x));
            if (brg < 0) brg += 360;

            StringBuilder s = new StringBuilder();
            s.append(String.format("click: me t(%d,%d) -> t(%d,%d)  step(%+d,%+d) "
                                   + "%.1ft brg %.0f°",
                                   mt.x, mt.y, tt.x, tt.y, d.x, d.y,
                                   me.rc.dist(to) / TILE, brg));

            Cart cart = profile.cart;
            if (cart != null) {
                Gob load = gui.ui.sess.glob.oc.getgob(cart.gobId);
                if (load != null) {
                    Coord ct = load.rc.floor(MCache.tilesz);
                    // Which side of the load we are on decides which way it goes
                    // next, so it is the number worth having beside the click.
                    double lb = Math.toDegrees(Math.atan2(me.rc.y - load.rc.y,
                                                          me.rc.x - load.rc.x));
                    if (lb < 0) lb += 360;
                    s.append(String.format("  | load t(%d,%d) %.1ft off, we are at %.0f°"
                                           + " of it (leash %.1ft settle %.1ft)",
                                           ct.x, ct.y, me.rc.dist(load.rc) / TILE, lb,
                                           cart.leash / TILE, cart.settle / TILE));
                }
            }
            gui.msg(s.toString(), new java.awt.Color(150, 200, 255));
        } catch (RuntimeException e) {
            // Reporting must never be the reason a walk fails.
        }
    }

    /** True once a target has been clicked repeatedly with nothing happening. */
    private boolean aimIsDead() {
        return deadClicks >= DEAD_CLICK_LIMIT;
    }

    private void stop() {
        Gob me = gui.map == null ? null : gui.map.player();
        if (me != null && me.getattr(Moving.class) != null)
            gui.map.wdgmsg("gk", 27);
        lastClick = null;
    }

    // ── Progress ─────────────────────────────────────────────────────────────

    /**
     * The only stuck detector. Compare what we actually moved against what a
     * walk should have moved; when it falls short, make the ground we failed to
     * cross more expensive and let the planner find another way. Because the
     * penalty decays, a temporary blocker doesn't poison the route permanently.
     */
    private Result progressCheck(Coord2d pos, Coord2d dest, boolean steering) {
        long now = System.currentTimeMillis();

        // Progress is the LOAD's, when there is one.
        //
        // Hauling, the character does not approach the destination and is not
        // meant to. They walk out past the cart, back round it, out again — the
        // route belongs to the load and theirs is whatever serves it. Measured
        // on the character, a haul that is going perfectly reads as a body
        // wandering in circles getting no nearer anything, so the no-progress
        // timer fires on a walk that was working, and the same measure decides
        // nothing moved in a window they spent standing still on purpose.
        //
        // The thing we are trying to move is the load. Ask about the load.
        Coord2d subject = pos;
        if (profile.cart != null) {
            Gob load = gui.ui.sess.glob.oc.getgob(profile.cart.gobId);
            if (load != null && load.rc != null) subject = load.rc;
        }

        double d = subject.dist(dest);
        if (d < bestDist - (0.5 * TILE)) {
            bestDist = d;
            bestAt = now;
            stalls = 0;
        }
        if (now - bestAt > noProgressGiveUpMs)
            return Result.STUCK;

        if (progressFrom == null) {
            progressFrom = subject;
            progressSince = now;
            return null;
        }
        if (now - progressSince < PROGRESS_WINDOW_MS)
            return null;

        double moved = subject.dist(progressFrom);
        progressFrom = subject;
        progressSince = now;
        if (!steering || moved >= PROGRESS_MIN_TILES * TILE)
            return null;

        // Stalled. Escalate gently: the first response is simply to drop the aim
        // and re-plan, because with line-of-sight clicks most stalls are a
        // transient (a gob moved, a click was eaten) and the fresh aim fixes it.
        // Only persistent failure earns a penalty — stamping on every hiccup is
        // what made the old walker lurch backwards over nothing.
        stalls++;
        Coord2d wasAiming = lastClick;      // captured before we drop it
        lastClick = null;
        deadClicks = 0;
        if (stalls < 2) {
            status("Nothing moved — re-aiming");
            return null;
        }
        Coord2d aheadDir = (wasAiming == null) ? dest.sub(pos) : wasAiming.sub(pos);
        double len = aheadDir.abs();
        Coord2d blame = (len < 1e-6) ? pos : pos.add(aheadDir.div(len).mul(1.5 * TILE));
        penalties.stampBlob(blame.floor(MCache.tilesz), 1);
        globalAt = 0;                       // force a fresh global route too
        status("Not getting through there — trying another way (" + stalls + ")");
        return null;
    }

    private String nearestLabel(List<Hazard> hazards, Coord2d pos) {
        String name = "a hazard";
        double best = Double.MAX_VALUE;
        for (Hazard h : hazards) {
            double d = h.distAt(pos, 0);
            if (d < best) { best = d; name = h.label(); }
        }
        return name;
    }
}
