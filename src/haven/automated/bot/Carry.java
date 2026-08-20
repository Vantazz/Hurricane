package haven.automated.bot;

import haven.Coord2d;
import haven.FlowerMenu;
import haven.GameUI;
import haven.Gob;
import haven.MCache;

import java.util.ArrayList;
import java.util.List;

/**
 * Things carried on the shoulder — logs, boats, wheelbarrows, anything the
 * character picks up and walks off with.
 *
 * Distinct from the cursor and from a vehicle, and the client represents it
 * differently from both: nothing appears in {@code vhand}, nothing appears in
 * {@code occupants}, and the only evidence is the character's pose. A step that
 * waited on the cursor after a "Pick up" therefore timed out every time while
 * the thing was in fact on the shoulder — the wait was watching the wrong
 * place.
 *
 * <h2>Lifting arms the cursor, and the click that follows is a straight run</h2>
 *
 * "Lift" is not something done <em>to</em> an object. It arms the cursor, and
 * the next click says which object — and that click, like every click in this
 * game, makes the character run at the thing <b>in a straight line with no
 * routing whatever</b>. So the clear run has to exist before the click is sent,
 * which is why {@link #lift} takes a {@link Bot} and approaches through
 * {@link Approach} rather than leaving that to whoever remembers.
 *
 * Getting that backwards is not a slow lift, it is a character walking into a
 * fence with an armed cursor and a bot waiting on a pose that will never
 * arrive.
 *
 * The wire name is {@code "carry"}. That is known rather than guessed — it is
 * what the client's own lift hotkey sends, and it has been picking logs up in
 * this tree for months.
 *
 * <h2>Putting down is not dropping</h2>
 *
 * A shouldered object goes down through the placement ghost ({@link Placing}),
 * at a position sent explicitly. Right-clicking and hoping puts it wherever the
 * mouse happens to be.
 */
public class Carry {
    /** The pose a character wears with something on their shoulder. The same
     *  one {@link haven.automated.movement.MoveProfile} uses to know that a
     *  towing latch must be wrong, so the two cannot disagree. */
    public static final String POSE = "banzai";

    private final GameUI gui;
    private final Wait wait;
    private final Act act;
    private final Placing place;
    private final haven.automated.movement.Steersman steer;

    /** Where this class's own findings go — chiefly "the menu said X". */
    public java.util.function.Consumer<String> noteSink = null;

    /** What is on the shoulder, so it can be handed back to the walker when it
     *  goes down. Zero when empty-handed. */
    private long loadId = 0;

    public Carry(GameUI gui, Wait wait, Act act, Placing place,
                 haven.automated.movement.Steersman steer) {
        this.gui = gui; this.wait = wait; this.act = act; this.place = place;
        this.steer = steer;
    }

    /**
     * Tell the walker that this thing moves with us.
     *
     * A shouldered load is still a gob, still has a hitbox, and is still
     * standing exactly where the character is. Left in the obstacle field it is
     * a wall wrapped round the character, and every route out of it is blocked
     * — the walker reports being enclosed while holding a wheelbarrow in the
     * middle of an empty beach. The chopper learned this with logs; the same
     * answer works for anything.
     */
    private void travelsWith(long id) {
        loadId = id;
        if (steer != null && id != 0) steer.carried.add(id);
    }

    /** And that it does not any more. */
    public void letGo() {
        if (steer != null && loadId != 0) steer.carried.remove(loadId);
        loadId = 0;
    }

    /** What is on the shoulder, by gob id, or 0. */
    public long loadId() { return loadId; }

    /**
     * Whatever is on the shoulder right now, whoever put it there.
     *
     * {@link #loadId} only knows about lifts this object performed. A bot that
     * starts a run already holding something — which is how every boat trip
     * begins — has nothing in it, and the answer has to come from the world.
     */
    public Gob load() {
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) return null;
        for (long id : haven.automated.movement.MoveProfile.shouldered(gui, me)) {
            Gob g = gob(id);
            if (g != null) return g;
        }
        return (loadId == 0) ? null : gob(loadId);
    }

    private Gob gob(long id) {
        try {
            return gui.ui.sess.glob.oc.getgob(id);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Is something on the shoulder right now? */
    public boolean loaded() {
        try {
            Gob me = (gui.map == null) ? null : gui.map.player();
            return me != null && me.getPoses().contains(POSE);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The wire name of the lift action. Known, not guessed — see the class
     *  note. Public so a single edit fixes it if the game ever renames it. */
    public String liftAction = "carry";

    /**
     * Pick a thing up and carry it.
     *
     * Approach first, always. The armed click is a straight run at the target,
     * so a bot that arms from wherever it happens to be standing is asking the
     * server to walk the last stretch through whatever is in the way — and it
     * will, and it will stop against it, and the lift simply never happens.
     *
     * @return true once the character is actually carrying something.
     */
    public boolean lift(Bot bot, Gob g) throws InterruptedException {
        if (g == null || bot == null) return false;
        if (loaded()) return true;
        // A clear straight run at it. This is the whole reason the method takes
        // a Bot: the approach is not optional and must not be the caller's to
        // remember.
        if (!bot.walkBeside(g)) {
            note("no clear run at " + Gobs.shortName(Gobs.name(g)) + " to lift it.");
            return false;
        }
        wait.idle(gui, 5_000);
        // Hands empty: an armed action with something on the cursor does the
        // cursor's business instead.
        if (gui.vhand != null && gui.maininv != null) gui.maininv.wdgmsg("drop", haven.Coord.z);
        act.arm(liftAction);
        // The cursor changing is the evidence the action took. A target click
        // sent before it arms is swallowed, and the swallow is silent.
        if (!wait.until(act::armed, 2_000))
            note("the lift cursor never armed (it is " + act.cursorName() + ")");
        act.leftClick(g);
        if (!wait.until(this::loaded, 6_000)) return false;
        travelsWith(g.id);
        return true;
    }

    /**
     * The other kind of lift: a flower-menu petal on the object itself.
     *
     * Kept because some things do work that way. What is <em>not</em> kept is
     * guessing which: the caller names the petals it expects, and a menu with
     * none of them on it prints what it actually offered rather than failing
     * mutely.
     */
    public boolean liftByMenu(Gob g, String... options) throws InterruptedException {
        if (g == null) return false;
        if (loaded()) return true;
        wait.idle(gui, 5_000);
        act.rightClick(g);

        // A menu may or may not come. Waiting the full patience for one that is
        // never coming would spend five seconds per lift on every object that
        // does not use one, so this is a short look rather than a wait.
        FlowerMenu[] found = new FlowerMenu[1];
        if (wait.until(() -> (found[0] = act.menu()) != null, 900)) {
            FlowerMenu m = found[0];
            FlowerMenu.Petal want = null;
            for (String option : options) {
                for (FlowerMenu.Petal p : m.opts) {
                    if (p.name != null && p.name.equalsIgnoreCase(option)) { want = p; break; }
                }
                if (want != null) break;
            }
            if (want == null) {
                note("nothing to lift with on " + Gobs.shortName(Gobs.name(g))
                     + " — menu was [" + Act.options(m) + "]");
                m.choose(null);
                return false;
            }
            m.choose(want);
        }
        if (!wait.until(this::loaded, 4_000)) return false;
        travelsWith(g.id);
        return true;
    }

    /**
     * Put the load down at a spot, through the ghost.
     *
     * The walker is told it is no longer travelling with us the moment it is
     * down — and only then. Handing it back early makes the character plan
     * around a thing that is still on their shoulder, which is a wall that
     * moves with them.
     */
    public boolean putDown(Gob carried, Coord2d where, double angle)
            throws InterruptedException {
        // What it looked like on the shoulder, before it is anywhere else.
        //
        // Only for a vehicle, and only because setting one down is the one
        // moment its resting look can be learned from a demonstration rather
        // than inferred: we know it is down, so whatever it is wearing now is
        // what down looks like. Without that the towing detector has to guess,
        // and a boat put into water guesses wrong — see Vehicles.board.
        if (carried == null) {
            note("nothing named to put down (carrying=" + loaded() + ").");
            return false;
        }
        boolean isVehicle = Gobs.is(carried, "gfx/terobjs/vehicle/");
        Integer before = isVehicle ? haven.automated.movement.Cart.lookOf(carried) : null;

        // Which half failed. "It would not go down" covers three quite separate
        // things — nothing on the shoulder, no ghost, a ghost the server refused
        // — and they have nothing to do with each other.
        if (!place.start(carried)) {
            note("right-clicking the " + Gobs.shortName(Gobs.name(carried))
                 + " raised no placement ghost (carrying=" + loaded() + ").");
            return false;
        }
        if (!place.at(where, angle)) {
            note("the ghost would not go down at " + where.floor(MCache.tilesz)
                 + " — the spot is occupied, out of reach, or not level.");
            place.cancel();
            return false;
        }
        // Committing the ghost does not put the object down; it sends the
        // character to do it. They walk there first — no routing, straight at
        // it — and the load only leaves the shoulder on arrival. Three seconds
        // was a distance limit dressed up as a timeout: near spots worked, and
        // anything further reported the placement as refused while it was still
        // happening.
        if (!wait.until(() -> !loaded(), 15_000)) {
            Gob self = (gui.map == null) ? null : gui.map.player();
            Coord2d me = (self == null) ? null : self.rc;
            note(String.format(
                "the ghost was committed but it is still on the shoulder after 15s"
                + "%s. Either the walk to the spot is blocked, or the server "
                + "refused the site.",
                (me == null) ? ""
                    : String.format(" (%.1f tiles from the spot)",
                                    me.dist(where) / MCache.tilesz.x)));
            return false;
        }
        letGo();
        if (isVehicle) haven.automated.movement.Cart.letGo(carried, before);
        return true;
    }

    /**
     * The thing we just picked up, identified by being where we are.
     *
     * A shouldered object is drawn on the shoulder, so its position is ours to
     * within a fraction of a tile and no other object of its kind will be that
     * close. There is no attribute that names it: the server moves the gob to
     * the character and says nothing else, which is why this is a search rather
     * than a lookup.
     */
    public Gob held(String resPrefix) {
        return held(resPrefix, 0);
    }

    public Gob held(String resPrefix, long exceptId) {
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) return null;

        // Ask the world first. The load is attached to a bone of ours and the
        // server said so, so where a proper answer exists there is no reason to
        // go looking for the nearest thing of roughly the right kind.
        for (long id : haven.automated.movement.MoveProfile.shouldered(gui, me)) {
            if (id == exceptId) continue;
            Gob g = gob(id);
            if (g == null) continue;
            if (resPrefix != null && !Gobs.is(g, resPrefix)) continue;
            return g;
        }

        Gob best = null;
        double bestD = MCache.tilesz.x * 1.2;
        for (Gob g : haven.Utils.getAllGobs(gui)) {
            if (g.id == me.id || g.id == exceptId) continue;
            if (resPrefix != null && !Gobs.is(g, resPrefix)) continue;
            double d = g.rc.dist(me.rc);
            if (d < bestD) { bestD = d; best = g; }
        }
        return best;
    }

    /**
     * Register something that arrived on the shoulder by some other route.
     *
     * Taking a load off a vehicle does not go through {@link #lift} — it is a
     * click on a mesh, answered by the renderer — so the walker would never
     * hear about it, and the wheelbarrow now standing exactly where the
     * character is would be planned around as a wall.
     */
    public boolean tookOn(Gob g) {
        if (g == null || !loaded()) return false;
        travelsWith(g.id);
        return true;
    }

    /** Everything of a kind within a distance of a point — for finding the
     *  thing to pick up in the first place. */
    public List<Gob> around(Coord2d from, String resPrefix, double tiles) {
        List<Gob> out = new ArrayList<>();
        if (from == null) return out;
        for (Gob g : haven.Utils.getAllGobs(gui)) {
            if (!Gobs.is(g, resPrefix)) continue;
            if (g.rc.dist(from) > tiles * MCache.tilesz.x) continue;
            out.add(g);
        }
        Gobs.byDistance(out, from);
        return out;
    }

    private void note(String s) {
        if (noteSink != null) noteSink.accept(s);
    }
}
