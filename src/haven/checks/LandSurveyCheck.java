package haven.checks;

import haven.Area;
import haven.Coord;
import haven.LandSurveyTools;

/**
 * Levelling a Land Survey sub-selection: {@link LandSurveyTools}.
 *
 * The arithmetic only. The window itself is server-sent bytecode
 * ({@code res/ui/surv}) and cannot be built without a client, so the reflective
 * plumbing that reaches into it is not checkable here.
 *
 * It was checked once, by hand, against the real {@code haven.res.ui.surv.Data}
 * unpacked out of that resource with {@code etc/unres.py} — including a round
 * trip through its genuine {@code encode}/{@code decode}. Worth repeating that
 * way if the survey window ever changes shape; see CLAUDE.md for how.
 */
public class LandSurveyCheck extends Check {
    public String name() { return "Land survey levelling"; }

    public void run() {
        // A 4x4-tile survey is 5x5 vertices, exactly as Data lays it out.
        Area tiles = Area.corn(Coord.of(100, 200), Coord.of(104, 204));
        Area varea = Area.corni(tiles.ul, tiles.br);
        eq("vertex count for a 4x4-tile survey", varea.area(), 25);

        float[] wz = new float[varea.area()];
        int[] dz = new int[varea.area()];
        for (Coord vc : varea) {
            int i = varea.ridx(vc);
            dz[i] = 100 + (vc.x - varea.ul.x) + (10 * (vc.y - varea.ul.y));
            wz[i] = dz[i];
        }
        int[] before = dz.clone();

        section("the selection covers what the window's own mover would move");
        // A drag from vertex (101,201) to (103,203): br is inclusive, which is
        // why it has to be widened before it can be iterated.
        Area sel = Area.corn(Coord.of(101, 201), Coord.of(103, 203));
        Area vs = LandSurveyTools.vsel(varea, sel);
        eq("widened to br+1", vs.br, Coord.of(104, 204));
        eq("3x3 corners inclusive", vs.area(), 9);
        eq("a cleared selection means the whole survey", LandSurveyTools.vsel(varea, null), varea);

        section("flattening that patch");
        LandSurveyTools.Result r = LandSurveyTools.level(varea, wz, dz, vs);
        eq("nodes levelled", r.n, 9);
        eq("height chosen is their average", r.z, 122);   // 111..133 over the block
        eq("relief removed, low", r.lo, 111);
        eq("relief removed, high", r.hi, 133);

        int changed = 0, wrong = 0, drift = 0;
        for (Coord vc : varea) {
            int i = varea.ridx(vc);
            if (vs.contains(vc)) {
                if (dz[i] != 122) wrong++;
                changed++;
            } else if (dz[i] != before[i]) {
                wrong++;
            }
            if (wz[i] != (float) dz[i]) drift++;
        }
        eq("nodes inside the selection", changed, 9);
        eq("nodes set wrong, in or out", wrong, 0);
        eq("wz kept in step with dz", drift, 0);

        section("following the ground instead");
        float[] gwz = new float[varea.area()];
        int[] gdz = new int[varea.area()];
        for (int i = 0; i < gdz.length; i++) { gdz[i] = 500; gwz[i] = 500; }
        int[] gbefore = gdz.clone();
        // gran 10 scales world height into the survey's tenths of a metre.
        LandSurveyTools.Ground slope = vc -> (vc.x - varea.ul.x) + (2.0 * (vc.y - varea.ul.y));
        LandSurveyTools.Result g = LandSurveyTools.ground(varea, gwz, gdz, vs, slope, 10f);
        eq("nodes grounded", g.n, 9);
        eq("node (101,201) follows the ground", gdz[varea.ridx(Coord.of(101, 201))], 30);
        eq("node (103,203) follows the ground", gdz[varea.ridx(Coord.of(103, 203))], 90);

        java.util.Set<Integer> heights = new java.util.HashSet<>();
        int outside = 0;
        for (Coord vc : varea) {
            int i = varea.ridx(vc);
            if (vs.contains(vc)) heights.add(gdz[i]);
            else if (gdz[i] != gbefore[i]) outside++;
        }
        // dx + 2*dy over dx,dy in {1,2,3} takes the seven values 3..9.
        eq("it follows the terrain rather than flattening", heights.size(), 7);
        eq("nodes changed outside the selection", outside, 0);

        section("a half-loaded map changes nothing at all");
        float[] lwz = new float[varea.area()];
        int[] ldz = new int[varea.area()];
        for (int i = 0; i < ldz.length; i++) { ldz[i] = 777; lwz[i] = 777; }
        LandSurveyTools.Ground patchy = vc -> {
            if (vc.equals(Coord.of(103, 203))) throw new haven.Loading("not loaded");
            return 1.0;
        };
        boolean threw = false;
        try {
            LandSurveyTools.ground(varea, lwz, ldz, vs, patchy, 10f);
        } catch (haven.Loading l) {
            threw = true;
        }
        yes("it aborts rather than half-writing", threw);
        int touched = 0;
        for (int v : ldz) if (v != 777) touched++;
        eq("nodes left half-changed", touched, 0);
    }
}
