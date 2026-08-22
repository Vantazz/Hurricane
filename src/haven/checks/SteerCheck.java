package haven.checks;

import haven.Coord2d;
import haven.MCache;

import java.lang.reflect.Method;

/**
 * When the walker leaves a move order alone: {@code Steersman.holdOrder}.
 *
 * Every replacement click cancels the action in progress, so the walker used to
 * make drinking on the move impossible — it re-aimed roughly twice a second.
 * The rule below is what stopped that, and each case here is one of the reasons
 * an order genuinely has to be replaced. Weakening any of them buys fewer
 * clicks at the price of walking on a plan that no longer applies.
 *
 * Distances are world units; a tile is 11 of them.
 */
public class SteerCheck extends Check {
    public String name() { return "Move-order hold"; }

    private static final double TILE = MCache.tilesz.x;
    /** Comfortably outside FINISH_TILES, so distance is never what decides. */
    private static final double FAR = 15 * TILE;
    /** hardTiles + HOLD_HAZARD_MARGIN, as steer() passes it. */
    private static final double RING = 26;

    private Method hold;

    /** Walking east from the origin: aim straight ahead, clicked short of it. */
    private boolean h(Coord2d me, Coord2d aim, Coord2d clicked,
                      boolean moving, boolean hauling, boolean clear,
                      double hazardTiles) throws Exception {
        return (Boolean) hold.invoke(null, me, aim, clicked, moving, hauling, clear,
                                     hazardTiles, RING);
    }

    private boolean east(double aimX, double clickX) throws Exception {
        return h(Coord2d.of(0, 0), Coord2d.of(aimX, 0), Coord2d.of(clickX, 0),
                 true, false, true, Double.POSITIVE_INFINITY);
    }

    public void run() throws Exception {
        Class<?> st = Class.forName("haven.automated.movement.Steersman");
        hold = st.getDeclaredMethod("holdOrder", Coord2d.class, Coord2d.class, Coord2d.class,
                                    boolean.class, boolean.class, boolean.class,
                                    double.class, double.class);
        hold.setAccessible(true);

        // The whole point: the carrot has slid further ahead, but it is further
        // ahead along the same line, so the order still stands.
        eq("aim advanced along the walk", east(FAR + 8 * TILE, FAR), true);

        // Ended because the walk is nearly done. Four tiles, so the next order
        // goes out before the character stops.
        eq("nearly arrived, 3 tiles left",
           east(FAR, 3 * TILE), false);
        eq("still 5 tiles to run",
           east(FAR, 5 * TILE), true);

        // Ended because the route bent. Same distance, different road.
        Coord2d me = Coord2d.of(0, 0), clicked = Coord2d.of(FAR, 0);
        eq("route bent 1 tile off the line",
           h(me, Coord2d.of(FAR + 5 * TILE, 1.0 * TILE), clicked,
             true, false, true, Double.POSITIVE_INFINITY), true);
        eq("route bent 4 tiles off the line",
           h(me, Coord2d.of(FAR + 5 * TILE, 4.0 * TILE), clicked,
             true, false, true, Double.POSITIVE_INFINITY), false);

        // A plan that doubled back leaves the old click on the SAME infinite
        // line as the new aim. Offset alone would call that perfect agreement.
        eq("plan doubled back", east(-FAR, FAR), false);

        // Ended because the world changed under the order.
        eq("something came between us and the spot",
           h(me, Coord2d.of(FAR + 8 * TILE, 0), clicked,
             true, false, false, Double.POSITIVE_INFINITY), false);
        eq("hazard just inside the ring",
           h(me, Coord2d.of(FAR + 8 * TILE, 0), clicked,
             true, false, true, RING - 0.1), false);
        eq("hazard just outside the ring",
           h(me, Coord2d.of(FAR + 8 * TILE, 0), clicked,
             true, false, true, RING + 0.1), true);

        // Not moving is the plainest evidence the order is over -- finished,
        // or refused. Either way there is nothing to hold.
        eq("standing still",
           h(me, Coord2d.of(FAR + 8 * TILE, 0), clicked,
             false, false, true, Double.POSITIVE_INFINITY), false);

        // A cart is steered continuously, on the angle between puller and load.
        // Holding an order is the one thing that control problem cannot afford.
        eq("hauling",
           h(me, Coord2d.of(FAR + 8 * TILE, 0), clicked,
             true, true, true, Double.POSITIVE_INFINITY), false);

        // Nothing to hold on the first click of a walk.
        eq("no previous click",
           h(me, Coord2d.of(FAR, 0), null, true, false, true, Double.POSITIVE_INFINITY), false);
    }
}
