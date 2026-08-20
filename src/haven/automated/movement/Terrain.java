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

    // ── Open water ───────────────────────────────────────────────────────────

    /**
     * The five tiles a boat can be on.
     *
     * Named rather than pattern-matched because these are exactly five things
     * the client already knows by name in half a dozen places — the water
     * refill script, the item-drop guard, the tile highlighter — and a pattern
     * that happens to fit them today would also swallow {@code bogwater},
     * {@code fenwater} and {@code swampwater}, which are marsh you wade
     * through rather than water you float on.
     *
     * The distinction that matters most is the last one. Ocean gets deeper in
     * three steps and the deepest of them damages a hull, so a route that
     * treats all salt water alike will eventually sink the boat and drown the
     * character — and this is a permadeath game, so that mistake is not one
     * that gets debugged and tried again.
     */
    public static final String FRESH_SHALLOW = "gfx/tiles/water";
    public static final String FRESH_DEEP    = "gfx/tiles/deep";
    public static final String SEA_SHALLOW   = "gfx/tiles/owater";
    public static final String SEA_DEEP      = "gfx/tiles/odeep";
    /** Very deep ocean. Breaks a hull fast; never route a boat over it. */
    public static final String SEA_DEEPER    = "gfx/tiles/odeeper";

    /** Open water of any depth, fresh or salt. Not marsh. */
    public static boolean water(String name) {
        if (name == null) return false;
        return name.equals(FRESH_SHALLOW) || name.equals(FRESH_DEEP)
            || name.equals(SEA_SHALLOW) || name.equals(SEA_DEEP)
            || name.equals(SEA_DEEPER);
    }

    /** Water you can stand up in — where a boat may be launched or left, and
     *  where something on land can still reach you. */
    public static boolean shallow(String name) {
        return FRESH_SHALLOW.equals(name) || SEA_SHALLOW.equals(name);
    }

    /** Water too deep to stand in. Nothing that walks can follow you here. */
    public static boolean deepWater(String name) {
        return FRESH_DEEP.equals(name) || SEA_DEEP.equals(name)
            || SEA_DEEPER.equals(name);
    }

    public static boolean sea(String name) {
        return SEA_SHALLOW.equals(name) || SEA_DEEP.equals(name)
            || SEA_DEEPER.equals(name);
    }

    /** Water that damages a hull. The one kind of water a boat must never
     *  cross, and the reason boat routing is not simply "water is fine". */
    public static boolean hullBreaking(String name) {
        return SEA_DEEPER.equals(name);
    }

    /** Water a boat may cross safely. */
    public static boolean sailable(String name) {
        return water(name) && !hullBreaking(name);
    }

    /** Dry ground: not water, not a wall. What a boat may not cross and what a
     *  character has to be on to do anything with their hands. */
    public static boolean land(String name) {
        return name != null && !water(name) && !blocked(name);
    }

    /**
     * May this tile be routed over, given how we are travelling?
     *
     * The two modes are near enough opposites, which is the whole reason this
     * exists as one question rather than as a conditional wherever tiles are
     * read. Afloat, land is the wall and water is the floor; on foot it is the
     * other way round. Three separate layers ask the terrain whether a tile is
     * passable — the local grid, the coarse global route, and the obstacle
     * field — and any one of them left in the wrong mode plans a route the
     * other two refuse to walk.
     */
    public static boolean passable(String name, boolean afloat, boolean avoidWet) {
        if (name == null) return false;
        if (afloat) return sailable(name);
        return !blocked(name) && !(avoidWet && wet(name));
    }
}
