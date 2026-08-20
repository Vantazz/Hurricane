package haven.checks;

import haven.Coord2d;
import haven.MCache;
import haven.PlobSnap;

import java.lang.reflect.Method;
import java.util.*;

/**
 * Placement-ghost edge snapping: {@link PlobSnap}.
 *
 * All distances are world units and a tile is 11 of them, so the numbers below
 * are in thirds-of-a-tile rather than anything round.
 */
public class PlobSnapCheck extends Check {
    public String name() { return "Plob edge snapping"; }

    private Method axis, resolve;

    /** The 6x6 ghost used throughout. */
    private static final PlobSnap.Box SELF = new PlobSnap.Box(-3, -3, 3, 3);

    private double ax(boolean xaxis, List<PlobSnap.Box> near, double cx, double cy) throws Exception {
        return (Double) axis.invoke(null, xaxis, near, SELF, Coord2d.of(cx, cy), PlobSnap.deadzone);
    }

    /** The two-pass resolution snap() does, minus the hysteresis. */
    private Coord2d settle(List<PlobSnap.Box> near, Coord2d mc) throws Exception {
        Coord2d c = mc;
        double rx = Double.NaN, ry = Double.NaN;
        for (int p = 0; p < 2; p++) {
            rx = ax(true, near, c.x, c.y);
            ry = ax(false, near, c.x, c.y);
            c = Coord2d.of(Double.isNaN(rx) ? mc.x : rx, Double.isNaN(ry) ? mc.y : ry);
        }
        double sx = (!Double.isNaN(rx) && Math.abs(rx - mc.x) <= PlobSnap.capture) ? rx : Double.NaN;
        double sy = (!Double.isNaN(ry) && Math.abs(ry - mc.y) <= PlobSnap.capture) ? ry : Double.NaN;
        return Coord2d.of(Double.isNaN(sx) ? mc.x : sx, Double.isNaN(sy) ? mc.y : sy);
    }

    public void run() throws Exception {
        axis = PlobSnap.class.getDeclaredMethod("axis", boolean.class, List.class,
                                                PlobSnap.Box.class, Coord2d.class, double.class);
        axis.setAccessible(true);
        resolve = PlobSnap.class.getDeclaredMethod("resolve", double.class, double.class, double.class);
        resolve.setAccessible(true);

        PlobSnap.Box hwall = new PlobSnap.Box(-50, -2, 50, 2);      // runs east-west
        PlobSnap.Box vwall = new PlobSnap.Box(-52, -50, -48, 50);   // runs north-south

        section("against a single wall");
        List<PlobSnap.Box> one = Arrays.asList(hwall);
        num("y goes flush under it", ax(false, one, 0, 8), 5.0);
        num("x stays free, so it slides along", ax(true, one, 0, 8), null);
        num("lets go once dragged past the dead zone", ax(false, one, 0, 20), null);

        section("into a corner");
        List<PlobSnap.Box> two = Arrays.asList(hwall, vwall);
        Coord2d corner = settle(two, Coord2d.of(-42, 8));
        num("corner x", corner.x, -45.0);
        num("corner y", corner.y, 5.0);
        Coord2d midway = settle(two, Coord2d.of(-20, 8));
        num("still free on x out in the open", midway.x, -20.0);
        num("still held against the wall on y", midway.y, 5.0);

        section("a small object leaning on a big one");
        // The bug this guards: aligning edges with a wall you are touching
        // buries the object in it. Alignment needs separation on the other axis.
        List<PlobSnap.Box> house = Arrays.asList(new PlobSnap.Box(0, -30, 40, 30));
        num("goes flush on the face", ax(true, house, -2, 0), -3.0);
        num("and does not line up its edges instead", settle(house, Coord2d.of(-2, 0)).x, -3.0);

        section("a second object beside the first, both on the wall");
        PlobSnap.Box chest = new PlobSnap.Box(-8, -1, -2, 5);
        Coord2d beside = settle(Arrays.asList(hwall, chest), Coord2d.of(2, 6));
        num("flush against the first", beside.x, 1.0);
        num("edges lined up under the wall", beside.y, 5.0);

        section("clearance the server insists on");
        num("stops 1.0 short of a wall face",
            ax(false, Arrays.asList(new PlobSnap.Box(-50, -2, 50, 2, 1.0)), 0, 8), 6.0);
        num("stops 0.1 short of an ordinary face",
            ax(false, Arrays.asList(new PlobSnap.Box(-50, -2, 50, 2, 0.1)), 0, 8), 5.1);
        boolean clear = true;
        for (double g : new double[]{0.0, 0.1, 1.0}) {
            double c = ax(false, Arrays.asList(new PlobSnap.Box(-50, -2, 50, 2, g)), 0, 8);
            if (Math.abs(((c - 3.0) - 2.0) - g) > 1e-6) clear = false;
        }
        verdict("the gap never eats into the neighbour", clear);

        section("the dead zone holds and then lets go");
        // Grabs inside `capture`, holds out to `deadzone`, releases past it.
        double held = Double.NaN;
        boolean grabbed = false, heldOn = false, released = false;
        for (double y : new double[]{12, 9, 8, 10, 11.5, 12, 20}) {
            double cand = ax(false, one, 0, y);
            held = (Double) resolve.invoke(null, cand, y, held);
            boolean on = !Double.isNaN(held);
            if (y == 8) grabbed = on;
            if (y == 11.5) heldOn = on;
            if (y == 20) released = !on;
            if (on && Math.abs(held - 5.0) > 1e-6) verdict("held the flush edge at y=" + y, false);
        }
        verdict("grabs when the cursor comes inside the capture radius", grabbed);
        verdict("still holding at the edge of the dead zone", heldOn);
        verdict("free again well past it", released);

        section("terrain walls, which carry no gob at all");
        double ts = MCache.tilesz.x;
        double gap = PlobSnap.abutgap, reach = PlobSnap.deadzone;
        // Rock everywhere at tile y <= 0; open floor below it.
        PlobSnap.Rock roof = (tx, ty) -> ty <= 0;
        num("backs up against an east-west cave wall",
            PlobSnap.faceaxis((along, across) -> roof.at(across, along), -3, 3, 25 - 3, 25 + 3, 16, reach, gap),
            ts + 3 + gap);
        // The regression that killed the box-per-tile approach: a wall is a run
        // of tiles, and each tile's side faces would chop the slide into steps.
        boolean smooth = true;
        for (double cx = 14; cx <= 36; cx += 2.0) {
            if (!Double.isNaN(PlobSnap.faceaxis(roof, -3, 3, 16 - 3, 16 + 3, cx, reach, gap))) smooth = false;
        }
        verdict("no face anywhere along the run, so the slide stays smooth", smooth);

        PlobSnap.Rock corner2 = (tx, ty) -> (ty <= 0) || (tx <= 0);
        num("cave corner, x", PlobSnap.faceaxis(corner2, -3, 3, 16 - 3, 16 + 3, 16, reach, gap), ts + 3 + gap);
        num("cave corner, y",
            PlobSnap.faceaxis((along, across) -> corner2.at(across, along), -3, 3, 16 - 3, 16 + 3, 16, reach, gap),
            ts + 3 + gap);
        num("solid rock offers no face", PlobSnap.faceaxis((tx, ty) -> true, -3, 3, 13, 19, 25, reach, gap), null);
        num("open floor offers no face", PlobSnap.faceaxis((tx, ty) -> false, -3, 3, 13, 19, 25, reach, gap), null);
    }
}
