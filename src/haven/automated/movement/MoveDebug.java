package haven.automated.movement;

import haven.Coord;
import haven.Coord2d;
import haven.Coord3f;
import haven.GOut;
import haven.Gob;
import haven.MapView;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;

/**
 * What the walker currently intends, drawn on the world.
 *
 * A haul route is two coupled things moving at once, and a status line can only
 * ever report one number about it. "Hauling, 3 legs" is equally consistent with
 * a sensible route and with a plan that doubles back through a fence, and the
 * difference between those is obvious at a glance and nearly invisible in text.
 * Watching where the load is actually being asked to go, next to where the
 * character is, turns a session of guessing into looking.
 *
 * Written by the control loop and read by the renderer, so everything is
 * volatile and every list is replaced rather than mutated — the drawing thread
 * must never see a half-built route.
 */
public class MoveDebug {
    /** Off unless someone asks for it; drawing costs nothing when empty. */
    public static volatile boolean enabled = false;

    /**
     * The player's switch, and the one that wins.
     *
     * {@link #enabled} is the wrong thing for a person to reach for, because it
     * is not really a setting: {@code Steersman.reset} turns it on at the start
     * of every single walk, on the entirely reasonable grounds that when a bot
     * is being debugged there is no case where seeing the route is unwanted.
     * That reasoning stops holding the moment the walker is something a person
     * drives — Walk Here paints the whole obstacle field red and yellow on the
     * way to the shop, and nothing anywhere can turn it off again.
     *
     * So rather than argue with the walker about it, there are two switches with
     * two different meanings. {@code enabled} stays what it was: whether anybody
     * has anything to show. This is whether the player wants to look at it, and
     * it is checked second, so a bot may ask as loudly as it likes and the
     * answer is still no.
     *
     * Remembered between sessions, because "I turned that off" should only need
     * saying once.
     */
    private static final String PREF = "moveDebugOverlay";
    private static volatile boolean shown = haven.Utils.getprefb(PREF, false);
    /* Note: this now governs ONLY the red obstacle outlines and the yellow
     * cliff lines — the routing-debug layer. The planned route, the current
     * aim and the load markers draw whenever a walk is running, because they
     * are what the walker is doing rather than a diagnostic about geometry. */

    public static boolean shown() { return shown; }

    public static void shown(boolean v) {
        shown = v;
        haven.Utils.setprefb(PREF, v);
    }

    /** The whole planned route for the character, corner to corner. */
    private static volatile List<Coord2d> legs = new ArrayList<>();
    /** Where the character is being told to go right now. */
    private static volatile Coord2d aim = null;
    /** Where the load is, and where this step will put it. */
    private static volatile Coord2d loadAt = null, loadTo = null;

    public static void route(List<Coord2d> pts) {
        legs = (pts == null) ? new ArrayList<>() : new ArrayList<>(pts);
    }

    /**
     * Where the load is, right now.
     *
     * Published on its own, from the top of every control cycle, because it is a
     * fact about the world and not a product of any decision. Reporting it from
     * inside the planner meant it was only refreshed on the path where the
     * planner succeeded — so the instant anything went wrong the line froze,
     * kept pointing at a pose from seconds ago, and looked exactly like the
     * tracking being broken rather than the planning.
     */
    public static void loadNow(Coord2d where) {
        loadAt = where;
    }

    public static void step(Coord2d playerAim, Coord2d cartTo) {
        aim = playerAim;
        loadTo = cartTo;
    }

    /** The collision geometry the route was actually searched against. */
    private static volatile List<Obstacles.Poly> seen = new ArrayList<>();

    /**
     * The character's own route: reposition, pull, reposition, pull.
     *
     * Drawn separately from the load's, because they are separate plans and the
     * interesting failures are the ones where the load's route is perfectly
     * steady and the character's is not. With only one of them on screen, a
     * character walking out and ducking back looks like the plan changing its
     * mind, when the plan it is following may not have moved at all.
     */
    private static volatile List<Coord2d> walk = new ArrayList<>();

    public static void walked(List<Coord2d> pts) {
        walk = (pts == null) ? new ArrayList<>() : new ArrayList<>(pts);
    }

    /**
     * Publish what the planner believes is solid.
     *
     * The hitbox overlay shows what the CLIENT thinks is solid. When a route
     * walks through something the overlay is drawing, those two beliefs have
     * diverged, and no amount of staring at the route will say where — the
     * route is a faithful answer to the wrong question. Drawing both makes the
     * discrepancy the thing you are looking at.
     */
    public static void obstacles(List<Obstacles.Poly> obs) {
        seen = (obs == null) ? new ArrayList<>() : new ArrayList<>(obs);
    }

    /**
     * Ground already spoken for: where each thing is GOING to end up.
     *
     * Drawn at the footprint it will occupy when it gets there, not where it is
     * now. A plan made of coordinates is a plan nobody can check — every
     * complaint about it ("not in the corner", "not touching", "the cart is on
     * the third one") is a claim about shapes, and answering those from a list
     * of numbers is guesswork on both sides. Drawn, the plan is either against
     * the edge or it is not.
     *
     * Kept separate from the solid set because these are not obstacles yet.
     * Confusing the two is how a planner comes to route around its own
     * intentions.
     */
    public static void reserved(List<double[][]> polys) {
        booked = (polys == null) ? new ArrayList<>() : new ArrayList<>(polys);
    }

    private static volatile List<double[][]> booked = new ArrayList<>();

    /**
     * Where the dangerous things are, and how much room they are being given.
     *
     * Drawn because avoidance is the one behaviour whose failures are invisible
     * from outside: a bot that carries on working looks identical whether it has
     * decided the animal is far enough away or has not noticed it at all. Two
     * rings — the ground no route may cross, and the wider one that stops work —
     * make both of those something you can see.
     */
    public static void hazards(java.util.List<Hazard> hz) {
        List<double[]> out = new ArrayList<>();
        if (hz != null) {
            for (Hazard z : hz) {
                Coord2d c = z.centre();
                if (c == null) continue;
                out.add(new double[]{c.x, c.y, z.hardRadius(), z.softRadius()});
            }
        }
        rings = out;
    }

    private static volatile List<double[]> rings = new ArrayList<>();

    /**
     * Wall clock to the millisecond, and the gap since the last line.
     *
     * The client stamps chat to the minute, which is no use for finding out
     * where a second and a half went. The gap is the useful half: a run of lines
     * at +0.10s is the loop ticking normally, and one at +2.40s is the thing
     * worth looking at, without anyone having to work out subtractions from
     * timestamps by eye.
     */
    public static synchronized String stamp() {
        long now = System.currentTimeMillis();
        double gap = (lastStamp == 0) ? 0 : (now - lastStamp) / 1000.0;
        lastStamp = now;
        return String.format("%tT.%03d +%.2fs ", new java.util.Date(now), now % 1000, gap);
    }

    private static long lastStamp = 0;

    public static void clear() {
        rings = new ArrayList<>();
        // Not the reservations. Everything else here is per-walk scratch, wiped
        // when a walk restarts — but a plan outlives the walks that carry it
        // out, and clearing it on the first step means it is on screen for
        // exactly as long as nothing is happening. Which is the opposite of
        // useful: the whole point is to watch the execution against it.
        legs = new ArrayList<>();
        seen = new ArrayList<>();
        walk = new ArrayList<>();
        aim = loadAt = loadTo = null;
    }

    private static final Color ROUTE = new Color(90, 190, 255, 200);
    private static final Color AIM = new Color(120, 255, 120, 230);
    private static final Color LOAD = new Color(255, 170, 40, 230);
    private static final Color SOLID = new Color(255, 60, 60, 170);
    private static final Color WALK = new Color(230, 230, 255, 220);
    private static final Color CLIFF = new Color(255, 255, 0, 230);
    private static final Color HARD = new Color(255, 40, 40, 230);
    private static final Color SOFT = new Color(255, 160, 40, 150);
    private static final Color BOOKED = new Color(255, 40, 40, 255);

    public static void draw(GOut g, MapView mv) {
        // The route always draws; only the hitboxes are optional.
        //
        // `shown` was gating the whole of this, which threw away the route
        // line, the aim and the load markers along with the red outlines it
        // was asked to remove. Those are different things: the route is the
        // walker saying where it intends to go, and it was here long before
        // the obstacle outlines were bolted on to work out why routing was
        // failing.
        if (!enabled) return;
        try {
            List<Coord2d> route = legs;
            Coord2d a = aim, lf = loadAt, lt = loadTo;

            // The red outlines — off unless asked for. This is the layer that
            // exists to debug routing, not to watch a bot walk.
            if (shown) for (Obstacles.Poly p : seen) {
                int n = p.xs.length;
                Coord first = null, prev = null;
                for (int i = 0; i < n; i++) {
                    Coord s = scr(mv, new Coord2d(p.xs[i], p.ys[i]));
                    if (s == null) { prev = null; continue; }
                    if (first == null) first = s;
                    if (prev != null) line(g, prev, s, SOLID, 1);
                    prev = s;
                }
                if (first != null && prev != null && prev != first)
                    line(g, prev, first, SOLID, 1);
            }

            // Where things are going, over the top of what is already there.
            for (double[][] p : booked) {
                double[] xs = p[0], ys = p[1];
                Coord first = null, prev = null;
                for (int i = 0; i < xs.length; i++) {
                    Coord s = scr(mv, new Coord2d(xs[i], ys[i]));
                    if (s == null) { prev = null; continue; }
                    if (first == null) first = s;
                    if (prev != null) line(g, prev, s, BOOKED, 2);
                    prev = s;
                }
                if (first != null && prev != null && prev != first)
                    line(g, prev, first, BOOKED, 2);
            }

            // The keep-out around everything that can hurt us.
            for (double[] r : rings) {
                ring(g, mv, r[0], r[1], r[2], HARD);
                ring(g, mv, r[0], r[1], r[3], SOFT);
            }

            // Every cliff tile the planner believes in, around the player.
            //
            // Drawn so it can be held against the client's own cliff highlight:
            // if a red face has no yellow line on it, the planner cannot see
            // that cliff, and no amount of tuning the router will help.
            // Yellow cliff lines: the other half of the routing overlay.
            if (shown) cliffs(g, mv);

            // The whole plan first, so the current step draws on top of it.
            Coord prev = null;
            for (Coord2d p : route) {
                Coord s = scr(mv, p);
                if (s == null) { prev = null; continue; }
                if (prev != null) line(g, prev, s, ROUTE, 2);
                dot(g, s, ROUTE);
                prev = s;
            }

            // The character's plan, on top of the load's so the two can be
            // compared at a glance.
            Coord pw = null;
            for (Coord2d p : walk) {
                Coord s = scr(mv, p);
                if (s == null) { pw = null; continue; }
                if (pw != null) line(g, pw, s, WALK, 2);
                dot(g, s, WALK);
                pw = s;
            }

            Coord me = (mv.player() == null) ? null : scr(mv, mv.player().rc);
            if (me != null && a != null) {
                Coord s = scr(mv, a);
                if (s != null) { line(g, me, s, AIM, 3); dot(g, s, AIM); }
            }
            if (lf != null && lt != null) {
                Coord s = scr(mv, lf), e = scr(mv, lt);
                if (s != null && e != null) { line(g, s, e, LOAD, 3); dot(g, e, LOAD); }
            }
            g.chcolor();
        } catch (RuntimeException e) {
            // Debug drawing must never be the reason a frame fails.
        }
    }

    /** The cliff tiles {@link Cliffs} reports within sight of the player. */
    private static void cliffs(GOut g, MapView mv) {
        Gob me = mv.player();
        if (me == null) return;
        haven.MCache mc = mv.glob.map;
        double edge = haven.MCache.tilesz.x;
        Coord at = me.rc.floor(haven.MCache.tilesz);
        int span = 24;
        for (int cy = at.y - span; cy <= at.y + span; cy++) {
            for (int cx = at.x - span; cx <= at.x + span; cx++) {
                Coord c = new Coord(cx, cy);
                if (!Cliffs.tile(mc, c)) continue;
                double ox = cx * edge, oy = cy * edge;
                seg(g, mv, ox, oy, ox + edge, oy);
                seg(g, mv, ox + edge, oy, ox + edge, oy + edge);
                seg(g, mv, ox + edge, oy + edge, ox, oy + edge);
                seg(g, mv, ox, oy + edge, ox, oy);
            }
        }
    }

    private static void seg(GOut g, MapView mv, double ax, double ay, double bx, double by) {
        Coord a = scr(mv, new Coord2d(ax, ay)), b = scr(mv, new Coord2d(bx, by));
        if (a != null && b != null) line(g, a, b, CLIFF, 2);
    }

    /**
     * A world point on screen, at the height of the GROUND under it.
     *
     * {@code MapView.screenxf(Coord2d)} fills in the z from {@code getcc()} —
     * the height under the CHARACTER — and uses it for whatever point it is
     * given. Every outline in this overlay was therefore drawn on a flat sheet
     * at the player's own elevation, so the whole field floated up and down as
     * they walked a slope, sliding off the objects it is supposed to be
     * describing. The client's own hitbox display looks right precisely because
     * it does not do this.
     *
     * The map knows the height at any point; asking per point costs a lookup
     * and makes the outlines sit on the ground where the objects are.
     */
    private static Coord scr(MapView mv, Coord2d wc) {
        try {
            float z = (float) mv.glob.map.getcz(wc.x, wc.y);
            Coord3f p = mv.screenxf(new Coord3f((float) wc.x, (float) wc.y, z));
            return (p == null) ? null : new Coord((int) p.x, (int) p.y);
        } catch (haven.Loading l) {
            // Height not streamed yet: skip the point rather than drawing it at
            // the wrong elevation.
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** One hazard ring, as a closed polygon on the ground. */
    private static void ring(GOut g, MapView mv, double cx, double cy,
                             double r, Color col) {
        if (r <= 0) return;
        Coord first = null, prev = null;
        for (int i = 0; i <= 24; i++) {
            double a = i * 2 * Math.PI / 24;
            Coord s = scr(mv, new Coord2d(cx + (Math.cos(a) * r),
                                          cy + (Math.sin(a) * r)));
            if (s == null) { prev = null; continue; }
            if (first == null) first = s;
            if (prev != null) line(g, prev, s, col, 2);
            prev = s;
        }
        if (first != null && prev != null && prev != first) line(g, prev, first, col, 2);
    }

    private static void line(GOut g, Coord a, Coord b, Color c, int w) {
        g.chcolor(Color.BLACK);
        g.line(a, b, w + 2);
        g.chcolor(c);
        g.line(a, b, w);
    }

    private static void dot(GOut g, Coord at, Color c) {
        g.chcolor(c);
        g.frect(at.sub(3, 3), new Coord(6, 6));
    }
}
