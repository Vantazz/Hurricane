package haven.automated.world;

import haven.Coord2d;
import haven.GameUI;
import haven.Gob;
import haven.automated.areas.MarkedArea;
import haven.automated.movement.Cart;
import haven.automated.movement.MoveProfile;
import haven.automated.movement.Obstacles;
import haven.automated.movement.Steersman;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Travel that can cross levels.
 *
 * {@link Steersman} moves within one coordinate space and cannot do otherwise —
 * a destination inside a cave has no position on the surface to steer at. This
 * sits above it and supplies the missing step: consult {@link Crossings} for a
 * route between levels, walk to each doorway in turn, go through, and hand back
 * to the Steersman once the destination is finally on the same level.
 *
 * That is the whole of "understand when it needs to enter a cave" — the walker
 * still knows nothing about caves; it is handed a goal it can reach.
 */
public class Traveller {
    /** How long to wait for a transition after using a doorway. */
    private static final long TRANSIT_TIMEOUT_MS = 20_000;
    /** How close to the doorway's approach spot counts as being there. */
    private static final double APPROACH_TOL_TILES = 1.5;
    /** The furthest we will click a portal from. Beyond this the character
     *  would be running blind in a straight line, which is what walking there
     *  ourselves exists to avoid. */
    private static final double CLICK_RANGE_TILES = 4.0;
    /** How far from the recorded spot a portal may be and still be the one. */
    private static final double SEARCH_RADIUS = 20 * haven.MCache.tilesz.x;
    /** How far to look for an unrecorded way out when shut in. Roughly the
     *  walker's own window, since anything beyond it can't be judged reachable. */
    /**
     * How far out the escape hatch looks for a way off this level.
     *
     * As far as the client has loaded, because a doorway is either in the gob
     * list or it is not there to be found at all — draw distance never came
     * into it. The old circle was twenty-eight tiles, which is smaller than the
     * range at which the route graph hands out doorways: it offered a caveout
     * thirty-four tiles away, failed to walk to it, and then the hatch reported
     * that there was nothing to escape through, standing in sight of the thing
     * it was looking for. The two have to agree about what exists.
     *
     * Nothing here is bounded by the circle anyway. Candidates come back nearest
     * first, each is dropped unless the ground to it is provably connected, and
     * each one tried is struck off — so the effort is bounded by what is
     * reachable, which is the bound that was doing the work all along.
     */
    private static final double ESCAPE_RADIUS = 120 * haven.MCache.tilesz.x;
    /** A portal this close to where we came out is the one we came out of. */
    private static final double BACK_DOOR_TILES = 6.0;
    /** Tight, because arrival is confirmed by standing on the marked ground and
     *  a generous radius round the middle of it reaches through walls. */
    private static final double ARRIVE_TOL_TILES = 1.0;
    /** Give up rather than loop if the graph and the world disagree. */
    private static final int MAX_HOPS = 12;
    /** How long to wait for a newly-entered level to finish loading. */
    private static final long SETTLE_TIMEOUT_MS = 15_000;
    private static final long SETTLE_SAMPLE_MS = 250;
    /** Consecutive identical readings before the world counts as loaded. */
    private static final int SETTLE_SAMPLES = 3;

    public enum Result {
        ARRIVED,
        /** The destination's level has never been visited, so it isn't on the map. */
        UNKNOWN_LEVEL,
        /** No recorded route reaches that level — walk it once by hand. */
        NO_ROUTE,
        /** A doorway was reached but going through it failed. */
        TRANSIT_FAILED,
        /** Ordinary walking failed on the last leg. */
        UNREACHABLE,
        NO_PLAYER,
        INTERRUPTED
    }

    private final GameUI gui;
    private final Crossings world;
    private final Steersman steer;
    public Consumer<String> statusSink = null;


    public Traveller(GameUI gui, Crossings world, Steersman steer) {
        this.gui = gui;
        this.world = world;
        this.steer = steer;
    }

    private void status(String s) {
        if (statusSink != null) statusSink.accept(s);
        if (s == null || gui == null) return;
        // To the chat as well as the label, once per distinct wording.
        //
        // Every decision this class makes — which doorway, why a route was
        // abandoned, what it fell back to — was written only to a label that is
        // overwritten several times a second. Watching it flicker is not a way
        // to find out what happened, and it cannot be quoted afterwards.
        // Numbers are masked before comparing so a line that counts something
        // down does not repeat itself.
        String key = s.replaceAll("[-+0-9.,]+", "#");
        if (key.equals(lastStatusKey)) return;
        lastStatusKey = key;
        gui.msg(haven.automated.movement.MoveDebug.stamp() + "route: " + s,
                java.awt.Color.LIGHT_GRAY);
    }

    private String lastStatusKey = null;

    /**
     * Travel to a marked area, crossing levels as required.
     *
     * Every pass asks the planner the same question — what is the cheapest way
     * from where I am standing right now to there — and does the first thing it
     * says. A plan with no hops means walk; a plan with hops means go through
     * the first doorway and ask again. Nothing here decides whether a level
     * change is needed: "same level" is not a shortcut, because two places on
     * one level are routinely unreachable from each other, and the planner is
     * the thing that knows that.
     */
    /**
     * Cross the world to a bot's own ground.
     *
     * The same job as the marked-area entry point below, without the registry:
     * an {@link Anchor} is a grid and an offset and nothing else, so a bot can
     * hold its own and never consult a shared list. That list is a testing
     * interface for this framework, and a job that depends on whatever is
     * currently in it breaks for reasons a long way from itself.
     */
    public Result travelTo(Anchor at) throws InterruptedException {
        this.anchor = at;
        this.area = null;
        return travel(at.name, at.gridId, at.off.x + (at.size.x / 2),
                      at.off.y + (at.size.y / 2));
    }

    public Result travelTo(MarkedArea area) throws InterruptedException {
        this.area = area;
        this.anchor = null;
        return travel(area.name, area.gridId,
                      area.gridOffset.x + (area.size.x / 2),
                      area.gridOffset.y + (area.size.y / 2));
    }

    /** Whichever of the two we were given; exactly one is set. */
    private MarkedArea area = null;
    private Anchor anchor = null;

    // ── Going home as a shortcut ─────────────────────────────────────────────

    /** Whether a long route may be short-circuited by a hearth trip. */
    public boolean useHearth = true;
    /** Routes shorter than this are just walked; the hearth is not worth its
     *  cooldown for a stroll. */
    public double hearthWorthTiles = 150;
    /** How much nearer the hearth must be before it is worth using, in tiles.
     *  A margin, not a tie-break: the trip cannot be undone. */
    public double hearthMarginTiles = 80;
    /** Once per journey. Twice would be a loop with a cooldown in it. */
    private boolean hearthTried = false;

    /** The hearth fire, as the framework names it. */
    private static final String HEARTH = "gfx/terobjs/pow";

    /**
     * How much shorter the trip would be if we started from the hearth.
     *
     * Answerable only when the hearth's own ground is known — which it is
     * whenever a hearth fire is or has been in view, because {@link Crossings}
     * already records where the player has been. Null means "cannot say", and
     * cannot-say is a refusal here: guessing wrong spends a cooldown and puts
     * the character somewhere they did not ask to be.
     *
     * @return tiles saved, or null when there is no honest comparison to make.
     */
    private Double homeGain(Crossings.Place dest, double cost) {
        try {
            Crossings.Place home = world.hearthPlace();
            if (home == null || dest == null) return null;
            Double fromHome = world.estimate(home, dest);
            if (fromHome == null) return null;
            double gain = cost - fromHome;
            return (gain >= hearthMarginTiles) ? gain : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Travel to the hearth fire and wait until we are actually somewhere else.
     *
     * Arrival is the ground changing, not the progress bar finishing — the
     * meter can stay up well after the teleport has landed, and waiting on it
     * looks exactly like a bot that teleported and then died.
     */
    private boolean goHome() throws InterruptedException {
        Gob me = (gui.map == null) ? null : gui.map.player();
        Coord2d was = (me == null) ? null : me.rc;
        gui.act("travel", "hearth");
        long by = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < by) {
            if (Thread.interrupted()) throw new InterruptedException();
            Thread.sleep(250);
            Gob now = (gui.map == null) ? null : gui.map.player();
            if (now == null || now.rc == null) continue;
            if (was != null && now.rc.dist(was) > 4 * haven.MCache.tilesz.x) return true;
            // Or: nothing is running any more and there is a hearth beside us.
            // Travelling home from beside the hearth barely moves the character,
            // and read by displacement alone that is a failure.
            if (gui.prog == null && nearHearth(now.rc)) return true;
        }
        return false;
    }

    private boolean nearHearth(Coord2d at) {
        try {
            for (Gob g : haven.Utils.getAllGobs(gui)) {
                haven.Resource res = g.getres();
                if (res == null || !HEARTH.equals(res.name)) continue;
                if (!haven.automated.bot.Gobs.isHearth(g)) continue;
                if (g.rc != null && g.rc.dist(at) <= 12 * haven.MCache.tilesz.x)
                    return true;
            }
        } catch (RuntimeException e) {
        }
        return false;
    }

    private String label() {
        return (anchor != null) ? anchor.name : (area != null ? area.name : "there");
    }

    private Result travel(String name, long gridId, int cx, int cy)
            throws InterruptedException {
        Crossings.Place dest = world.placeOf(gridId, cx, cy);
        if (dest == null) {
            status("'" + name + "' is on a level that has never been mapped");
            return Result.UNKNOWN_LEVEL;
        }

        // Doorways that turned out not to lead anywhere useful. Cave systems are
        // tunnel mazes whose ends often aren't connected, so a route the map
        // says exists can still fail underground — when it does, rule that
        // doorway out and let the planner pick the next-cheapest cave.
        Set<Crossings.Crossing> banned = new HashSet<>();
        // Doorways we simply couldn't walk to from where we were standing. A
        // very different thing: a fence between us and a door says nothing about
        // the door, and the whole point of the trip may be to come back at it
        // from the other side. Cleared the moment we go anywhere.
        Set<Crossings.Crossing> unreachable = new HashSet<>();
        // Doorway gobs already used as an escape on this trip, so a pair of them
        // can't be walked back and forth between.
        Set<Long> tried = new HashSet<>();
        // Cleared after every transit: whether walking straight there works is a
        // fresh question from every new position.
        boolean allowDirect = true;
        // Stale from a previous trip otherwise, which silently rules out a
        // perfectly good doorway on the first plan of this one.
        landedAt = null;
        // Once per JOURNEY, not once per session. Left standing it would spend
        // its one shortcut on the first long trip after login and walk every
        // one after that, which is the sort of bug that only shows up as "it
        // used to do that".
        hearthTried = false;

        for (int hops = 0; hops < MAX_HOPS; hops++) {
            if (Thread.interrupted()) throw new InterruptedException();
            Crossings.Place here = settle();
            if (here == null) {
                status("Can't tell where we are — the map hasn't loaded");
                return Result.NO_PLAYER;
            }

            Set<Crossings.Crossing> skip = new HashSet<>(banned);
            skip.addAll(unreachable);
            // Stepping straight back out of the door we just came in by returns
            // us exactly where we started, so it is never the answer. Judged by
            // where we landed rather than by which crossing we used, because an
            // escape goes through a doorway that had no record at the time and
            // so has no crossing to name — and by the time it does, the record
            // was written by the passive watcher, not by us.
            skip.addAll(crossingsAt(landedAt));

            Crossings.Plan plan = world.plan(here, dest, skip, allowDirect);

            // Before walking a long way, consider going home instead.
            //
            // A hearth trip is instant and free, and it lands the character at
            // the one place they actually live — which for anyone whose hearth
            // is in a cave is on the far side of exactly the level change this
            // route is trying to walk to. Two hundred tiles to a cave mouth, a
            // transit, and two hundred more inside is a route the planner will
            // happily pick when the answer was a keypress.
            //
            // Only when it is plainly better, and "plainly" is doing real work:
            // the trip costs the hearth's cooldown and cannot be undone, so it
            // is taken once per journey, only for genuinely long routes, and
            // only when the destination is measurably nearer the hearth than it
            // is to us. Anything less certain and walking is the safe answer.
            if (plan != null && !hearthTried && useHearth
                && plan.cost > hearthWorthTiles) {
                Double gain = homeGain(dest, plan.cost);
                if (gain != null) {
                    hearthTried = true;
                    status(String.format("'%s' is ~%.0f tiles away but only ~%.0f "
                                         + "from the hearth — travelling home first",
                                         label(), plan.cost, plan.cost - gain));
                    if (goHome()) {
                        unreachable.clear();
                        allowDirect = true;
                        landedAt = null;
                        continue;               // re-plan from the hearth
                    }
                    status("The hearth travel didn't take — walking after all");
                }
            }

            // The door we came in by, when it is the only door there is.
            //
            // Refusing to step straight back out of it stops the ping-pong
            // between two rooms, and is right nearly everywhere. It is exactly
            // wrong inside a self-contained instance: a house has one way out
            // and it is the way you came in, so the rule that keeps us from
            // wasting a hop becomes the rule that keeps us in the building.
            //
            // Asked in the right order there is no conflict. Plan without it
            // first — any other route is a better route — and only if that
            // leaves nothing at all, allow it.
            if (plan == null && !skip.isEmpty()) {
                Set<Crossings.Crossing> onlyBad = new HashSet<>(banned);
                onlyBad.addAll(unreachable);
                Crossings.Plan back = world.plan(here, dest, onlyBad, allowDirect);
                if (back != null) {
                    status("Nothing but the way I came in — taking it");
                    plan = back;
                }
            }

            if (plan == null) {
                // The graph has nothing left we can use. If we are shut in, the
                // way out is in here with us — take it and ask again from
                // wherever it leads.
                if (escape(tried)) {
                    unreachable.clear();
                    allowDirect = true;
                    continue;
                }
                if (!skip.isEmpty()) {
                    status("Every way I know of to '" + label()
                           + "' is behind something I can't get past");
                    return Result.UNREACHABLE;
                }
                status("No known way from here to '" + label() + "' — walk that "
                    + "route once by hand and it'll be remembered");
                return Result.NO_ROUTE;
            }

            if (plan.hops.isEmpty()) {
                // Ask before walking, not after. If the objective is inside the
                // window and provably walled off, the answer is already known
                // and the trip to the nearest point on the wrong side of the
                // fence teaches nothing.
                Coord2d goal = goalOf();
                if (goal != null && !steer.reachableNow(goal) && allowDirect) {
                    allowDirect = false;
                    status("'" + label() + "' is walled off from here — looking for a way round");
                    continue;
                }
                status(String.format("Walking to '%s' (~%.0f tiles)", label(), plan.cost));
                if (!plan.why.isEmpty()) status("route choice: " + plan.why);
                // Never route at a point without knowing it is standable.
                //
                // The objective is the middle of a marked rectangle, and a
                // rectangle marked for the cupboards standing in it has a
                // cupboard in the middle. Handing that straight to the walker
                // asks for a route into solid furniture: there is none, the full
                // no-route timer is spent establishing that, and the objective
                // is then reported unreachable from a tile away.
                //
                // Worked out once, here, into a local. An earlier attempt cached
                // it in a field and got the lifetime wrong, so a later trip
                // inherited an old destination on an old level — which is a far
                // worse failure than the one being fixed.
                Coord2d raw = goalOf();
                final Coord2d go = (raw == null) ? null
                                                 : steer.standableNear(raw, 12);
                steer.arriveTolTiles = ARRIVE_TOL_TILES;
                Steersman.Result r = steer.walkTo(
                    () -> (go != null) ? go : goalOf());
                if (r == Steersman.Result.INTERRUPTED) throw new InterruptedException();
                if (r == Steersman.Result.NO_PLAYER) return Result.NO_PLAYER;
                // Being told we arrived is not the same as being there. The
                // tolerance is a slack radius round a point, and a palisade
                // three tiles from the middle of a marked spot sits well inside
                // it — so the marked ground itself is the test.
                if (inside()) return Result.ARRIVED;
                // Not standing on it, but nothing is sealing it off either —
                // the middle of a marked spot is often occupied by the very
                // barrel or chest it was marked for, and refusing to call that
                // an arrival would strand every such objective.
                // And the same guard here. reachableNow answers "true" for a
                // null target, since it is written to report only what it can
                // prove — so an unresolvable objective would sail through this
                // as an arrival.
                Coord2d at = goalOf();
                if (r == Steersman.Result.ARRIVED && at != null && steer.reachableNow(at))
                    return Result.ARRIVED;
                if (r == Steersman.Result.ARRIVED)
                    status("Stopped short of '" + label() + "' — something is in the way");

                if (!allowDirect) {
                    // Shut in, with the route graph already exhausted -- which is
                    // precisely what the escape hatch is for. Reaching this point
                    // and reporting failure without trying it means standing in a
                    // pen with a doorway a few tiles away and calling the world
                    // impassable, because that doorway happens never to have been
                    // walked through before and so is in nobody's records.
                    if (escape(tried)) {
                        unreachable.clear();
                        allowDirect = true;
                        continue;
                    }
                    return Result.UNREACHABLE;
                }
                // Walking there doesn't work from this spot. Rule it out and let
                // the planner find a way round — which may well mean leaving this
                // level and coming back onto it somewhere else entirely. The way
                // we got here was a bad bet, so retire it for the whole trip.
                allowDirect = false;
                banned.addAll(crossingsAt(landedAt));
                status("Couldn't walk it — looking for a way round");
                continue;
            }

            Crossings.Hop hop = plan.hops.get(0);
            Coord2d door = world.resolve(hop.from);

            // Don't set off for a doorway we can already prove we can't reach.
            //
            // The objective was just found to be walled off from here. A caveout
            // fourteen tiles away, inside that same wall, is walled off from
            // here for exactly the same reason — and the route graph has no idea,
            // because it costs routes in tiles travelled and knows nothing about
            // what is between. So the shortest plan on the board leads to a door
            // in the pen we are locked out of, and the ladder that actually goes
            // somewhere loses on distance and is never tried.
            //
            // The test is the one already trusted for the objective itself, and
            // it only ever speaks when it is sure: a door too far off to judge
            // is left alone, which is why the ladder survives this and the
            // caveout does not.
            //
            // Not for houses. A door is a point in a wall, and the free ground
            // nearest it can perfectly well be on the other side — so the flood
            // reports the only way out of a building as unreachable from inside
            // it, which is a fine way to be locked in.
            if (door != null && hop.from.res != null
                && Portals.kindOf(hop.from.res) != Portals.Kind.HOUSE) {
                Portals.Portal p = Portals.find(gui, door, hop.from.res, SEARCH_RADIUS);
                Coord2d spot = (p == null) ? door : Portals.approach(gui, p);
                if (spot == null) spot = door;
                if (!steer.reachableNow(spot)) {
                    unreachable.add(hop.via);
                    status("The " + doorName(hop.from) + " is walled off from here too"
                           + " — trying another way");
                    continue;
                }
            }

            Gob self = (gui.map == null) ? null : gui.map.player();
            status(String.format("Best route: %d level change(s), ~%.0f tiles; heading for the %s%s",
                                 plan.hops.size(), plan.cost, doorName(hop.from),
                                 (door != null && self != null)
                                     ? String.format(" (%.0f tiles off)",
                                                     door.dist(self.rc) / haven.MCache.tilesz.x)
                                     : ""));
            // What it chose between, and what each was costed at. A route two
            // hundred tiles in the wrong direction is a decision, and a decision
            // nobody can read is one nobody can correct.
            if (!plan.why.isEmpty()) status("route choice: " + plan.why);
            switch (takeHop(hop)) {
                case THROUGH:
                    landedAt = world.playerEndpoint();
                    // Somewhere new: every "couldn't get at it from there" is
                    // now out of date, and walking direct is worth asking again.
                    unreachable.clear();
                    allowDirect = true;
                    break;
                case NO_APPROACH:
                    // The one door out of a building is not optional.
                    //
                    // "Set it aside and go elsewhere" assumes there is an
                    // elsewhere. Inside a house there is not: one door, and
                    // retiring it means the next plan is no plan, the escape
                    // hatch will not touch a building, and the answer is that
                    // nothing in the world is reachable — from a room with a
                    // door in it, refused because the cart was lying across the
                    // threshold for a moment. Which the lining-up manoeuvre
                    // exists to fix, and cannot, if it is only ever allowed one
                    // go.
                    if (!hop.to.res.isEmpty()
                        && Portals.kindOf(hop.to.res) == Portals.Kind.HOUSE) {
                        status("Doorway's blocked — squaring up to it again");
                        break;
                    }
                    // The doorway is fine; this side of it isn't. Set it aside
                    // for now and go somewhere the planner can actually walk to.
                    unreachable.add(hop.via);
                    status("Can't get at the " + doorName(hop.from)
                           + " from this side — trying another way");
                    break;
                default:
                    banned.add(hop.via);
                    status("That way didn't work — re-planning around it");
                    break;
            }
        }
        return Result.TRANSIT_FAILED;
    }

    /**
     * Wait until the world under us has actually finished loading, and report
     * where we are.
     *
     * Arriving on a new level is not instant: the player gob exists and has a
     * position before the grids around it are there, and anything read in that
     * window is provisional. Requiring the reading to repeat unchanged is what
     * separates "we are here" from "this is where we appear to be so far".
     */
    private Crossings.Place settle() throws InterruptedException {
        long deadline = System.currentTimeMillis() + SETTLE_TIMEOUT_MS;
        Crossings.Place last = null;
        int stable = 0;
        while (System.currentTimeMillis() < deadline) {
            if (Thread.interrupted()) throw new InterruptedException();
            Crossings.Place p = world.playerPlace();
            if (p != null && last != null && p.seg == last.seg && p.gridId == last.gridId) {
                if (++stable >= SETTLE_SAMPLES) return p;
            } else {
                stable = 0;
            }
            last = p;
            Thread.sleep(SETTLE_SAMPLE_MS);
        }
        return last;
    }

    /** Where we most recently came out of a doorway. */
    private Crossings.Endpoint landedAt = null;

    private Coord2d goalOf() {
        if (anchor != null) return anchor.centre(gui);
        if (area == null) return null;
        return (gui.botAreaManager == null) ? area.centerWorld()
                                            : gui.botAreaManager.resolveCenter(area);
    }

    /**
     * Are we standing on the marked ground itself?
     *
     * Two questions, and the second one is not optional. A marked area carries
     * absolute tile coordinates worked out when its anchor grid was last loaded,
     * and absolute coordinates mean nothing across a level change — the same
     * numbers describe a different place on every level. So the tiles have to be
     * currently anchored before they can be compared against.
     *
     * Without that, a spot in a cave two hundred tiles away and a floor down
     * "contains" whatever tile the character happens to be standing on, as soon
     * as the stale numbers line up. The walk then reports having arrived
     * somewhere it has never been.
     */
    private boolean inside() {
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) return false;
        if (anchor != null) return anchor.contains(gui, me.rc.floor(haven.MCache.tilesz));
        if (area == null) return false;
        // Resolvable now means the anchor is placeable on the level we are
        // standing on; null means the area is somewhere else entirely.
        if (goalOf() == null) return false;
        try {
            return area.containsTile(me.rc.floor(haven.MCache.tilesz));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Recorded crossings with an end at {@code where} — i.e. the doorway we
     *  just stepped out of, whichever one that turned out to be. */
    private Set<Crossings.Crossing> crossingsAt(Crossings.Endpoint where) {
        Set<Crossings.Crossing> out = new HashSet<>();
        if (where == null) return out;
        for (Crossings.Crossing c : world.all())
            if (c.a.sameSpot(where) || c.b.sameSpot(where)) out.add(c);
        return out;
    }

    /** Why a hop ended the way it did — the caller draws different conclusions. */
    /**
     * Is the run from where we stand into the doorway empty — load included?
     *
     * The world's own obstacles and the thing on the end of our rope are asked
     * about separately because they are excluded from each other's field: the
     * load is not scenery, so it must not veto the choice of spot, but it is
     * very much in the way of a click.
     */
    private boolean clearIn(Portals.Portal portal) {
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) return false;
        if (!Portals.runClear(gui, portal, me.rc)) return false;
        List<Obstacles.Poly> body = loadBody();
        return body.isEmpty()
            || Obstacles.index(body).segClearOf(me.rc, portal.pos, MoveProfile.FOOT_RADIUS);
    }

    /** The towed load's outline where it stands now, or empty if nothing is towed. */
    private List<Obstacles.Poly> loadBody() {
        List<Obstacles.Poly> body = new ArrayList<>();
        try {
            Cart cart = MoveProfile.detect(gui).cart;
            if (cart == null) return body;
            Gob load = gui.ui.sess.glob.oc.getgob(cart.gobId);
            if (load == null) return body;
            for (Coord2d[] ring : cart.outlineWorld(load.rc, load.a)) {
                double[] xs = new double[ring.length], ys = new double[ring.length];
                for (int i = 0; i < ring.length; i++) { xs[i] = ring[i].x; ys[i] = ring[i].y; }
                body.add(Obstacles.poly(xs, ys));
            }
        } catch (RuntimeException e) {          // includes Loading
            body.clear();
        }
        return body;
    }

    /**
     * Get a towed load out of the doorway before clicking.
     *
     * The click is a straight line at the portal that the server walks for us,
     * and a load trails BEHIND the puller, along the direction they last moved.
     * So arriving at the approach spot from the doorway's side parks the cart
     * squarely between the character and the door: the run in is then blocked by
     * the very thing being hauled, which no amount of choosing a better spot can
     * fix, because the load follows to whichever spot is chosen.
     *
     * The way out is to arrive on the right heading. Backing off along the line
     * out from the door and walking back in leaves the load outboard, behind us,
     * off the line entirely -- the same thing a person does without thinking
     * about it. Only done when the load is actually in the way.
     */
    private void lineUp(Portals.Portal portal) throws InterruptedException {
        MoveProfile prof;
        try {
            prof = MoveProfile.detect(gui);
        } catch (RuntimeException e) {
            return;
        }
        Cart cart = prof.cart;
        if (cart == null) return;

        Gob me = (gui.map == null) ? null : gui.map.player();
        Gob load = null;
        try {
            if (me != null) load = gui.ui.sess.glob.oc.getgob(cart.gobId);
        } catch (RuntimeException e) {
            return;
        }
        if (me == null || load == null) return;

        Coord2d door = portal.pos;
        Coord2d spot = Portals.approach(gui, portal);
        if (spot == null) spot = me.rc;

        // Along the line we are on NOW, because that is the line the click will
        // use. Backing off relative to a spot we may never have reached moves us
        // sideways and leaves the load exactly where it was.
        Coord2d out = me.rc.sub(door);
        if (out.abs() < 1e-6) out = spot.sub(door);
        if (out.abs() < 1e-6) return;
        Coord2d dir = out.div(out.abs());
        double tile = haven.MCache.tilesz.x;
        Coord2d stage = me.rc.add(dir.mul(cart.standOff() + tile));
        spot = door.add(dir.mul(Math.max(APPROACH_IN_TILES * tile,
                                         door.dist(me.rc) - cart.standOff())));

        status("Cart is in the doorway — backing off to come in straight");
        steer.arriveTolTiles = APPROACH_TOL_TILES;
        final Coord2d back = stage;
        if (steer.walkTo(() -> back) == Steersman.Result.INTERRUPTED)
            throw new InterruptedException();
        final Coord2d in = spot;
        if (steer.walkTo(() -> in) == Steersman.Result.INTERRUPTED)
            throw new InterruptedException();
    }

    /** How close to a doorway the line-up manoeuvre finishes. */
    private static final double APPROACH_IN_TILES = 2.0;

    private enum HopResult {
        /** We're on the other side. */
        THROUGH,
        /** Couldn't get to the doorway from where we were. Says nothing about
         *  the doorway; the way to it may open up from somewhere else. */
        NO_APPROACH,
        /** We got there, used it, and nothing happened — or it wasn't there at
         *  all. The record itself is suspect. */
        NO_TRANSIT
    }

    /**
     * Walk to the doorway's approach spot, then click the doorway.
     *
     * The walk is a single closed-loop leg whose goal moves: until the portal
     * gob has streamed in we head for the recorded map position, and the moment
     * it appears the goal switches to {@link Portals#approach}, which is the
     * door tile / the clear tile beside the shaft / the tile in front of the
     * cave mouth. Retargeting mid-walk is what the {@link Steersman} is for, so
     * this costs nothing and there is never a long blind run at the entrance.
     *
     * Clicking a portal makes the character run straight at it — no routing —
     * so it is only done from the approach spot, where that straight line is a
     * couple of tiles of open ground.
     */
    private HopResult takeHop(Crossings.Hop hop) throws InterruptedException {
        Coord2d at = world.resolve(hop.from);
        if (at == null) {
            status("Can't place the " + doorName(hop.from) + " on this level");
            return HopResult.NO_TRANSIT;
        }

        // Written by the goal supplier below, read after the walk returns.
        final Portals.Portal[] found = { Portals.find(gui, at, hop.from.res, SEARCH_RADIUS) };
        final Coord2d[] spot = { null };
        final boolean[] announced = { false };

        steer.arriveTolTiles = APPROACH_TOL_TILES;
        Steersman.Result r = steer.walkTo(() -> {
            if (found[0] == null)
                found[0] = Portals.find(gui, at, hop.from.res, SEARCH_RADIUS);
            Portals.Portal p = found[0];
            if (p == null) return at;           // not loaded yet; head for the record
            if (!announced[0]) {
                announced[0] = true;
                status("Found the " + p.name() + " — walking up to it");
            }
            // Recomputed each pass: the terrain heights the cave and shaft
            // geometry needs arrive late, and the answer improves as they do.
            Coord2d a = Portals.approach(gui, p);
            if (a != null) spot[0] = a;
            return (spot[0] != null) ? spot[0] : p.pos;
        });
        if (r == Steersman.Result.INTERRUPTED) throw new InterruptedException();

        Portals.Portal portal = found[0];
        if (portal == null) {
            // Never fall back to "nearest gob": that is how the bot ends up
            // opening a barrel next to the cave and waiting forever. If the walk
            // stopped short the gob may simply never have streamed in, which is
            // a fact about the walk and not about the doorway.
            if (r != Steersman.Result.ARRIVED) {
                status("Couldn't get near the recorded " + doorName(hop.from));
                return HopResult.NO_APPROACH;
            }
            // With what IS there. "Nothing found" and "something found under
            // another name" are different faults and only one of them is about
            // the doorway: a record written before a building was upgraded
            // names a resource that no longer exists, and the route is
            // otherwise perfectly good.
            StringBuilder saw = new StringBuilder();
            int seen = 0;
            for (Portals.Portal p : Portals.nearby(gui, at, SEARCH_RADIUS)) {
                seen++;
                if (saw.length() > 0) saw.append(", ");
                saw.append(p.name()).append(String.format(" %.0ft", p.pos.dist(at) / haven.MCache.tilesz.x));
                if (saw.length() > 120) { saw.append(", ..."); break; }
            }
            // Exactly where we were told, or roughly where we guessed?
            //
            // The single fact that separates the two explanations for standing
            // somewhere with no doorway in it, and neither is visible from the
            // outside. If the endpoint's grid was loaded, the spot was exact and
            // the record is simply wrong. If it was not, the position came from
            // the saved map's segment coordinates — and a segment merge shifts
            // those wholesale, so we may have walked confidently to ground the
            // doorway has never been near. Printed rather than guessed at,
            // because the fix is different in each case.
            boolean exact = world.exactly(hop.from);
            status("No " + doorName(hop.from) + " at the recorded spot ("
                   + (exact ? "grid loaded, so this spot is exact"
                            : "GRID NOT LOADED — the spot was inferred from the "
                              + "saved map and may be wrong") + ") — skipping "
                   + "this route. Portals in sight: "
                   + ((saw.length() == 0) ? "none" : saw.toString()));
            // Disproved, not merely failed — so strike it off for good.
            //
            // Only on all three counts: we arrived, the spot was exact, and
            // there was no doorway of ANY kind within the search radius. Seeing
            // a doorway under another name is the "building was upgraded" case,
            // where the route is fine and only the resource name is stale, and
            // deleting that would throw away a good route. An inferred spot
            // proves nothing at all about the doorway, only about the guess.
            //
            // Without this the record survives, is re-planned next run, and
            // costs the same two hundred tiles of walking every time.
            if (exact && seen == 0 && hop.via != null) {
                world.forget(hop.via);
            }
            return HopResult.NO_TRANSIT;
        }

        return goThrough(portal, hop.fromSeg, r);
    }

    /** Click a portal we are already standing at, and confirm we came out the
     *  other side. Separate from getting there, because both the planned route
     *  and the escape hatch end the same way. */
    private HopResult goThrough(Portals.Portal portal, long before,
                                Steersman.Result walk) throws InterruptedException {
        double away = Portals.tilesAway(gui, portal);
        if (away > CLICK_RANGE_TILES) {
            // With the reason. "Stopped short" describes the outcome and hides
            // the cause: a walk that never started, one that gave up, and one
            // that walked as far as it could all read the same.
            status(String.format("Couldn't get to the %s — stopped %.0f tiles short (%s)",
                                 portal.name(), away, walk));
            return HopResult.NO_APPROACH;
        }

        // Never click a straight-line move without checking the line.
        //
        // Everything up to here decides where to STAND; this is the only thing
        // that looks at what the click will actually do, which is hand the
        // server a straight run at the doorway from wherever the character
        // happens to be. A well-chosen approach spot is not the same guarantee:
        // the walk to it can stop short, it can be abandoned for the fallback,
        // and the load can settle across the line after we get there.
        if (!clearIn(portal)) {
            lineUp(portal);
            if (!clearIn(portal)) {
                Gob who = (gui.map == null) ? null : gui.map.player();
                status("Something is across the way into the " + portal.name()
                       + " — " + ((who == null) ? "?"
                                  : Portals.across(gui, portal, who.rc))
                       + "; portal gob " + portal.gobId + " at " + portal.pos);
                return HopResult.NO_APPROACH;
            }
        }

        status(String.format("Entering the %s (%.1f tiles off)...", portal.name(), away));
        Portals.use(gui, portal);

        // Confirmed by the segment actually changing — the only unambiguous
        // evidence that we're on the other side.
        long deadline = System.currentTimeMillis() + TRANSIT_TIMEOUT_MS;
        boolean nudged = false;
        while (System.currentTimeMillis() < deadline) {
            if (Thread.interrupted()) throw new InterruptedException();
            Thread.sleep(300);
            Long now = world.currentSegment();
            if (now != null && now.longValue() != before) {
                status("Through.");
                settle();                   // don't act on a half-loaded level
                return HopResult.THROUGH;
            }
            // Re-issue once mid-way: the first click can be eaten if the
            // character was still moving when it landed.
            if (!nudged && System.currentTimeMillis() > deadline - (TRANSIT_TIMEOUT_MS / 2)) {
                nudged = true;
                Portals.use(gui, portal);
            }
        }
        status("Clicked the " + portal.name() + " but stayed put");
        return HopResult.NO_TRANSIT;
    }

    /**
     * Shut in with no usable route: leave through whatever door is in here.
     *
     * The crossing graph only contains doorways somebody has already walked
     * through, so when it offers nothing reachable that is not a statement about
     * the world — it is a statement about what has been recorded. Meanwhile the
     * one thing that is certainly true of a sealed pocket is that any way out of
     * it is inside it, and the client can see every doorway gob around us
     * whether it has been recorded or not.
     *
     * So: take the nearest one we can actually walk to and haven't already used,
     * go through, and re-plan from wherever that puts us. It costs a wrong guess
     * or two in the worst case, and the passive recorder learns the crossing on
     * the way, so the same trip plans properly next time.
     */
    private boolean escape(Set<Long> tried) throws InterruptedException {
        Gob me = (gui.map == null) ? null : gui.map.player();
        Long seg = world.currentSegment();
        if (me == null || seg == null) return false;

        // The doorway we came out of is standing right next to us and is the
        // nearest one by a mile, so without this it is always the first thing
        // tried — straight back where we started, over and over.
        Coord2d back = (landedAt == null) ? null : world.resolve(landedAt);

        List<Portals.Portal> ways = Portals.nearby(gui, me.rc, ESCAPE_RADIUS);
        for (Portals.Portal p : ways) {
            if (Thread.interrupted()) throw new InterruptedException();
            if (tried.contains(p.gobId)) continue;
            if (back != null && p.pos.dist(back) <= BACK_DOOR_TILES * haven.MCache.tilesz.x)
                continue;
            // Never a building, and never a cellar under one.
            //
            // A house is a self-contained instance. Its one door is both the way
            // in and the only way out, and whatever floors it has lead only to
            // each other — so it cannot be on the way to anywhere. Walking into
            // one to get unstuck buys a smaller room to be stuck in, and the
            // rule that stops us going straight back out of a door we just came
            // through then keeps us there.
            //
            // Going in is only ever right when the destination is inside, and
            // that is a decision for the route graph, which knows which segment
            // the door leads to. It is never right as an escape.
            if (p.kind == Portals.Kind.HOUSE) continue;
            Coord2d spot = Portals.approach(gui, p);
            if (spot == null) spot = p.pos;
            // Shut in behind the same thing we are: no better than the route we
            // already gave up on.
            if (!steer.reachableNow(spot)) continue;

            tried.add(p.gobId);
            status("Shut in — trying the " + p.name() + " to get out");
            final Coord2d target = spot;
            steer.arriveTolTiles = APPROACH_TOL_TILES;
            Steersman.Result r = steer.walkTo(() -> target);
            if (r == Steersman.Result.INTERRUPTED) throw new InterruptedException();
            if (goThrough(p, seg, r) == HopResult.THROUGH) {
                landedAt = world.playerEndpoint();
                return true;
            }
        }
        return false;
    }

    private static String doorName(Crossings.Endpoint e) {
        if (e.res.isEmpty()) return "crossing";
        String n = e.res;
        int i = n.lastIndexOf('/');
        return (i < 0) ? n : n.substring(i + 1);
    }
}
