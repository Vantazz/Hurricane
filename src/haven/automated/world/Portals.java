package haven.automated.world;

import haven.Coord;
import haven.Coord2d;
import haven.GameUI;
import haven.Gob;
import haven.Loading;
import haven.MCache;
import haven.Resource;
import haven.Utils;
import haven.automated.InteractWithNearestObject;
import haven.automated.movement.Obstacles;

import java.util.ArrayList;
import java.util.List;

import static haven.OCache.posres;

/**
 * Finding and using the things that move you between levels.
 *
 * Identification is POSITIVE — a gob has to be a recognised cave mouth, mine
 * hole, ladder or building door to qualify. The obvious shortcut of "whatever
 * gob is nearest the recorded spot" is actively harmful: portals tend to have
 * clutter around them, so the bot would walk to a barrel next to the cave,
 * right-click it, open its inventory, and then sit waiting for a level change
 * that was never going to happen.
 *
 * The resource lists come from {@link InteractWithNearestObject}, which already
 * carries this knowledge for the manual click-nearest hotkey — including the
 * per-building door offsets and mesh ids, which matter because a house is
 * entered by clicking a particular part of the building rather than the
 * building itself.
 */
public class Portals {
    private static final double TILE = MCache.tilesz.x;
    /** How far in front of a cave mouth to stand. Far enough to be off the
     *  cliff face, near enough that the server's own last step is a straight
     *  line of a couple of tiles. */
    private static final double CAVE_FRONT_TILES = 2.0;
    /** Sampled just outside the mouth to confirm which axis end is the entrance
     *  shelf rather than the roof above it. */
    private static final double CAVE_PROBE_TILES = 1.0;
    /** Ground height wobbles across a shelf; this much is still "the same level". */
    private static final double CAVE_Z_TOLERANCE = 5.0;
    /** Radii tried around a portal, nearest first, until one has a clear run in. */
    private static final double[] APPROACH_RINGS = {1.0, 1.5, 2.0, 2.5};
    /** How many directions each ring is sampled at. */
    private static final int RING_DIRS = 16;
    /** How far around a portal to gather obstacles when testing the final run. */
    private static final double RUN_FIELD_TILES = 12.0;
    /** Where to stand beside a mine hole or ladder. */
    private static final double SHAFT_SIDE_TILES = 1.5;

    /** What kind of thing this is, which decides how it must be walked up to. */
    public enum Kind {
        /** A building entered at a door on its footprint. */
        HOUSE,
        /** A mine hole or ladder: a hole in otherwise open floor. */
        SHAFT,
        /** A cave mouth set into a cliff face, open from one side only. */
        CAVE
    }

    /** A clickable way through, resolved to exactly what the click needs. */
    public static final class Portal {
        /** World position of the doorway itself (not necessarily the gob centre). */
        public final Coord2d pos;
        /** The gob's own centre, which for a cave is inside the cliff. */
        public final Coord2d gobPos;
        /** The gob's facing, which for a cave gives the axis it opens along. */
        public final double angle;
        public final long gobId;
        /** Mesh id to click, or -1 for the whole gob. */
        public final int meshId;
        public final String res;
        public final Kind kind;

        Portal(Coord2d pos, Coord2d gobPos, double angle, long gobId, int meshId,
               String res, Kind kind) {
            this.pos = pos; this.gobPos = gobPos; this.angle = angle;
            this.gobId = gobId; this.meshId = meshId; this.res = res; this.kind = kind;
        }

        public String name() {
            int i = res.lastIndexOf('/');
            return (i < 0) ? res : res.substring(i + 1);
        }
    }

    /** Which of the three approach geometries a resource needs. */
    public static Kind kindOf(String rn) {
        if (rn == null) return Kind.HOUSE;
        if (InteractWithNearestObject.caves.contains(rn)) return Kind.CAVE;
        if (InteractWithNearestObject.mines.contains(rn)) return Kind.SHAFT;
        return Kind.HOUSE;
    }

    /**
     * Does standing on this one put you inside something solid?
     *
     * Only a mine hole. A ladder, a door and a cave mouth are all things you
     * stand at rather than in — nothing about them refuses a step afterwards, so
     * treating them alike costs a manoeuvre every time one is used, for a
     * problem only one of them has.
     */
    public static boolean isMinehole(String rn) {
        return "gfx/terobjs/minehole".equals(rn);
    }

    /** Is this resource a level transition of any kind? */
    public static boolean isPortalRes(String rn) {
        if (rn == null) return false;
        if (InteractWithNearestObject.caves.contains(rn)) return true;
        if (InteractWithNearestObject.mines.contains(rn)) return true;
        if (InteractWithNearestObject.BUILDINGS.containsKey(rn)) return true;
        for (String s : InteractWithNearestObject.SUFFIXES)
            if (rn.endsWith(s)) return true;
        return "gfx/terobjs/arch/cellardoor".equals(rn);
    }

    /**
     * The nearest portal to {@code near} whose resource is {@code wantRes} —
     * what was recorded when this crossing was learned — or null.
     *
     * @param radius how far from {@code near} to look, in world units
     */
    public static Portal find(GameUI gui, Coord2d near, String wantRes, double radius) {
        // The doorway that was RECORDED, or none.
        //
        // This used to fall back to the nearest portal of any kind when the
        // wanted one was not within the radius, and that fallback is how a bot
        // walks into somebody else's house. A route records a specific door
        // because a door is the only thing that leads where the route says: a
        // building has its own inside, so the nearest OTHER door is not a
        // worse version of the right answer, it is a different destination.
        //
        // The search radius is generous and the map streams in as you approach,
        // so "not found yet" is the common case and is answered correctly by
        // null — the caller heads for the recorded position and asks again.
        // Answering it with a neighbour's front door instead turns a moment of
        // patience into a trip inside the wrong building.
        //
        // Where the question really is "any way out of here", ask nearby()
        // directly. That is a different question and it has its own callers.
        Portal wanted = null, here = null;
        double bestWanted = Double.MAX_VALUE, bestHere = Double.MAX_VALUE;
        for (Portal p : nearby(gui, near, radius)) {
            double dist = p.pos.dist(near);
            if (p.res.equals(wantRes)) {
                if (dist < bestWanted) { bestWanted = dist; wanted = p; }
            } else if (dist <= SAME_SPOT_TILES * TILE && dist < bestHere) {
                // A doorway standing ON the recorded spot IS the recorded
                // doorway, whatever its resource string has drifted to.
                bestHere = dist;
                here = p;
            }
        }
        return (wanted != null) ? wanted : here;
    }

    /**
     * How near the record a differently-named doorway may be and still count.
     *
     * The tight version of this test — resource must match exactly, or nothing —
     * refuses the right house whenever the recorded name and the live one
     * disagree, and they disagree for dull reasons: a record written before a
     * building was upgraded, a door mesh named differently from its building.
     * The bot then walks up to the house it wants and reports no doorway there.
     *
     * The loose version — nearest portal of any kind, anywhere in the search
     * radius — walks into the neighbours' house, because a different door is a
     * different destination rather than a worse answer.
     *
     * Position is the discriminator. A crossing record carries a place as well
     * as a name, and a doorway a couple of tiles from where one was recorded is
     * that one. Twenty tiles away it is somebody else's.
     */
    private static final double SAME_SPOT_TILES = 3.0;

    /**
     * Every portal within {@code radius} of a point, nearest first.
     *
     * Used when the question isn't "where is the doorway I was looking for" but
     * "what ways out are there at all" — which is what you need when the known
     * route can't be reached and the only hope is a door nobody has recorded yet.
     */
    public static List<Portal> nearby(GameUI gui, Coord2d near, double radius) {
        List<Portal> found = new ArrayList<>();
        long self = (gui.map == null) ? -1 : gui.map.plgob;

        for (Gob gob : Utils.getAllGobs(gui)) {
            if (gob.id == self) continue;
            String rn;
            try {
                Resource res = gob.getres();
                if (res == null || res.name == null) continue;
                rn = res.name;
            } catch (Loading l) {
                continue;
            }
            if (!isPortalRes(rn)) continue;

            // Buildings are entered at a door offset with a specific mesh, so a
            // house may offer more than one way in; take whichever is closest.
            List<InteractWithNearestObject.Door> doors =
                InteractWithNearestObject.BUILDINGS.get(rn);
            if (doors != null && !doors.isEmpty()) {
                for (InteractWithNearestObject.Door d : doors) {
                    Coord2d c = gob.rc.add(d.rc.rotate(gob.a));
                    if (c.dist(near) > radius) continue;
                    found.add(new Portal(c, gob.rc, gob.a, gob.id, d.id, rn, Kind.HOUSE));
                }
                continue;
            }

            if (gob.rc.dist(near) > radius) continue;
            found.add(new Portal(gob.rc, gob.rc, gob.a, gob.id, -1, rn, kindOf(rn)));
        }
        found.sort((a, b) -> Double.compare(a.pos.dist(near), b.pos.dist(near)));
        return found;
    }

    /**
     * Where to stand before clicking this portal — the spot our own pathfinder
     * must actually reach.
     *
     * Movement here is vector-based: a click sends the character in a straight
     * line at the target, with no route-finding of any kind. So "get within
     * sight and click it" is only correct when nothing is in the way, and the
     * places portals live — behind houses, inside palisades, at the foot of
     * cliffs — are exactly the places where something is. The approach spot has
     * to be a real, walkable position that our planner can route to, close
     * enough that the server's final straight line is trivially short.
     *
     * Each kind needs different geometry:
     * <ul>
     *   <li>{@link Kind#HOUSE} — the door itself. It is a specific point on the
     *       footprint, and standing anywhere else round the building is useless.</li>
     *   <li>{@link Kind#SHAFT} — a clear tile beside the hole. Floor is open all
     *       round, so any passable neighbour will do; take the nearest.</li>
     *   <li>{@link Kind#CAVE} — the tile in front of the opening. A cave is cut
     *       into a cliff and opens along one axis only; the other end of that
     *       axis is the roof above it, which is walkable and looks just as good
     *       to a planner, so the entrance shelf must be identified by height.</li>
     * </ul>
     *
     * @return a world position to walk to, or null while the map data needed to
     *         work it out is still loading.
     */
    public static Coord2d approach(GameUI gui, Portal p) {
        MCache mc = mcache(gui);
        if (mc == null) return null;
        Obstacles.Field f = runField(gui, p);
        List<Coord2d> cands = candidates(gui, p, mc);
        for (Coord2d c : cands) {
            if (!passable(mc, c)) continue;
            if (!clearRun(f, c, p.pos)) continue;
            return c;
        }
        // Nothing with a clear run, so take the best standable spot anyway.
        //
        // Returning nothing here reads as "there is no way in", and callers act
        // on it: the escape hatch drops a doorway it could have used, and the
        // walk falls back to aiming at the gob itself, which is the one place
        // guaranteed to be inside something. Neither is warranted -- whether the
        // final straight line is clear is decided at the click, from where the
        // character actually ends up, and a load in the way is moved rather than
        // given up on. Getting near enough to ask is worth doing.
        for (Coord2d c : cands) {
            if (passable(mc, c)) return c;
        }
        return null;
    }

    /**
     * Places worth standing, best first, before anything is checked.
     *
     * The kinds differ only in what they PROPOSE. What makes a proposal
     * acceptable is the same for all of them and is applied in one place above,
     * because the thing that goes wrong is the same for all of them: the click
     * hands the character a straight line to {@link Portal#pos} and the server
     * walks it, so a spot is only usable if that line is empty. Cave, shaft and
     * door were each getting that bolted on separately, which is how a case ends
     * up without it.
     *
     * Every kind also gets the ring as a fallback. A door with a fence across it
     * or a cave with a boulder on its shelf is the same problem as a shaft with
     * a stockpile beside it, and the answer is the same: stand a little to one
     * side, at the doorway's own height, where the run in is clear.
     */
    private static List<Coord2d> candidates(GameUI gui, Portal p, MCache mc) {
        Gob me = (gui.map == null) ? null : gui.map.player();
        Coord2d from = (me == null) ? p.pos : me.rc;
        Double z = terrainZ(mc, p.gobPos);

        List<Coord2d> out = new ArrayList<>();
        switch (p.kind) {
            case CAVE:
                out.addAll(caveFront(mc, p, z, from));
                break;
            case SHAFT:
                break;                          // the ring is exactly its geometry
            default:
                out.add(p.pos);                 // the door offset is already the spot
                break;
        }
        out.addAll(ring(p, mc, z, from));
        return out;
    }

    /**
     * The tile in front of a cave mouth, on its entrance shelf.
     *
     * Both ends of the cave's axis are walkable ground; only one of them is at
     * the cave's own height. Picking by height rather than by which side we
     * happen to be standing on means that arriving over the top still routes us
     * down and round to the mouth instead of stopping on the roof.
     */
    private static List<Coord2d> caveFront(MCache mc, Portal p, Double portalZ, Coord2d from) {
        List<Coord2d> out = new ArrayList<>();
        if (portalZ == null) return out;
        Coord2d axis = Coord2d.sc(p.angle, 1);
        for (int sign : new int[] {1, -1}) {
            Coord2d side = axis.mul(sign);
            Coord2d front = p.gobPos.add(side.mul(CAVE_FRONT_TILES * TILE));
            Coord2d probe = p.gobPos.add(side.mul(CAVE_PROBE_TILES * TILE));
            Double frontZ = terrainZ(mc, front), probeZ = terrainZ(mc, probe);
            if (frontZ == null || probeZ == null) continue;
            // The roof sits a cliff's height above the mouth; the shelf does not.
            if (Math.abs(frontZ - portalZ) > CAVE_Z_TOLERANCE) continue;
            if (Math.abs(probeZ - portalZ) > CAVE_Z_TOLERANCE) continue;
            out.add(front);
        }
        out.sort((a, b) -> Double.compare(from.dist(a), from.dist(b)));
        return out;
    }

    /**
     * Ground around a portal at the portal's own height, nearest first.
     *
     * Rings outward, because the nearest side is often the one with a wall or a
     * stockpile against it, and a spot a tile further out that can be walked in
     * from beats a closer one that cannot. Height-filtered throughout: the roof
     * of a cave and the floor above a ladder are both walkable ground that lead
     * nowhere near the doorway.
     */
    private static List<Coord2d> ring(Portal p, MCache mc, Double z, Coord2d from) {
        List<Coord2d> out = new ArrayList<>();
        for (double r : APPROACH_RINGS) {
            List<Coord2d> band = new ArrayList<>();
            for (int i = 0; i < RING_DIRS; i++) {
                Coord2d at = p.gobPos.add(Coord2d.sc(i * 2 * Math.PI / RING_DIRS, r * TILE));
                if (z != null) {
                    Double az = terrainZ(mc, at);
                    if (az != null && Math.abs(az - z) > CAVE_Z_TOLERANCE) continue;
                }
                band.add(at);
            }
            band.sort((a, b) -> Double.compare(from.dist(a), from.dist(b)));
            out.addAll(band);
        }
        return out;
    }

    /**
     * Objects around a portal, with the portal and anything of ours left out.
     *
     * The last leg into a doorway is not walked by us: the click hands the
     * character a straight line to the gob and the server drives it, so anything
     * standing in that line stops them dead against it. Whatever is picked to
     * stand on therefore has to have a clear run in, and that cannot be decided
     * from terrain alone.
     *
     * What must NOT count is whatever we are hauling or riding. A towed cart is
     * not scenery -- it goes where we go -- so judging a doorway blocked because
     * our own cart is parked across it is both wrong and unfixable by choosing a
     * different spot: the load follows us to that spot too. Park a cart on an
     * entrance, pick it up, and every approach reads blocked, leaving nothing to
     * walk to but the doorway itself. Getting the load out of the line is a
     * question of which heading we arrive on, and it is answered where the click
     * is issued, not here.
     */
    private static Obstacles.Field runField(GameUI gui, Portal p) {
        try {
            java.util.Set<Long> skip = new java.util.HashSet<>();
            skip.add(p.gobId);
            try {
                skip.addAll(haven.automated.movement.MoveProfile.detect(gui).ignore);
            } catch (RuntimeException e) {
                // no attachment we can identify; the portal alone will do
            }
            return Obstacles.index(Obstacles.near(haven.Utils.getAllGobs(gui), p.gobPos,
                                                  RUN_FIELD_TILES * TILE,
                                                  gui.map.plgob, skip));
        } catch (RuntimeException e) {      // includes Loading
            return null;
        }
    }

    /**
     * Is the straight run from {@code from} into this portal empty?
     *
     * The one question that decides whether clicking is safe, asked of the line
     * the server will really walk, from where the character really is. Choosing
     * a good spot earlier is not the same thing: the walk there can stop short,
     * the spot can be given up on, and the world can move in the meantime.
     */
    public static boolean runClear(GameUI gui, Portal p, Coord2d from) {
        Obstacles.Field f = runField(gui, p);
        return (f == null) || runOk(f, from, p.pos);
    }

    /**
     * Which objects the run into a doorway actually crosses.
     *
     * Purely a report — it decides nothing. The check that refuses says only
     * that something is in the way, which is no help at all when the answer is
     * the same from every direction and distance: that shape means whatever it
     * is sits ON the doorway, and no amount of choosing a better spot will ever
     * clear it. Naming it settles in one line what is otherwise guesswork.
     */
    public static String across(GameUI gui, Portal p, Coord2d from) {
        StringBuilder b = new StringBuilder();
        try {
            java.util.Set<Long> skip = new java.util.HashSet<>();
            skip.add(p.gobId);
            try {
                skip.addAll(haven.automated.movement.MoveProfile.detect(gui).ignore);
            } catch (RuntimeException e) {
            }
            long self = (gui.map == null) ? -1 : gui.map.plgob;
            for (Gob g : haven.Utils.getAllGobs(gui)) {
                if (g.id == self || skip.contains(g.id)) continue;
                if (g.rc.dist(p.pos) > RUN_FIELD_TILES * TILE) continue;
                Obstacles.Field one = Obstacles.index(Obstacles.near(
                    java.util.Collections.singletonList(g), p.gobPos,
                    RUN_FIELD_TILES * TILE, -1, java.util.Collections.emptySet()));
                if (one.segClearOf(from, p.pos, FOOT)) continue;
                String n;
                try {
                    Resource res = g.getres();
                    n = (res == null) ? "?" : res.name;
                    n = n.substring(n.lastIndexOf('/') + 1);
                } catch (RuntimeException e) {
                    n = "?";
                }
                if (b.length() > 0) b.append(", ");
                b.append(n).append('@').append(g.rc.floor(MCache.tilesz))
                 .append(" (id ").append(g.id).append(')');
            }
        } catch (RuntimeException e) {
            return "?";
        }
        return (b.length() == 0)
            ? "nothing nameable — the doorway's own geometry" : b.toString();
    }

    /** Can we stand here and be walked straight into the doorway from it? */
    private static boolean clearRun(Obstacles.Field f, Coord2d spot, Coord2d gob) {
        if (f == null) return true;         // nothing loaded to judge with
        return f.ptClear(spot, FOOT) && runOk(f, spot, gob);
    }

    /**
     * Is the way into a doorway clear, up to the doorway?
     *
     * The run ENDS at the door, and testing it to the last unit does not stop
     * there: {@link Portal#pos} sits a little way inside the opening, so a
     * segment drawn the whole way to it passes through the doorway and collides
     * with whatever stands behind. The check then refuses because of an object
     * on the far side of the thing being walked into — which no choice of
     * approach can ever clear, so it reads as "something is across the way" from
     * every direction and every distance. The obstruction was never on the way.
     *
     * So the last stretch is not tested. Anything genuinely across the entrance
     * — a cart parked in it, a fence — is far bigger than that and still fails.
     */
    private static boolean runOk(Obstacles.Field f, Coord2d from, Coord2d door) {
        Coord2d d = door.sub(from);
        double len = d.abs();
        if (len <= MOUTH) return true;      // already in the doorway
        Coord2d end = from.add(d.mul((len - MOUTH) / len));
        return f.segClearOf(from, end, FOOT);
    }

    /** How much of the run belongs to the doorway rather than the way to it. */
    private static final double MOUTH = TILE * 0.75;

    private static final double FOOT = haven.automated.movement.MoveProfile.FOOT_RADIUS;

    private static MCache mcache(GameUI gui) {
        return (gui.map == null || gui.map.glob == null) ? null : gui.map.glob.map;
    }

    /** Raw terrain height, or null while the grid is still loading. */
    private static Double terrainZ(MCache mc, Coord2d c) {
        try {
            return mc.zsurf.getz(c);
        } catch (RuntimeException e) {    // includes Loading
            return null;
        }
    }

    /** Walkable ground. Unloaded counts as not walkable. */
    private static boolean passable(MCache mc, Coord2d c) {
        try {
            Resource res = mc.tilesetr(mc.gettile(c.floor(MCache.tilesz)));
            return res != null && !haven.automated.movement.Terrain.blocked(res.name)
                && !haven.automated.movement.Terrain.wet(res.name);
        } catch (RuntimeException e) {    // includes Loading
            return false;
        }
    }

    /**
     * Right-click a portal.
     *
     * Only correct once {@link #approach} has been reached: the click makes the
     * character run at the target in a straight line, so anything between here
     * and there is walked into rather than around.
     */
    public static void use(GameUI gui, Portal p) {
        gui.map.wdgmsg("click", Coord.z, p.pos.floor(posres), 3, 0, 0,
                       (int) p.gobId, p.pos.floor(posres), 0, p.meshId);
    }

    /** Rough distance in tiles from the player to a portal. */
    public static double tilesAway(GameUI gui, Portal p) {
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) return Double.MAX_VALUE;
        return me.rc.dist(p.pos) / MCache.tilesz.x;
    }
}
