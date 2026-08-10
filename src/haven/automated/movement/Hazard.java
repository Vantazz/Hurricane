package haven.automated.movement;

import haven.Coord2d;
import haven.MCache;

/**
 * Something the walker should keep clear of.
 *
 * Deliberately expressed as a DISTANCE FUNCTION OVER TIME rather than a
 * boolean keep-out test. Two consequences, and they're the whole point:
 *
 *  - Because it returns a distance rather than in/out, {@link Nav} can turn it
 *    into a cost GRADIENT. The planner then prefers wide clearance but will
 *    still accept a tight squeeze through a chokepoint instead of declaring the
 *    route blocked. The old boolean version had to be arbitrated by a separate
 *    hold-and-wait subsystem; here it falls out of the cost function.
 *
 *  - Because distance is parameterised by time, a moving animal is avoided
 *    where it is GOING, not where it was when the plan was made. The velocity
 *    has always been on the wire (LinMove.v); nothing used it.
 *
 * Implementations live in {@link Hazards}. Anything can be one — an animal, a
 * marked Danger rect, another player, a mouse cursor — and the planner needs no
 * knowledge of which is which.
 */
public interface Hazard {
    /** World units per tile; hazard radii are expressed in tiles for sanity. */
    double TILE = MCache.tilesz.x;

    /**
     * Distance in world units from (x, y) to this hazard as it is predicted to
     * be {@code t} seconds from now. Static hazards ignore {@code t}.
     *
     * Takes raw doubles rather than a Coord2d because Nav calls it for tens of
     * thousands of cells per rebuild, ten times a second; boxing a point per
     * call was measurable once the avoidance radii grew.
     */
    double distAt(double x, double y, double t);

    default double distAt(Coord2d p, double t) {
        return distAt(p.x, p.y, t);
    }

    /**
     * Whether this hazard can move. Stationary ones are sampled once instead of
     * across the whole prediction horizon, which is most of them most of the time.
     */
    default boolean moves() {
        return false;
    }

    /** Inside this radius (world units) travel is refused outright. */
    double hardRadius();

    /** Cost is added inside this radius, tapering to zero at its edge. */
    double softRadius();

    /** Current centre, for cheap culling and for flee scoring. */
    Coord2d centre();

    /**
     * Radius around {@link #centre()} outside which this hazard can be ignored
     * for the next {@code horizon} seconds. Movers widen it by their velocity.
     */
    default double reach(double horizon) {
        return softRadius();
    }

    /** Human-readable, for status lines. */
    default String label() {
        return "hazard";
    }
}
