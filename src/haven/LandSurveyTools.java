package haven;

import java.awt.Color;
import java.lang.reflect.Field;

/**
 * Adds a "Level selection" button to the Land Survey window.
 *
 * That window is haven.res.ui.surv.LandSurvey, delivered as bytecode inside
 * the res/ui/surv resource, so there is no source in this tree to edit and no
 * type to compile against. Shadowing the whole resource out of the local res/
 * folder would work -- Resource.local() is searched first -- but it would pin
 * private copies of all three of its classes, including the shader-bearing
 * Display, against every future revision of the real one. So the window is
 * left alone and extended from outside instead. Everything needed is public:
 * LandSurvey.selection and .data, and on Data the varea, wz, dz, seq fields
 * and the encode method.
 *
 * The stock buttons only ever act on the survey as a whole. "Ground level"
 * snaps every node to the ground beneath it and "Ground plane" flattens
 * everything to one average height; neither one looks at the shift-drag
 * sub-selection, so there is no way to flatten just part of a survey. This
 * adds that, which is what a raised platform needs: level the whole survey to
 * the ground, sub-select, flatten that patch to a single height, then drag it
 * up with the mover the window already has.
 */
public class LandSurveyTools {
    private static final String LANDSURVEY = "haven.res.ui.surv.LandSurvey";
    /* The survey's own labels report height in tenths of a metre. */
    private static final double hscale = 10.0;

    private LandSurveyTools() {}

    /* Doubles as the marker that keeps the button from being added twice. */
    private static class LevelButton extends Button {
	LevelButton(int w, String text) {
	    super(w, text, false);
	}
    }

    /* Built on first use rather than at class load: rendering these needs the
     * font and scaling machinery to be up, which it is not when this class is
     * merely being consulted. */
    private static Object leveltip = null, planetip = null;

    private static Object leveltip() {
	if(leveltip == null) {
	    leveltip = RichText.render(
		"Snap every node inside the shift-drag sub-selection down onto the ground beneath it, " +
		"leaving the rest of the survey alone." +
		"\n" +
		"\n$col[185,185,185]{\"Ground level\" above does the same thing to the whole survey at once.}",
		UI.scale(300));
	}
	return(leveltip);
    }

    private static Object planetip() {
	if(planetip == null) {
	    planetip = RichText.render(
		"Flatten every node inside the shift-drag sub-selection to a single height, " +
		"the average of what those nodes are currently set to." +
		"\n" +
		"\n$col[185,185,185]{\"Ground plane\" above does the same thing to the whole survey at once. " +
		"To raise a platform: \"Ground level\" the whole survey, shift-drag the patch you want, " +
		"flatten it with this, then drag it up by grabbing inside the selection.}", UI.scale(300));
	}
	return(planetip);
    }

    /** Called for every widget the server adds; does nothing unless it is the survey window. */
    public static void patch(Widget wdg) {
	if((wdg == null) || !LANDSURVEY.equals(wdg.getClass().getName()))
	    return;
	try {
	    Window win = (Window)wdg;
	    for(Widget ch = win.child; ch != null; ch = ch.next) {
		if(ch instanceof LevelButton)
		    return;
	    }
	    /* Same two-up row the window builds its own buttons in. */
	    int bw = UI.scale(125), gap = UI.scale(10);
	    int y = win.contentsz().y + gap;
	    LevelButton lvl = new LevelButton(bw, "Level selection");
	    lvl.action(() -> ground(win));
	    lvl.tooltip = leveltip();
	    win.add(lvl, Coord.of(0, y));
	    LevelButton pln = new LevelButton(bw, "Plane selection");
	    pln.action(() -> level(win));
	    pln.tooltip = planetip();
	    win.add(pln, Coord.of(lvl.sz.x + gap, y));
	    win.pack();
	} catch(Exception e) {
	    /* A client fork does not get to insist on the shape of a server
	     * resource, and an extra button is not worth losing the window over. */
	}
    }

    private static Field fld(Object o, String name) throws Exception {
	Field f = o.getClass().getField(name);
	try {
	    f.setAccessible(true);
	} catch(Exception e) {
	}
	return(f);
    }

    /** What one levelling pass did. */
    public static class Result {
	public final int n, z, lo, hi;

	public Result(int n, int z, int lo, int hi) {
	    this.n = n; this.z = z; this.lo = lo; this.hi = hi;
	}
    }

    /**
     * The vertices a selection covers.
     *
     * A selection keeps its two corner vertices with br inclusive, so it has
     * to be widened before it can be iterated -- the same step the window's
     * own Idle handler takes before handing a selection to its mover. A null
     * selection (a zero-area drag clears it) means the whole survey.
     */
    public static Area vsel(Area varea, Area sel) {
	return((sel == null) ? varea : Area.corn(sel.ul, sel.br.add(1, 1)));
    }

    /** Ground height at a vertex. The live one throws Loading while the map is still streaming in. */
    public interface Ground {
	double z(Coord vc);
    }

    /**
     * Snap every node of vsel down onto the ground beneath it, the same
     * conversion the window's own "Ground level" does over the whole survey.
     *
     * Every height is read before any is written, so a map that is still
     * loading under part of the selection aborts the whole pass rather than
     * leaving the plan half-changed.
     */
    public static Result ground(Area varea, float[] wz, int[] dz, Area vsel, Ground g, float gran) {
	int[] nz = new int[varea.area()];
	boolean[] set = new boolean[varea.area()];
	int n = 0, lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
	for(Coord vc : vsel) {
	    int i = varea.ridx(vc);
	    if(i < 0)
		continue;
	    int z = (int)Math.round(g.z(vc) * gran);
	    nz[i] = z;
	    set[i] = true;
	    lo = Math.min(lo, z);
	    hi = Math.max(hi, z);
	    n++;
	}
	if(n == 0)
	    return(new Result(0, 0, 0, 0));
	for(int i = 0; i < set.length; i++) {
	    if(set[i]) {
		wz[i] = nz[i];
		dz[i] = nz[i];
	    }
	}
	return(new Result(n, 0, lo, hi));
    }

    /** Flatten every node of vsel to the average of what they are set to now. */
    public static Result level(Area varea, float[] wz, int[] dz, Area vsel) {
	long sum = 0;
	int n = 0, lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
	for(Coord vc : vsel) {
	    int i = varea.ridx(vc);
	    if(i < 0)
		continue;
	    sum += dz[i];
	    lo = Math.min(lo, dz[i]);
	    hi = Math.max(hi, dz[i]);
	    n++;
	}
	if(n == 0)
	    return(new Result(0, 0, 0, 0));
	int z = (int)Math.round((double)sum / n);
	for(Coord vc : vsel) {
	    int i = varea.ridx(vc);
	    if(i < 0)
		continue;
	    wz[i] = z;
	    dz[i] = z;
	}
	return(new Result(n, z, lo, hi));
    }

    /** Snap the sub-selection onto the ground, as "Ground level" does for the whole survey. */
    private static void ground(Window win) {
	try {
	    Object data = fld(win, "data").get(win);
	    Area varea = (Area)fld(data, "varea").get(data);
	    float[] wz = (float[])fld(data, "wz").get(data);
	    int[] dz = (int[])fld(data, "dz").get(data);
	    float gran = fld(data, "gran").getFloat(data);
	    Area sel = (Area)fld(win, "selection").get(win);
	    MCache map = win.ui.sess.glob.map;
	    Result r = ground(varea, wz, dz, vsel(varea, sel), map::getfz, gran);
	    if(r.n == 0) {
		msg(win, "Land survey: nothing selected to level.", Color.ORANGE);
		return;
	    }
	    commit(win, data);
	    msg(win, String.format("Levelled %d node%s onto the ground, spanning %.1f m.",
				   r.n, (r.n == 1) ? "" : "s", (r.hi - r.lo) / hscale), Color.WHITE);
	} catch(Loading l) {
	    msg(win, "Land survey: the ground under that selection has not loaded yet -- try again in a moment.", Color.ORANGE);
	} catch(Exception e) {
	    /* Say which step failed rather than quietly doing nothing. */
	    msg(win, "Land survey: could not level the selection (" + e + ")", Color.ORANGE);
	}
    }

    /** Flatten the sub-selection, as "Ground plane" does for the whole survey. */
    private static void level(Window win) {
	try {
	    Object data = fld(win, "data").get(win);
	    Area varea = (Area)fld(data, "varea").get(data);
	    float[] wz = (float[])fld(data, "wz").get(data);
	    int[] dz = (int[])fld(data, "dz").get(data);
	    Area sel = (Area)fld(win, "selection").get(win);
	    Result r = level(varea, wz, dz, vsel(varea, sel));
	    if(r.n == 0) {
		msg(win, "Land survey: nothing selected to flatten.", Color.ORANGE);
		return;
	    }
	    commit(win, data);
	    msg(win, String.format("Flattened %d node%s, taking out %.1f m of relief.",
				   r.n, (r.n == 1) ? "" : "s", (r.hi - r.lo) / hscale), Color.WHITE);
	} catch(Exception e) {
	    msg(win, "Land survey: could not flatten the selection (" + e + ")", Color.ORANGE);
	}
    }

    /* Push an edited plan out: the display rebuilds off data.seq, the soil
     * readout off upd, and the server only knows what it is sent. */
    private static void commit(Window win, Object data) throws Exception {
	Field seq = fld(data, "seq");
	seq.setInt(data, seq.getInt(data) + 1);
	touch(win);
	win.wdgmsg("data", (Object[])data.getClass().getMethod("encode").invoke(data));
    }

    private static void touch(Window win) {
	try {
	    Field f = win.getClass().getDeclaredField("upd");
	    f.setAccessible(true);
	    f.setBoolean(win, true);
	} catch(Exception e) {
	    /* Costs nothing worse than a stale soil readout until the map next changes. */
	}
    }

    private static void msg(Window win, String text, Color col) {
	try {
	    if((win.ui != null) && (win.ui.gui != null))
		win.ui.gui.msg(text, col);
	} catch(Exception e) {
	}
    }
}
