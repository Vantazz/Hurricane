package haven.checks;

import haven.Coord2d;
import haven.MCache;
import haven.automated.InteractWithNearestObject;
import haven.automated.InteractWithNearestObject.Door;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

/**
 * Where a house is, for the purpose of recording a crossing.
 *
 * A building's gob sits at its centre and its door does not. Crossings measured
 * to the centre inside a three-and-a-half tile radius, so every house bigger
 * than a log cabin reported no doorway on the side you left from and its route
 * was never learned — while the log cabin, alone in being small enough, worked
 * and made the rule look sound.
 *
 * These numbers are the reason that could not work, and they are also the reason
 * widening the radius is the wrong repair: reaching a great hall's centre takes
 * seven tiles, which is wider than the gap between two neighbouring houses, so
 * the search would start answering with the wrong building. Resolving the door —
 * arithmetic that already existed for walking up to one — is the fix.
 */
public class CrossingCheck extends Check {
    public String name() { return "House doors vs. house centres"; }

    private static final double TILE = MCache.tilesz.x;

    /** The radius Crossings actually searches, read rather than assumed. */
    private static double portalTiles() throws Exception {
        Field f = Class.forName("haven.automated.world.Crossings")
            .getDeclaredField("PORTAL_TILES");
        f.setAccessible(true);
        return f.getDouble(null);
    }

    /** How far a door sits from the centre of the gob that owns it, in tiles. */
    private static double doorTiles(Door d) {
        return Coord2d.of(0, 0).dist(d.rc) / TILE;
    }

    private static double doorTiles(Map<String, List<Door>> b, String res) {
        return doorTiles(b.get(res).get(0));
    }

    public void run() throws Exception {
        double radius = portalTiles();
        num("search radius, in tiles", radius, 3.5);

        Map<String, List<Door>> b = InteractWithNearestObject.BUILDINGS;
        yes("there are buildings to check", !b.isEmpty());

        // The specific ones, so an edit to the table shows up here as a
        // deliberate change rather than silent drift.
        num("log cabin door, tiles from centre", doorTiles(b, "gfx/terobjs/arch/logcabin"), 2.0);
        num("timber house door", doorTiles(b, "gfx/terobjs/arch/timberhouse"), 3.0);
        num("stone stead door", doorTiles(b, "gfx/terobjs/arch/stonestead"), 4.0);

        // Standing at a door, how far away is the gob whose door it is?
        String worst = null;
        double worstD = 0;
        int outside = 0, inside = 0;
        for (Map.Entry<String, List<Door>> e : b.entrySet()) {
            for (Door d : e.getValue()) {
                double t = doorTiles(d);
                if (t > radius) outside++; else inside++;
                if (t > worstD) { worstD = t; worst = e.getKey(); }
            }
        }

        eq("furthest door belongs to", worst, "gfx/terobjs/arch/greathall");
        yes("furthest door is outside the search radius", worstD > radius);
        yes("and it is not a lone outlier", outside >= 4);
        yes("while some are inside it, which is why this looked like it worked",
            inside >= 1);
        // The log cabin is the one that fits, and it is the smallest thing you
        // can live in — so testing the feature on a starter house proves nothing
        // about a house anybody keeps.
        yes("the log cabin is among the ones that fit",
            doorTiles(b, "gfx/terobjs/arch/logcabin") <= radius);
    }
}
