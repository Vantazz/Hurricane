package haven.automated.movement;

/**
 * The one place tile resources are classified.
 *
 * The old stack carried three separate copies of this knowledge — in the local
 * pathfinder's geography pass, in BotWalker's planner, and in its flee logic —
 * which is how they drifted apart. Both range layers now ask here.
 */
public class Terrain {
    private Terrain() {}

    /** Genuine walls: nothing routes through these. */
    public static boolean blocked(String name) {
        if (name == null) return true;
        return name.equals("gfx/tiles/deep")
            || name.equals("gfx/tiles/cave")
            || name.equals("gfx/tiles/nil")
            || name.startsWith("gfx/tiles/rocks/");
    }

    /**
     * Crossable but slow, and never a way to escape something chasing you.
     * Only excluded when the caller asks (fleeing, or an explicitly dry route).
     */
    public static boolean wet(String name) {
        if (name == null || !name.startsWith("gfx/tiles/")) return false;
        String base = name.substring("gfx/tiles/".length());
        return base.contains("water")
            || base.equals("swamp") || base.equals("bog") || base.equals("fen")
            || base.equals("mire") || base.equals("deep") || base.startsWith("odeep");
    }
}
