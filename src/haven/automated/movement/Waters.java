package haven.automated.movement;

import haven.Coord;
import haven.Coord2d;
import haven.GameUI;
import haven.Loading;
import haven.MCache;
import haven.Resource;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Reading the water itself: which tiles are which, and how to get from one to
 * another over them.
 *
 * {@link Terrain} classifies a tile <em>name</em>; this asks the map what the
 * name is and then answers geography questions about it — where the shore is,
 * which water is connected to which, whether a spot is safe to stop in. It is
 * the water counterpart of {@link Structures} and {@link Cliffs}: one place
 * that reads the map, so a bot never holds a copy of the rules.
 *
 * <h2>Connectivity is not distance</h2>
 *
 * Rivers, lakes and the sea are all water, and on the map they are frequently
 * a few tiles apart with a sandbank between them. The nearest water tile to a
 * point is therefore very often water a boat cannot reach without being
 * carried, and a bot that picks its next fishing spot by distance will spend
 * the afternoon rowing at a lake it is not on. Everything here that returns
 * somewhere to go is reached by a flood over sailable tiles, so what comes
 * back is water this boat can actually get to.
 *
 * <h2>Very deep ocean is a wall, not a cost</h2>
 *
 * {@code gfx/tiles/odeeper} breaks a hull quickly, and a broken hull in open
 * sea drowns the character in a game with no second life. So it is excluded
 * from every flood and every candidate here rather than merely penalised —
 * "expensive" is a thing a planner will pay when the alternative is long
 * enough, and there is no route worth that.
 */
public class Waters {
    private Waters() {}

    /** How far a scan will look before giving up, in tiles. Beyond this the
     *  map is generally not streamed in anyway. */
    public static final int DEFAULT_RADIUS = 60;
    /** Ceiling on a flood, so a bot on an ocean does not enumerate the ocean. */
    public static final int DEFAULT_FLOOD = 4_000;

    // ── Reading one tile ─────────────────────────────────────────────────────

    /** The tileset resource name at a tile, or null if it is not loaded. */
    public static String name(GameUI gui, Coord tc) {
        MCache mc = map(gui);
        if (mc == null) return null;
        try {
            Resource res = mc.tilesetr(mc.gettile(tc));
            return (res == null) ? null : res.name;
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static MCache map(GameUI gui) {
        if (gui == null || gui.map == null || gui.map.glob == null) return null;
        return gui.map.glob.map;
    }

    public static boolean water(GameUI gui, Coord tc)    { return Terrain.water(name(gui, tc)); }
    public static boolean sailable(GameUI gui, Coord tc) { return Terrain.sailable(name(gui, tc)); }
    public static boolean shallow(GameUI gui, Coord tc)  { return Terrain.shallow(name(gui, tc)); }
    public static boolean deep(GameUI gui, Coord tc)     { return Terrain.deepWater(name(gui, tc)); }
    public static boolean hull(GameUI gui, Coord tc)     { return Terrain.hullBreaking(name(gui, tc)); }
    public static boolean land(GameUI gui, Coord tc)     { return Terrain.land(name(gui, tc)); }

    /** Which tile a world point is on. */
    public static Coord tile(Coord2d w) { return w.floor(MCache.tilesz); }

    /** The middle of a tile, in world units. Always the middle: a click at a
     *  tile's corner is a click on whichever of four tiles rounding picks. */
    public static Coord2d centre(Coord tc) {
        return new Coord2d((tc.x + 0.5) * MCache.tilesz.x,
                           (tc.y + 0.5) * MCache.tilesz.y);
    }

    /** Which tile the character is standing on, or null. */
    public static Coord here(GameUI gui) {
        haven.Gob me = (gui == null || gui.map == null) ? null : gui.map.player();
        return (me == null) ? null : tile(me.rc);
    }

    // ── Safety ───────────────────────────────────────────────────────────────

    /**
     * Can anything that walks reach this tile?
     *
     * Deep water is a moat. Nothing on four legs swims out to a boat, so a
     * character sitting on deep water is safe from everything the danger
     * radius exists to run away from — and running away from it is strictly
     * worse than staying put, because the route out of danger has to cross the
     * shallows the animal is standing in.
     *
     * Shallow water is not a moat, and neither is deep water one tile from the
     * bank: the tile itself is the whole of the test only if what is beside it
     * is water too, so the ring is checked as well.
     */
    public static boolean unreachableByLand(GameUI gui, Coord tc) {
        if (tc == null || !deep(gui, tc)) return false;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dy == 0) continue;
                if (!deep(gui, tc.add(dx, dy))) return false;
            }
        }
        return true;
    }

    /**
     * Is this tile within reach of somewhere a boat may be left or picked up?
     *
     * The coracle script's rule, and it is the right one: what matters is not
     * whether the tile underfoot is deep but whether anything adjacent is
     * standable, because deep water and land frequently touch with no shallows
     * between them, and refusing to dismount there would refuse the commonest
     * landing there is.
     */
    public static boolean atEdge(GameUI gui, Coord tc) {
        if (tc == null) return false;
        if (!deep(gui, tc)) return true;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dy == 0) continue;
                Coord n = tc.add(dx, dy);
                if (land(gui, n) || shallow(gui, n)) return true;
            }
        }
        return false;
    }

    // ── Finding somewhere ────────────────────────────────────────────────────

    /**
     * The nearest tile satisfying a test, by rings outward.
     *
     * For questions that are genuinely about proximity rather than about
     * getting there — "is there any land near me at all". Where a boat has to
     * reach the answer, use {@link #flood} instead; see the class note.
     */
    public static Coord nearest(GameUI gui, Coord from, Predicate<Coord> want,
                                int radiusTiles) {
        if (from == null) return null;
        if (want.test(from)) return from;
        for (int r = 1; r <= radiusTiles; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dy = -r; dy <= r; dy++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != r) continue;
                    Coord c = from.add(dx, dy);
                    if (want.test(c)) return c;
                }
            }
        }
        return null;
    }

    /**
     * Every sailable tile connected to {@code from} over water, nearest first.
     *
     * The whole of the boat's world, in the order a boat would meet it. Bounded
     * by both a tile count and a radius, because the sea is bigger than any
     * useful answer and the map streams in as you go.
     */
    public static List<Coord> flood(GameUI gui, Coord from, int radiusTiles, int limit) {
        List<Coord> out = new ArrayList<>();
        if (from == null) return out;
        Set<Coord> seen = new HashSet<>();
        Deque<Coord> queue = new ArrayDeque<>();
        // The start may be the shore rather than the water — a character who
        // has just stepped out of the boat is standing on sand. Seed from
        // whatever water touches them instead of returning nothing.
        if (sailable(gui, from)) { queue.add(from); seen.add(from); }
        else {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    Coord n = from.add(dx, dy);
                    if (sailable(gui, n) && seen.add(n)) queue.add(n);
                }
            }
        }
        while (!queue.isEmpty() && out.size() < limit) {
            Coord c = queue.poll();
            out.add(c);
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (dx == 0 && dy == 0) continue;
                    Coord n = c.add(dx, dy);
                    if (Math.abs(n.x - from.x) > radiusTiles
                        || Math.abs(n.y - from.y) > radiusTiles) continue;
                    if (!seen.add(n)) continue;
                    if (sailable(gui, n)) queue.add(n);
                }
            }
        }
        return out;
    }

    public static List<Coord> flood(GameUI gui, Coord from) {
        return flood(gui, from, DEFAULT_RADIUS, DEFAULT_FLOOD);
    }

    /**
     * The nearest water tile the boat can reach that touches dry land.
     *
     * Where to head for to get out, and it is a water tile rather than a land
     * one on purpose: the boat has to be able to be there. Stepping ashore
     * from it is the server's business and it is one step.
     */
    public static Coord nearestShore(GameUI gui, Coord from, int radiusTiles) {
        for (Coord c : flood(gui, from, radiusTiles, DEFAULT_FLOOD)) {
            if (touchesLand(gui, c)) return c;
        }
        return null;
    }

    /** Dry ground beside a water tile — where the character stands once out. */
    public static Coord landBeside(GameUI gui, Coord waterTile) {
        if (waterTile == null) return null;
        for (int r = 1; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dy = -r; dy <= r; dy++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != r) continue;
                    Coord n = waterTile.add(dx, dy);
                    if (land(gui, n)) return n;
                }
            }
        }
        return null;
    }

    // ── Stepping out of a boat ───────────────────────────────────────────────

    /*
     * Getting out is a hop, not a walk.
     *
     * A ctrl+click while afloat does NOT take the character to the tile that
     * was clicked. It throws them roughly one tile out of the boat, in the
     * DIRECTION of the click, and stops there. So clicking a beach eight tiles
     * away does not put them on the beach — it puts them in the water eight
     * tiles short of it, swimming, which over deep water is a drowning.
     *
     * Everything below therefore reasons about the LANDING, never about the
     * click. The click only chooses a bearing.
     *
     * The hop distance is not published anywhere the client can read, so it is
     * a guess — and the honest way to be wrong about a guess that can kill the
     * character is to demand more ground than the guess needs. The corridor
     * tested runs from well inside a tile to well past two, and every sample
     * along it must be dry: that way the character lands on land whether the
     * real hop turns out to be three quarters of a tile or two.
     */

    /** Nearest the boat the character could come down. */
    public static double hopMinTiles = 0.75;
    /** Furthest. Generous on purpose — see above. */
    public static double hopMaxTiles = 2.25;
    /** Sampling along the corridor. Well under a tile, so a strip of water
     *  cannot fall between two samples. */
    public static double hopStepTiles = 0.25;
    /** How many directions out of the boat to consider. */
    public static int landingBearings = 32;
    /** How far past the corridor to keep looking, to prefer a beach over a
     *  one-tile sandbar with sea on the far side of it. */
    public static double landingDepthTiles = 4;

    /**
     * A direction out of {@code from} that is safe to hop in, or null.
     *
     * Safe means <em>every</em> point between {@link #hopMinTiles} and
     * {@link #hopMaxTiles} along it is dry land — not the endpoint, all of it.
     * Of the bearings that qualify, the one with the most land behind it wins,
     * so a wide beach is chosen over a spit the character would hop across.
     *
     * @return a unit vector, or null if there is nowhere safe to get out from
     *         here. Null is a real answer and the caller must treat it as one:
     *         the boat has to move, not the check relax.
     */
    public static Coord2d landingBearing(GameUI gui, Coord2d from) {
        if (from == null) return null;
        Coord2d best = null;
        double bestDepth = -1;
        for (int i = 0; i < landingBearings; i++) {
            Coord2d dir = Coord2d.sc((i * 2 * Math.PI) / landingBearings, 1);
            if (!dryRun(gui, from, dir, hopMinTiles, hopMaxTiles)) continue;
            double depth = 0;
            for (double d = hopMaxTiles; d <= hopMaxTiles + landingDepthTiles;
                 d += hopStepTiles) {
                if (!land(gui, tile(at(from, dir, d)))) break;
                depth += hopStepTiles;
            }
            if (depth > bestDepth) { bestDepth = depth; best = dir; }
        }
        return best;
    }

    /** Is the whole corridor from {@code min} to {@code max} tiles dry? */
    private static boolean dryRun(GameUI gui, Coord2d from, Coord2d dir,
                                  double min, double max) {
        for (double d = min; d <= max + 1e-9; d += hopStepTiles) {
            if (!land(gui, tile(at(from, dir, d)))) return false;
        }
        return true;
    }

    private static Coord2d at(Coord2d from, Coord2d dir, double tiles) {
        return from.add(dir.mul(tiles * MCache.tilesz.x));
    }

    /** A point along a bearing, in world units, for aiming a click. */
    public static Coord2d along(Coord2d from, Coord2d dir, double tiles) {
        return at(from, dir, tiles);
    }

    /**
     * The nearest water a boat can be left from.
     *
     * Not merely water that touches land — water with a safe landing corridor
     * out of it. Those differ: a water tile with a single tile of sand beside
     * it and sea beyond touches land and is not somewhere to get out.
     */
    public static Coord nearestLanding(GameUI gui, Coord from, int radiusTiles) {
        for (Coord c : flood(gui, from, radiusTiles, DEFAULT_FLOOD)) {
            if (!touchesLandOrthogonal(gui, c)) continue;
            if (landingBearing(gui, centre(c)) != null) return c;
        }
        return null;
    }

    /** The first few, so a caller that cannot reach one can try the next. */
    public static List<Coord> landings(GameUI gui, Coord from, int radiusTiles, int want) {
        List<Coord> out = new ArrayList<>();
        for (Coord c : flood(gui, from, radiusTiles, DEFAULT_FLOOD)) {
            // A full edge against the land, not a corner — see
            // touchesLandOrthogonal. Cheap, and it removes most of the
            // candidates that get walked to and then rejected.
            if (!touchesLandOrthogonal(gui, c)) continue;
            if (landingBearing(gui, centre(c)) == null) continue;
            out.add(c);
            if (out.size() >= want) break;
        }
        return out;
    }

    /** Why a spot is not somewhere to get out, for a log. */
    public static String landingReport(GameUI gui, Coord2d from) {
        if (from == null) return "nowhere";
        Coord2d dir = landingBearing(gui, from);
        if (dir != null) {
            Coord lands = tile(at(from, dir, hopMaxTiles));
            return String.format("landing bearing %.0f°, comes down on %s",
                                 Math.toDegrees(Math.atan2(dir.y, dir.x)),
                                 describe(gui, lands));
        }
        // Where each corridor fails, not what is at the far end of it.
        //
        // The ring alone was actively misleading: it sampled only hopMaxTiles,
        // so it printed the beach that IS out there and said nothing about the
        // two tiles of water in between — which is the whole reason the bearing
        // was rejected. "ring: deep deep ice ice ice" reads as "there is land in
        // three directions and it refused anyway".
        //
        // The corridor runs from hopMinTiles because the hop distance is
        // unknown, so the character may come down anywhere along it. What is
        // worth printing is the first distance at which it is not dry.
        StringBuilder b = new StringBuilder("no safe landing from ");
        b.append(describe(gui, tile(from)))
         .append("; corridor ").append(hopMinTiles).append("..")
         .append(hopMaxTiles).append(" tiles must be dry the whole way:");
        for (int i = 0; i < 8; i++) {
            double ang = (i * 2 * Math.PI) / 8;
            Coord2d d = Coord2d.sc(ang, 1);
            b.append(String.format(" %.0f°=", Math.toDegrees(ang)));
            double wetAt = -1;
            for (double t = hopMinTiles; t <= hopMaxTiles + 1e-9; t += hopStepTiles) {
                if (!land(gui, tile(at(from, d, t)))) { wetAt = t; break; }
            }
            if (wetAt < 0) {
                b.append("dry(").append(shortName(name(gui, tile(at(from, d, hopMaxTiles)))))
                 .append(')');
            } else {
                b.append(String.format("%s@%.2ft", shortName(name(gui, tile(at(from, d, wetAt)))),
                                       wetAt));
            }
        }
        return b.toString();
    }

    private static String shortName(String n) {
        return (n == null) ? "?" : n.substring(n.lastIndexOf('/') + 1);
    }

    /**
     * Land on one of the four sides, not merely at a corner.
     *
     * A corner touch is not a shore. Given
     *
     * <pre>
     *   water  LAND
     *   water  water
     * </pre>
     *
     * the top-left and bottom-right waters each have a full edge against the
     * land and are places a character can step out onto it. The bottom-left
     * meets it at a single point — a diagonal — and getting out there means
     * hopping across the corner, which puts the character in the water more
     * often than not. It passes {@link #touchesLand}, spends a walk to reach,
     * fails the corridor test on arrival, and the search moves to the next
     * candidate; several of those in a row is the boat wandering the shoreline.
     *
     * Used as a filter before the corridor test rather than instead of it. The
     * corridor is still the thing that decides; this just stops most of the
     * candidates that were always going to fail from being walked to first.
     */
    public static boolean touchesLandOrthogonal(GameUI gui, Coord tc) {
        return land(gui, tc.add(1, 0)) || land(gui, tc.add(-1, 0))
            || land(gui, tc.add(0, 1)) || land(gui, tc.add(0, -1));
    }

    public static boolean touchesLand(GameUI gui, Coord tc) {
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dy == 0) continue;
                if (land(gui, tc.add(dx, dy))) return true;
            }
        }
        return false;
    }

    /**
     * Somewhere inside a marked rectangle that a boat can be set down on.
     *
     * For a mark that names a launch spot. Prefers a tile touching dry land,
     * because that is one the character can stand beside to place the hull;
     * falls back to any sailable tile in the mark, because a mark drawn wholly
     * over open water is still a place to launch, just one to be walked to
     * differently.
     *
     * @param tiles the mark, already resolved on this level. Null if it is not.
     * @param from  where the character is, only to break ties.
     */
    public static Coord launchIn(GameUI gui, haven.Area tiles, Coord2d from) {
        if (tiles == null) return null;
        Coord best = null, any = null;
        double bestD = Double.MAX_VALUE, anyD = Double.MAX_VALUE;
        for (int y = tiles.ul.y; y < tiles.br.y; y++) {
            for (int x = tiles.ul.x; x < tiles.br.x; x++) {
                Coord c = new Coord(x, y);
                if (!sailable(gui, c)) continue;
                double d = (from == null) ? 0 : centre(c).dist(from);
                if (d < anyD) { anyD = d; any = c; }
                if (!touchesLand(gui, c)) continue;
                if (d < bestD) { bestD = d; best = c; }
            }
        }
        return (best != null) ? best : any;
    }

    /**
     * Dry ground inside a marked rectangle, nearest first.
     *
     * The mirror of {@link #launchIn}, and wanted just as often: a mark names
     * where something goes, and what is actually needed is a tile inside it
     * that can be stood on or set down on.
     */
    public static Coord landIn(GameUI gui, haven.Area tiles, Coord2d from) {
        if (tiles == null) return null;
        Coord best = null;
        double bestD = Double.MAX_VALUE;
        for (int y = tiles.ul.y; y < tiles.br.y; y++) {
            for (int x = tiles.ul.x; x < tiles.br.x; x++) {
                Coord c = new Coord(x, y);
                if (!land(gui, c)) continue;
                double d = (from == null) ? 0 : centre(c).dist(from);
                if (d < bestD) { bestD = d; best = c; }
            }
        }
        return best;
    }

    /**
     * Dry ground near a point, but not underfoot.
     *
     * The minimum is not fussiness. An object cannot be placed inside a hitbox,
     * the character's included, and the server refuses silently — which looks
     * exactly like a placement that never happened, and is a debugging session
     * away from "you were standing on it".
     */
    public static Coord dryGroundNear(GameUI gui, Coord from, int minTiles, int maxTiles) {
        return dryGroundNear(gui, from, minTiles, maxTiles, false);
    }

    /**
     * The same, optionally insisting the ground is level.
     *
     * Some things will not go down on a slope — a stockpile is one — and the
     * server refuses without saying so, which is indistinguishable from a
     * placement that never happened. Dry is therefore not always enough, and
     * "flat" is a separate question from "not a cliff": ground can be well short
     * of a cliff edge and still be a hillside. See {@link Cliffs#flat}.
     */
    public static Coord dryGroundNear(GameUI gui, Coord from, int minTiles,
                                      int maxTiles, boolean mustBeFlat) {
        if (from == null) return null;
        MCache mc = mapOf(gui);
        for (int r = Math.max(1, minTiles); r <= maxTiles; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dy = -r; dy <= r; dy++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != r) continue;
                    Coord c = from.add(dx, dy);
                    if (!land(gui, c)) continue;
                    if (mustBeFlat && !Cliffs.flat(mc, c)) continue;
                    return c;
                }
            }
        }
        return null;
    }

    /**
     * Somewhere to put a thing down: dry, level, and with nothing on it.
     *
     * The three conditions are separate and each was learned the same way — by
     * a placement being refused in silence, which is indistinguishable from a
     * placement that never happened.
     *
     * <b>Including the character.</b> You are an object standing on a tile, and
     * the tile you are standing on is not empty. That sounds too obvious to
     * write down and it is exactly what went wrong: a caller walked to the spot
     * it had chosen — reasoning that the placement click needs to reach it —
     * and then tried to place at its own feet. It does not need to. The click
     * autowalks the character there, so what it needs is a clear line, not
     * proximity, and arriving first is the one way to guarantee failure. So the
     * player's own gob is left IN the obstacle field here rather than skipped
     * the way routing skips it.
     */
    public static Coord clearGroundNear(GameUI gui, Coord from, int minTiles,
                                        int maxTiles, boolean mustBeFlat) {
        return clearGroundNear(gui, from, minTiles, maxTiles, mustBeFlat, null);
    }

    /**
     * The same, ignoring things that must not count as being in the way.
     *
     * Two of those, and both make every candidate fail when they are left in:
     *
     * <ul>
     *   <li><b>Whatever we are carrying.</b> A shouldered load stands exactly
     *       where we do, so the line to anywhere starts inside it. Handled
     *       here rather than by the caller, since it is true of every caller.</li>
     *   <li><b>The thing we are trying to stand beside.</b> Looking for ground
     *       next to a stockpile means looking at tiles the stockpile is in front
     *       of — so the pile blocks the line to its own surroundings, and a ring
     *       of perfectly clear tiles comes back with nothing usable in it. The
     *       caller names it, because only the caller knows what the site is
     *       <em>for</em>.</li>
     * </ul>
     */
    public static Coord clearGroundNear(GameUI gui, Coord from, int minTiles,
                                        int maxTiles, boolean mustBeFlat,
                                        Set<Long> alsoIgnore) {
        return clearGroundNear(gui, from, minTiles, maxTiles, mustBeFlat, alsoIgnore,
                               MCache.tilesz.x / 2);
    }

    /**
     * The same, for a thing of a given size.
     *
     * Half a tile is right for a stockpile and nowhere near right for a boat.
     * Testing every site at the same token radius finds ground that is clear
     * for something small and then refuses the placement, silently, because the
     * hull does not fit — which reads as "the ghost would not go down" with no
     * indication that the site was the problem.
     *
     * The radius comes from the object's own collision box, never from a guess.
     */
    public static Coord clearGroundNear(GameUI gui, Coord from, int minTiles,
                                        int maxTiles, boolean mustBeFlat,
                                        Set<Long> alsoIgnore, double needRadius) {
        return clearGroundNear(gui, from, minTiles, maxTiles, mustBeFlat, alsoIgnore,
                               needRadius, null);
    }

    /**
     * The same, with a further test of the caller's own.
     *
     * Because "somewhere to put it" is often only half the requirement. A
     * wheelbarrow has to be set down somewhere it can then be PUSHED to the
     * stockpile, and pushing is a straight run at the barrow's own width — so a
     * site with a tree between it and the pile is a site the barrow can be
     * placed on and never moved from. The site search cannot know that; the
     * caller can.
     */
    public static Coord clearGroundNear(GameUI gui, Coord from, int minTiles,
                                        int maxTiles, boolean mustBeFlat,
                                        Set<Long> alsoIgnore, double needRadius,
                                        Predicate<Coord> also) {
        if (from == null) return null;
        MCache mc = mapOf(gui);
        Coord2d me = playerAt(gui);
        Obstacles.Field field = null;
        try {
            Set<Long> skip = new HashSet<>();
            if (alsoIgnore != null) skip.addAll(alsoIgnore);
            skip.addAll(MoveProfile.shouldered(gui, playerGob(gui)));
            // The player is left OUT of the field too, because the line to the
            // site is measured from inside their own hitbox and would be
            // blocked by it at the first step. Not standing on the site is
            // covered by minTiles instead.
            field = Obstacles.index(Obstacles.near(
                haven.Utils.getAllGobs(gui), centre(from),
                (maxTiles + 4) * MCache.tilesz.x,
                (gui == null || gui.map == null) ? -1 : gui.map.plgob, skip));
        } catch (RuntimeException e) {
        }
        double half = MCache.tilesz.x / 2;
        for (int r = Math.max(1, minTiles); r <= maxTiles; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dy = -r; dy <= r; dy++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != r) continue;
                    Coord c = from.add(dx, dy);
                    if (!land(gui, c)) continue;
                    if (mustBeFlat && !Cliffs.flat(mc, c)) continue;
                    Coord2d at = centre(c);
                    if (field != null && !field.ptClear(at, Math.max(half, needRadius)))
                        continue;
                    if (also != null && !also.test(c)) continue;
                    // Nothing about line of sight from here.
                    //
                    // The placement click is a straight run, so a clear line IS
                    // needed — but from wherever the character ends up standing,
                    // not from wherever they happen to be when the site is
                    // chosen. Demanding it here threw away every tile round a
                    // stockpile because one tree stood between us and them, when
                    // the walker could have routed past it in two steps.
                    //
                    // Choosing the site and getting into position are separate
                    // jobs. This one picks ground; Approach.toSpot walks to
                    // somewhere with a line to it.
                    return c;
                }
            }
        }
        return null;
    }

    /**
     * Every nearby tile with the reason it was rejected.
     *
     * Four conditions have to hold at once and a bare "nowhere clear and flat"
     * says which of them nobody knows. Printing the relief alone was worse than
     * nothing: it showed several tiles at 0.00 next to a message claiming there
     * was no flat ground, which reads as the check being broken when the check
     * was refusing them for a different reason entirely.
     */
    public static String siteReport(GameUI gui, Coord from, int maxTiles,
                                    boolean mustBeFlat, Set<Long> alsoIgnore) {
        if (from == null) return "nowhere";
        MCache mc = mapOf(gui);
        Coord2d me = playerAt(gui);
        Obstacles.Field field = null;
        try {
            Set<Long> skip = new HashSet<>();
            if (alsoIgnore != null) skip.addAll(alsoIgnore);
            skip.addAll(MoveProfile.shouldered(gui, playerGob(gui)));
            field = Obstacles.index(Obstacles.near(
                haven.Utils.getAllGobs(gui), centre(from),
                (maxTiles + 4) * MCache.tilesz.x,
                (gui == null || gui.map == null) ? -1 : gui.map.plgob, skip));
        } catch (RuntimeException e) {
        }
        double half = MCache.tilesz.x / 2;
        StringBuilder b = new StringBuilder("sites within " + maxTiles + " tiles of "
                                            + from.x + "," + from.y + ":");
        int shown = 0;
        for (int r = 1; r <= maxTiles && shown < 12; r++) {
            for (int dx = -r; dx <= r && shown < 12; dx++) {
                for (int dy = -r; dy <= r && shown < 12; dy++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != r) continue;
                    Coord c = from.add(dx, dy);
                    String why;
                    Coord2d at = centre(c);
                    if (!land(gui, c)) why = "wet";
                    else if (mustBeFlat && !Cliffs.flat(mc, c))
                        why = String.format("slope %.2f", Cliffs.relief(mc, c));
                    else if (field != null && !field.ptClear(at, half)) why = "occupied";
                    else why = "OK";
                    b.append(' ').append(c.x).append(',').append(c.y)
                     .append('=').append(why);
                    shown++;
                }
            }
        }
        return (shown == 0) ? (b + " none") : b.toString();
    }

    private static haven.Gob playerGob(GameUI gui) {
        try {
            return (gui == null || gui.map == null) ? null : gui.map.player();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Coord2d playerAt(GameUI gui) {
        try {
            haven.Gob me = (gui == null || gui.map == null) ? null : gui.map.player();
            return (me == null) ? null : me.rc;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Why nothing flat was found nearby, for a log. */
    public static String reliefReport(GameUI gui, Coord from, int maxTiles) {
        if (from == null) return "nowhere";
        MCache mc = mapOf(gui);
        StringBuilder b = new StringBuilder("ground within " + maxTiles
                                            + " tiles (relief, flat<=" + Cliffs.flatTolerance + "):");
        int shown = 0;
        for (int r = 1; r <= maxTiles && shown < 8; r++) {
            for (int dx = -r; dx <= r && shown < 8; dx++) {
                for (int dy = -r; dy <= r && shown < 8; dy++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != r) continue;
                    Coord c = from.add(dx, dy);
                    if (!land(gui, c)) continue;
                    b.append(String.format(" %d,%d=%.2f", c.x, c.y, Cliffs.relief(mc, c)));
                    shown++;
                }
            }
        }
        return (shown == 0) ? (b + " none dry") : b.toString();
    }

    private static MCache mapOf(GameUI gui) {
        try {
            return (gui == null || gui.map == null) ? null : gui.map.glob.map;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The nearest place a boat can be put in the water, from dry land.
     *
     * The mirror of {@link #nearestShore}: a water tile adjacent to where we
     * are standing, shallow for preference because that is where a hull can be
     * set down, and reachable on foot because we have to walk to it.
     */
    public static Coord nearestLaunch(GameUI gui, Coord from, int radiusTiles) {
        Coord shallowest = nearest(gui, from, c -> shallow(gui, c), radiusTiles);
        if (shallowest != null) return shallowest;
        return nearest(gui, from, c -> sailable(gui, c), radiusTiles);
    }

    /** A one-line reading of the ground underfoot, for a debug panel. */
    public static String describe(GameUI gui, Coord tc) {
        if (tc == null) return "nowhere";
        String n = name(gui, tc);
        if (n == null) return tc.x + "," + tc.y + " (not loaded)";
        String what = Terrain.hullBreaking(n) ? "VERY DEEP"
            : Terrain.deepWater(n) ? "deep"
            : Terrain.shallow(n) ? "shallow"
            : Terrain.blocked(n) ? "blocked" : "land";
        return tc.x + "," + tc.y + " " + n.substring(n.lastIndexOf('/') + 1)
            + " (" + what + ")";
    }
}
