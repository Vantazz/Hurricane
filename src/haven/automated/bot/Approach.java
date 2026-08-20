package haven.automated.bot;

import haven.Coord2d;
import haven.GameUI;
import haven.Gob;
import haven.MCache;
import haven.Utils;
import haven.automated.movement.MoveProfile;
import haven.automated.movement.Obstacles;
import haven.automated.movement.Steersman;

import java.util.ArrayList;
import java.util.List;

/**
 * Standing somewhere a click will actually work.
 *
 * A click on an object is not a routing request. The server walks the character
 * at it <b>in a straight line from wherever they stand</b>, through anything in
 * between. So being near it is not the requirement; having an empty line to it
 * is. An arrival tolerance drops you somewhere on a circle, and over much of
 * that circle the object's neighbours are on the line — the character sets off,
 * catches a shoulder, stops short, and the cupboard never opens.
 *
 * This is the same check {@code Portals.approach} and {@code Portals.runClear}
 * have always done before clicking a doorway, which is why doors work. It is
 * not a portal problem; it is the problem for every click.
 *
 * <h2>It must be bounded</h2>
 *
 * Candidates a fraction of a tile apart, each walked to and each rejected, is a
 * machine for pinning a character in place and dragging them back if they move.
 * That is what an earlier version of this did. Six attempts, then give up and
 * say so — a spot that is not among the first few is not going to be found by
 * trying forty more a hand's breadth away.
 */
public class Approach {
    /** How many bearings around a target to consider. */
    private static final int BEARINGS = 24;
    /** How far out to look, in tiles. */
    private static final double MAX_TILES = 6;
    /** Spacing of the rings. */
    private static final double STEP = MCache.tilesz.x / 2;
    /** How many walks are worth attempting. */
    private static final int MAX_WALKS = 6;
    /** Arrival tolerance every approach here walks to. Named because the
     *  candidate rings have to be planned inside it — see Approach.within. */
    private static final double ARRIVE_TOL = 0.8;
    /** Everything within this many tiles counts as possibly in the way. */
    private static final double SIGHT_TILES = 30;

    /**
     * Walk somewhere with a clear straight run at {@code target}.
     *
     * @return true if the character is standing somewhere it can be clicked
     *         from, including the case where it already was.
     */
    public static boolean to(GameUI gui, Steersman steer, Gob target,
                             java.util.function.Consumer<String> status)
            throws InterruptedException {
        return to(gui, steer, target, status, null);
    }

    public static boolean to(GameUI gui, Steersman steer, Gob target,
                             java.util.function.Consumer<String> status,
                             java.util.function.Consumer<String> trace)
            throws InterruptedException {
        if (gui == null || steer == null || target == null) return false;
        Coord2d spot = target.rc;

        // Nothing walks with an action armed.
        //
        // The armed cursor eats map clicks, so every step the walker issues is
        // read as "do it here" and the character does not move. Put here as
        // well as in Bot.walkTo because these drive the Steersman DIRECTLY —
        // walkBeside and walkInSight never pass through it, which is why the
        // walk to shore after a catch still stalled with the fish action up.
        Act.clearCursor(gui);


        // Afloat, half the candidates are on the beach.
        //
        // The rings below are geometry: they know about hitboxes and lines of
        // sight and nothing at all about what the ground is. On foot that is
        // right, because a character can stand almost anywhere. In a boat it is
        // not — most of the circle around something on a shoreline is dry land,
        // the walker refuses every one of those, and six refusals is the whole
        // budget spent before a single water-side candidate is tried.
        //
        // Read from the walker's own profile so the two cannot disagree about
        // which mode we are in. On foot this is false and nothing below changes.
        MoveProfile profile = MoveProfile.ON_FOOT;
        try {
            profile = MoveProfile.detect(gui);
        } catch (RuntimeException e) {
        }
        final boolean floating = profile.afloat;
        final MCache mc = (gui.map == null || gui.map.glob == null)
            ? null : gui.map.glob.map;

        // Everything that could be in the way — minus the target, which is what
        // we are trying to reach, and minus whatever travels with us.
        //
        // That second exclusion is the walker's own list and it matters most
        // afloat: the boat is a large solid thing sitting exactly where the
        // character is, so leaving it in makes every candidate around us fail
        // the clearance test and the answer comes back "nowhere to stand to
        // reach that" from the middle of open water. Same for a shouldered
        // load, for the same reason.
        java.util.Set<Long> skip = new java.util.HashSet<>(profile.ignore);
        skip.addAll(steer.carried);
        skip.add(target.id);
        java.util.List<Gob> all = Utils.getAllGobs(gui);
        // And whatever carries collision geometry without stopping anything.
        // The same question the planner asks, so a spot this accepts is a spot
        // the walk can reach — the two disagreeing is a clear line to somewhere
        // the walker will not go.
        for (Gob g : all) {
            try {
                haven.Resource res = g.getres();
                if (res != null && !profile.solid(res.name)) skip.add(g.id);
            } catch (RuntimeException e) {
            }
        }
        List<Obstacles.Poly> around = Obstacles.near(
            all, spot, SIGHT_TILES * MCache.tilesz.x,
            (gui.map == null) ? -1 : gui.map.plgob, skip);
        Obstacles.Field field = Obstacles.index(around);

        Obstacles.Box box = Obstacles.boxOf(target);
        double half = (box == null) ? MCache.tilesz.x
                                    : Math.max(box.half.x, box.half.y);
        // Two different measurements of the same body, and they are not
        // interchangeable.
        //
        // What has to FIT somewhere is the narrow dimension — that is what the
        // clearance tests below ask about, and charging a boat its length there
        // refuses every candidate on a shoreline. What has to STAND CLEAR of the
        // target is the long one, because the far end of the hull is still part
        // of us: a stand-off measured at the beam leaves the bow in the thing
        // being approached.
        // The body that hits OBJECTS, which is what this field is made of.
        // Afloat that is the hull, not the character: the boat rides onto
        // the shore but still bumps the tree standing on it.
        final double body = Math.max(MoveProfile.FOOT_RADIUS, profile.obstacleRadius);
        final double reach = Math.max(body, profile.extent);
        double from = half + reach;

        // Already fine? Then nothing moves. Checked generously, because being
        // sent between two spots that are both good is worse than either.
        Coord2d stood = here(gui);
        if (trace != null)
            // In TILES, and said so.
            //
            // These are world units, and a world unit is a eleventh of a tile —
            // so "I am 27.3 away" reads as twenty-seven tiles and means two and
            // a half. Anyone reading this log to work out why a bot interacted
            // from across a field is being told it did, when it was standing
            // next to the thing. Numbers with no unit on them are worse than no
            // numbers.
            trace.accept(String.format("Approach: target half %.1ft, stand-off "
                                       + "%.1ft (body %.1ft, reach %.1ft), I am "
                                       + "%.1ft away",
                                       half / MCache.tilesz.x, from / MCache.tilesz.x,
                                       body / MCache.tilesz.x, reach / MCache.tilesz.x,
                                       (stood == null) ? -1
                                           : stood.dist(spot) / MCache.tilesz.x));
        if (stood != null && stood.dist(spot) <= from + (2 * MCache.tilesz.x)
            && open(field, stood, spot, half, body)) {
            if (trace != null) trace.accept("Approach: already have a clear line -- not moving");
            return true;
        }

        double lead = (stood == null) ? 0
            : Math.atan2(stood.y - spot.y, stood.x - spot.x);

        int tried = 0, blocked = 0, noLine = 0, noWalk = 0, walks = 0;
        outer:
        for (double r = from; r <= from + (MAX_TILES * MCache.tilesz.x); r += STEP) {
            for (int i = 0; i < BEARINGS; i++) {
                // Fanned out from the side we are already on, so the shortest
                // walk is tried before the tidiest one.
                double ang = lead + (((i + 1) / 2) * ((2 * Math.PI) / BEARINGS)
                                     * (((i % 2) == 0) ? 1 : -1));
                Coord2d cand = spot.add(Coord2d.sc(ang, r));
                tried++;

                if (floating && !sailable(mc, cand)) { blocked++; continue; }
                // Tested at the width of the body that has to fit there.
                if (!field.ptClear(cand, body)) { blocked++; continue; }
                if (!open(field, cand, spot, half, body)) { noLine++; continue; }

                if (walks >= MAX_WALKS) {
                    if (trace != null) trace.accept("Approach: hit the walk cap");
                    break outer;
                }
                walks++;

                final Coord2d go = cand;
                steer.arriveTolTiles = ARRIVE_TOL;
                Steersman.Result res = steer.walkTo(() -> go);
                if (res == Steersman.Result.INTERRUPTED) throw new InterruptedException();
                if (trace != null)
                    trace.accept("Approach: walk to " + go.floor(MCache.tilesz)
                                 + " -> " + res);
                if (res != Steersman.Result.ARRIVED) { noWalk++; continue; }
                // Arriving is the answer. This candidate passed the same test
                // before we set off; re-asking it from wherever the walk
                // actually stopped, against a field built before any walking,
                // only ever produced the churn described above.
                return true;
            }
        }
        if (status != null) {
            status.accept(String.format(
                "Nowhere to stand to reach that (%d tried, %d blocked, %d no line, "
                + "%d unwalkable).", tried, blocked, noLine, noWalk));
        }
        return false;
    }

    /**
     * Get within range of a spot with a clear line to it, and stop there.
     *
     * For actions that reach — casting at water, throwing, anything with a
     * range rather than a contact. The distinction from {@link #toSpot} is the
     * bound that matters: that one has a MINIMUM (do not stand on the site);
     * this has a MAXIMUM (be near enough to act) and no minimum at all, since
     * being closer never hurts.
     *
     * It stops the moment both conditions hold. Walking to a fixed tolerance
     * around the target — which is what a plain {@code walkTo} does — ignores
     * the line entirely, so the character arrives, finds the shot blocked, and
     * shuffles again from there. Every one of those shuffles is a round trip.
     *
     * Candidates are ordered by how far WE have to walk, not by how near the
     * target they are: the job is to act, and the nearest workable position is
     * the cheapest one.
     */
    public static boolean within(GameUI gui, Steersman steer, Coord2d spot,
                                 double maxTiles,
                                 java.util.function.Consumer<String> status,
                                 java.util.function.Consumer<String> trace)
            throws InterruptedException {
        if (gui == null || steer == null || spot == null) return false;

        // Nothing walks with an action armed.
        //
        // The armed cursor eats map clicks, so every step the walker issues is
        // read as "do it here" and the character does not move. Put here as
        // well as in Bot.walkTo because these drive the Steersman DIRECTLY —
        // walkBeside and walkInSight never pass through it, which is why the
        // walk to shore after a catch still stalled with the fish action up.
        Act.clearCursor(gui);

        MoveProfile profile = MoveProfile.ON_FOOT;
        try {
            profile = MoveProfile.detect(gui);
        } catch (RuntimeException e) {
        }
        final boolean floating = profile.afloat;
        final MCache mc = (gui.map == null || gui.map.glob == null)
            ? null : gui.map.glob.map;

        java.util.Set<Long> skip = new java.util.HashSet<>(profile.ignore);
        skip.addAll(steer.carried);
        List<Obstacles.Poly> around = Obstacles.near(
            Utils.getAllGobs(gui), spot, SIGHT_TILES * MCache.tilesz.x,
            (gui.map == null) ? -1 : gui.map.plgob, skip);
        Obstacles.Field field = Obstacles.index(around);

        // The body that hits OBJECTS, which is what this field is made of.
        // Afloat that is the hull, not the character: the boat rides onto
        // the shore but still bumps the tree standing on it.
        final double body = Math.max(MoveProfile.FOOT_RADIUS, profile.obstacleRadius);
        final double reach = maxTiles * MCache.tilesz.x;

        Coord2d stood = here(gui);
        if (stood != null && stood.dist(spot) <= reach
            && field.segClearOf(stood, spot, body)) {
            if (trace != null)
                trace.accept(String.format("Approach.within: already in range (%.1f tiles) "
                                           + "with a clear line -- not moving",
                                           stood.dist(spot) / MCache.tilesz.x));
            return true;
        }

        // Everywhere inside the reach that can see it, nearest to us first.
        //
        // Planned well INSIDE the limit, not up to it. The walk lands within
        // its arrival tolerance of the mark, so a candidate chosen at the very
        // edge of the reach is one the character routinely stops just outside —
        // and the check after arriving then rejects the spot it was just sent
        // to and sends it somewhere else. That is the flip-flop: two walks per
        // cast, both of them "ARRIVED".
        final double plan = reach - (ARRIVE_TOL * MCache.tilesz.x)
                                  - (MCache.tilesz.x / 2);
        List<Coord2d> cands = new ArrayList<>();
        for (double r = Math.max(plan, MCache.tilesz.x / 2);
             r >= MCache.tilesz.x / 2; r -= STEP) {
            for (int i = 0; i < BEARINGS; i++) {
                Coord2d cand = spot.add(Coord2d.sc((i * 2 * Math.PI) / BEARINGS, r));
                if (floating && !sailable(mc, cand)) continue;
                if (!field.ptClear(cand, body)) continue;
                if (!field.segClearOf(cand, spot, body)) continue;
                cands.add(cand);
            }
        }
        if (stood != null) {
            final Coord2d from = stood;
            cands.sort((a, b) -> Double.compare(from.dist(a), from.dist(b)));
        }

        int walks = 0;
        for (Coord2d cand : cands) {
            if (walks >= MAX_WALKS) break;
            walks++;
            final Coord2d go = cand;
            steer.arriveTolTiles = ARRIVE_TOL;
            Steersman.Result res = steer.walkTo(() -> go);
            if (res == Steersman.Result.INTERRUPTED) throw new InterruptedException();
            if (trace != null)
                trace.accept("Approach.within: walk to " + go.floor(MCache.tilesz)
                             + " -> " + res);
            if (res != Steersman.Result.ARRIVED) continue;
            // Judged from where we actually stopped, since that is where the
            // action will be issued from.
            Coord2d now = here(gui);
            if (now != null && now.dist(spot) <= reach
                && field.segClearOf(now, spot, body))
                return true;
        }
        if (status != null)
            status.accept("Couldn't get within " + (int) maxTiles + " tiles of "
                          + spot.floor(MCache.tilesz) + " with a clear line to it.");
        return false;
    }

    /**
     * Stand beside a spot on the ground, never on it.
     *
     * For placing things. The placement click walks the character to the site
     * with no routing, so a clear line to it is required — but a clear line
     * from *wherever we happen to be standing* is the wrong thing to demand,
     * because the walker can route around whatever is in the way. Choosing
     * sites by line of sight from the current position rejects perfectly good
     * ground for the sake of one tree.
     *
     * So this is the same ring search as {@link #to}, aimed at a point rather
     * than an object: walk somewhere that has a clear line to the site, and let
     * the framework work out how to get there. What comes back is a position the
     * placement can be issued from.
     *
     * <b>It will not stop on the spot.</b> Candidates start at {@code standOff}
     * and the early "already fine" test insists on that distance too — because
     * arriving at the site is the one outcome that guarantees the placement
     * fails, the site then having a person standing on it.
     */
    public static boolean toSpot(GameUI gui, Steersman steer, Coord2d spot,
                                 double standOff,
                                 java.util.function.Consumer<String> status,
                                 java.util.function.Consumer<String> trace)
            throws InterruptedException {
        if (gui == null || steer == null || spot == null) return false;

        // Nothing walks with an action armed.
        //
        // The armed cursor eats map clicks, so every step the walker issues is
        // read as "do it here" and the character does not move. Put here as
        // well as in Bot.walkTo because these drive the Steersman DIRECTLY —
        // walkBeside and walkInSight never pass through it, which is why the
        // walk to shore after a catch still stalled with the fish action up.
        Act.clearCursor(gui);

        MoveProfile profile = MoveProfile.ON_FOOT;
        try {
            profile = MoveProfile.detect(gui);
        } catch (RuntimeException e) {
        }
        java.util.Set<Long> skip = new java.util.HashSet<>(profile.ignore);
        skip.addAll(steer.carried);
        List<Obstacles.Poly> around = Obstacles.near(
            Utils.getAllGobs(gui), spot, SIGHT_TILES * MCache.tilesz.x,
            (gui.map == null) ? -1 : gui.map.plgob, skip);
        Obstacles.Field field = Obstacles.index(around);

        // The body that hits OBJECTS, which is what this field is made of.
        // Afloat that is the hull, not the character: the boat rides onto
        // the shore but still bumps the tree standing on it.
        final double body = Math.max(MoveProfile.FOOT_RADIUS, profile.obstacleRadius);
        double from = Math.max(standOff, body + 1);

        Coord2d stood = here(gui);
        if (trace != null)
            trace.accept(String.format("Approach.toSpot %s: stand-off %.1f, I am %.1f away",
                                       spot.floor(MCache.tilesz), from,
                                       (stood == null) ? -1 : stood.dist(spot)));
        // Far enough away AND with a line to it. The lower bound is the point:
        // standing on the site is not "already fine", it is the failure.
        if (stood != null && stood.dist(spot) >= from
            && stood.dist(spot) <= from + (3 * MCache.tilesz.x)
            && field.segClearOf(stood, spot, body)) {
            if (trace != null) trace.accept("Approach.toSpot: already beside it");
            return true;
        }

        double lead = (stood == null) ? 0
            : Math.atan2(stood.y - spot.y, stood.x - spot.x);
        int walks = 0;
        for (double r = from; r <= from + (MAX_TILES * MCache.tilesz.x); r += STEP) {
            for (int i = 0; i < BEARINGS; i++) {
                double ang = lead + (((i + 1) / 2) * ((2 * Math.PI) / BEARINGS)
                                     * (((i % 2) == 0) ? 1 : -1));
                Coord2d cand = spot.add(Coord2d.sc(ang, r));
                if (!field.ptClear(cand, body)) continue;
                if (!field.segClearOf(cand, spot, body)) continue;
                if (walks >= MAX_WALKS) {
                    if (trace != null) trace.accept("Approach.toSpot: hit the walk cap");
                    if (status != null)
                        status.accept("Couldn't find anywhere to stand beside that spot.");
                    return false;
                }
                walks++;
                final Coord2d go = cand;
                steer.arriveTolTiles = ARRIVE_TOL;
                Steersman.Result res = steer.walkTo(() -> go);
                if (res == Steersman.Result.INTERRUPTED) throw new InterruptedException();
                if (trace != null)
                    trace.accept("Approach.toSpot: walk to " + go.floor(MCache.tilesz)
                                 + " -> " + res);
                if (res == Steersman.Result.ARRIVED) return true;
            }
        }
        if (status != null)
            status.accept("Nowhere to stand beside " + spot.floor(MCache.tilesz) + ".");
        return false;
    }

    /**
     * Is the line from here to the target clear?
     *
     * Stops short of the target by its own half-extent — the last stretch is the
     * object being reached and is solid by definition, and a line drawn into it
     * would report every approach blocked from every direction. Tested at body
     * width, not as a ray: a point fits through gaps a character does not, and a
     * spot that only passes a point test is one the walk stops just short of.
     */
    private static boolean open(Obstacles.Field field, Coord2d from, Coord2d to,
                                double stopShort, double body) {
        Coord2d d = to.sub(from);
        double len = d.abs();
        if (len <= stopShort) return true;
        Coord2d end = from.add(d.mul((len - stopShort) / len));
        return field.segClearOf(from, end, body);
    }

    /** Water a hull may sit on. Unknown ground is not, since a candidate on
     *  unstreamed map is one the walker cannot route to either. */
    private static boolean sailable(MCache mc, Coord2d at) {
        if (mc == null) return true;
        try {
            haven.Resource res = mc.tilesetr(mc.gettile(at.floor(MCache.tilesz)));
            return res != null
                && haven.automated.movement.Terrain.sailable(res.name);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static Coord2d here(GameUI gui) {
        Gob me = (gui.map == null) ? null : gui.map.player();
        return (me == null) ? null : me.rc;
    }
}
