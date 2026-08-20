package haven.automated.bot;

import haven.Coord;
import haven.Coord2d;
import haven.Coord3f;
import haven.FlowerMenu;
import haven.GameUI;
import haven.Gob;
import haven.MCache;
import haven.automated.movement.Obstacles;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Getting into, out of, and loading things that carry you.
 *
 * <h2>Riding and towing are opposite relationships</h2>
 *
 * The protocol represents them in opposite directions, and a check written for
 * one finds nothing when the other is happening. Riding puts a
 * {@link haven.Following} on the CHARACTER aimed at the vehicle, so
 * {@code occupiedGobID} is set and the character appears in the vehicle's
 * {@code occupants}. Towing puts a {@link haven.Homing} on the VEHICLE aimed at
 * the character, and sets nothing on the character at all. This class is about
 * the first; {@link haven.automated.movement.Cart} is about the second.
 *
 * <h2>A vehicle's load has no gob id</h2>
 *
 * Things stowed on a cart or in a boat are drawn as <em>meshes of the vehicle</em>,
 * not as objects of their own. There is no id to address, and a right-click at
 * the vehicle's position takes the VEHICLE — which, on a boat you are sitting
 * in, is a considerably worse outcome than nothing happening. The only thing
 * that knows which mesh is under a point is the renderer, so the load is
 * reached through the same hit test a human click goes through: sweep points
 * over the vehicle's own body, ask the renderer what is under each, and click
 * the one that reports a mesh.
 *
 * The sweep is worked out in the world and projected, never measured in pixels
 * off the vehicle's centre. A pixel offset is a statement about the camera:
 * "forty up and twenty left" is over the deck from one angle and over open
 * water from another, so a sweep built that way finds cargo facing north and
 * none facing east. The lattice here turns with the vehicle and is sized from
 * its own collision outline, so it describes the object rather than the view.
 *
 * Nothing here moves the mouse. {@code probeAt} and {@code clickProbed} take a
 * screen position as an argument and leave the cursor where it is.
 */
public class Vehicles {
    /** How long to give the renderer to answer one probe. */
    private static final int PROBE_MS = 1_000;
    /** How high above the deck cargo may stand, in world units. */
    private static final double UP = 14;
    /** Lattice spacing. Fine enough that a small item cannot fall between two
     *  samples, coarse enough that a sweep is not thousands of probes. */
    private static final double STEP = 3.5;
    /** Fallback half-extent when the vehicle's outline is not cached yet. */
    private static final double UNKNOWN_HALF = MCache.tilesz.x;

    private final GameUI gui;
    private final Wait wait;
    private final Act act;
    private final Carry carry;

    public java.util.function.Consumer<String> noteSink = null;

    /**
     * Getting out is a ctrl+click on a tile, and the tile had better be dry.
     *
     * There is no menu option and nothing to guess. What there <em>is</em> is a
     * way to kill the character: a ctrl+click on <b>water</b> is an instruction
     * to swim, and a character who starts swimming out of a boat in deep water
     * drowns. This game is permadeath, so that is not a bug to be found by
     * running it.
     *
     * Hence {@link #leave} takes the tile and refuses outright if it is not
     * land. No fallback, no "try it and see", no clever recovery — the only
     * safe handling of an unverified tile is not to click it.
     */
    public static final int STEP_OUT_MOD = Act.CTRL;

    public Vehicles(GameUI gui, Wait wait, Act act, Carry carry) {
        this.gui = gui; this.wait = wait; this.act = act; this.carry = carry;
    }

    // ── Riding ───────────────────────────────────────────────────────────────

    /**
     * The vehicle the character is currently in, or null.
     *
     * The planner's own reading, not a second implementation of it. Two answers
     * to "am I in a boat" is one answer too many: a bot that believed it was
     * aboard while the planner believed it was on foot climbed into the same
     * rowboat until it was stopped.
     */
    public Gob ridden() {
        Gob me = (gui.map == null) ? null : gui.map.player();
        return haven.automated.movement.MoveProfile.occupied(gui, me);
    }

    public boolean aboard() { return ridden() != null; }

    public static boolean isVehicle(Gob g) {
        return Gobs.is(g, "gfx/terobjs/vehicle/");
    }

    /**
     * Get in.
     *
     * A plain right-click boards most hulls outright; a few raise a menu first.
     * Both are handled the same way and for the same reason as
     * {@link Carry#lift}: a menu that does not come is not a failure, and a
     * menu with none of the expected names on it is worth printing.
     */
    /** Are we in THIS vehicle — not merely in something. */
    public boolean aboard(Gob vehicle) {
        Gob r = ridden();
        return r != null && vehicle != null && r.id == vehicle.id;
    }

    public boolean board(Gob vehicle, String... options) throws InterruptedException {
        if (vehicle == null) return false;
        // In THIS boat, not in anything at all.
        //
        // "aboard()" was the gate here and it is the wrong question: anything
        // that made the client call some other vehicle occupied — a wheelbarrow
        // taken hold of, most of all — answered yes, and boarding returned
        // success without sending a single message. The character then stood on
        // the beach beside a boat they were reported to be sitting in.
        if (aboard(vehicle)) return true;
        wait.idle(gui, 5_000);
        act.rightClick(vehicle);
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
                note("nothing to board with on "
                     + Gobs.shortName(Gobs.name(vehicle))
                     + " — menu was [" + Act.options(m) + "]");
                m.choose(null);
                return false;
            }
            m.choose(want);
        }
        if (!wait.until(() -> aboard(vehicle), 5_000)) return false;
        // Sitting in it settles what the state byte could only guess at.
        //
        // The towing detector works out what a hull is doing from the look it
        // wears, and a boat afloat does not look like a boat on grass — so a
        // launched boat reads as one tilted up behind us. Being aboard is
        // evidence of a different order, so it is handed over rather than left
        // to be inferred again. Nothing is learned by this; a belief with no
        // support is simply dropped, and stays dropped after we step out.
        haven.automated.movement.Cart.letGo(vehicle, null);
        return true;
    }

    /**
     * Step out of the boat.
     *
     * <b>The click chooses a direction, not a destination.</b> A ctrl+click
     * while afloat throws the character about a tile clear of the boat along
     * the bearing of the click and stops there — it does not walk them to what
     * they clicked. So clicking a beach across eight tiles of water does not
     * put them on the beach; it puts them in the water, swimming, and over deep
     * water that is a drowning in a game with no second character.
     *
     * There is therefore deliberately <em>no</em> way to ask this class to step
     * out at a tile of the caller's choosing. The bearing is worked out here,
     * from the boat's position at the moment of the click, against a corridor
     * of ground that must be dry along its whole length — see
     * {@link haven.automated.movement.Waters#landingBearing}. A caller that
     * knew better than the check is exactly the caller this method exists to
     * prevent.
     *
     * Ground that cannot be read counts as water. "Not streamed in yet" and
     * "that is the sea" are indistinguishable from here, and only one of them
     * is survivable to be wrong about.
     */
    public boolean leave() throws InterruptedException {
        Gob v = ridden();
        if (v == null) return true;

        // From where we are NOW, not from where the walk was aimed. The hop
        // starts at the boat, so a boat that stopped a tile short of the mark
        // lands the character a tile short of the beach — which is the water.
        Coord2d from = here();
        if (from == null) from = v.rc;
        Coord2d dir = haven.automated.movement.Waters.landingBearing(gui, from);
        if (dir == null) {
            note("not getting out here — "
                 + haven.automated.movement.Waters.landingReport(gui, from)
                 + ". Bring the boat closer in.");
            return false;
        }

        // Aim past the far end of the corridor, so the click is unambiguously
        // "that way" and lands on ground already proven dry.
        Coord2d aim = haven.automated.movement.Waters.along(
            from, dir, haven.automated.movement.Waters.hopMaxTiles + 1);
        // An armed action would swallow this click exactly as it swallows a
        // step, and the character would sit in the boat while the bot waited
        // for them to be out of it.
        Act.clearCursor(gui);
        wait.idle(gui, 5_000);
        act.clickGround(aim, 1, STEP_OUT_MOD);
        if (!wait.until(() -> !aboard(), 8_000)) return false;

        // And confirm the character is actually standing on something.
        //
        // Getting out is the one action here that can kill, so it is worth one
        // reading afterwards rather than assuming: if we are in the water, say
        // so loudly, because every step that follows was written for someone
        // standing on a beach.
        Coord now = haven.automated.movement.Waters.here(gui);
        if (now != null && !haven.automated.movement.Waters.land(gui, now)) {
            note("STEPPED OUT INTO WATER at "
                 + haven.automated.movement.Waters.describe(gui, now)
                 + " — get back in or get to shore.");
        }
        return true;
    }

    private Coord2d here() {
        try {
            Gob me = (gui.map == null) ? null : gui.map.player();
            return (me == null) ? null : me.rc;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Pick the vehicle up and carry it — the one that survives a hearth
     * teleport, since anything on the shoulder comes with you.
     *
     * Through {@link Carry#lift}, which approaches first: the lift is an armed
     * cursor and the click that names the target is a straight run at it.
     */
    public boolean lift(Bot bot, Gob vehicle) throws InterruptedException {
        return carry.lift(bot, vehicle);
    }

    // ── Cargo ────────────────────────────────────────────────────────────────

    /**
     * How many separate things are stowed on this vehicle.
     *
     * Read, never remembered. A count kept by tallying our own stowing is right
     * until the first thing that happens without us — a load already aboard
     * when the job starts, one taken off by hand, a run resumed after a restart
     * — and from then on it is fiction that nothing contradicts.
     *
     * Distinct meshes, because the sweep is finer than the things it is looking
     * for and would otherwise count one item several times.
     *
     * <h3>This is expensive and must never be called from a UI tick</h3>
     *
     * It is a few hundred round trips to the render thread. From a bot thread
     * that is a moment; from inside a widget's {@code tick} it is a hang, because
     * the answer is delivered under {@code synchronized(ui)} and the caller is
     * already holding that monitor — so every probe waits out its full timeout
     * with the only thread that could wake it blocked behind the caller.
     * {@link haven.MapView#probeAt} refuses outright in that case, and this
     * returns the last count it managed rather than a confident zero. A live
     * reading wants {@link #lastCargo}.
     */
    public int cargo(Gob vehicle) {
        if (vehicle == null) return -1;
        if (!canProbe()) return lastCargo;
        Set<Integer> meshes = new HashSet<>();
        long by = System.currentTimeMillis() + CARGO_BUDGET_MS;
        for (Coord sc : over(vehicle)) {
            if (System.currentTimeMillis() > by) {
                note("gave up counting the load after " + CARGO_BUDGET_MS
                     + "ms — reporting " + meshes.size() + " so far.");
                break;
            }
            Object[] hit = probe(sc);
            if (onVehicle(hit, vehicle.id)) meshes.add((Integer) hit[4]);
        }
        lastCargo = meshes.size();
        lastCargoAt = System.currentTimeMillis();
        return lastCargo;
    }

    /** Whatever the last real count found, without doing another. What a panel
     *  should print: a stale number costs nothing, a sweep costs the client. */
    public int lastCargo() { return lastCargo; }

    /** How long ago that was, in seconds, or -1 if never. */
    public double cargoAge() {
        return (lastCargoAt == 0) ? -1
            : ((System.currentTimeMillis() - lastCargoAt) / 1000.0);
    }

    /**
     * Is it safe to ask the renderer anything from this thread?
     *
     * False inside a widget tick — see {@link #cargo}. Exactly detectable, so
     * it is checked rather than left as a rule someone has to remember.
     */
    public boolean canProbe() {
        try {
            return !Thread.holdsLock(gui.ui);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private int lastCargo = -1;
    private long lastCargoAt = 0;

    /** A ceiling on one sweep, so even a mistaken call cannot stall a job for
     *  minutes on a vehicle the camera happens to be looking away from. */
    private static final int CARGO_BUDGET_MS = 1_500;

    /**
     * Take one thing off the vehicle and onto the shoulder.
     *
     * @return true if something came off.
     */
    public boolean unload(Gob vehicle) throws InterruptedException {
        return unload(vehicle, null);
    }

    /**
     * Take a particular END's load off the vehicle.
     *
     * @param front TRUE for the load furthest forward, FALSE for the one
     *              furthest aft, null for whichever comes to hand.
     *
     * Two wheelbarrows in a boat have no ids and look identical, so "the full
     * one" is not something that can be asked for by name. It is something that
     * can be asked for by PLACE: they sit at different points along the hull,
     * the sweep is built in the hull's own frame, and so it knows which is
     * which. Once a caller has noted that the forward one is the full one, it
     * can come back for exactly that one.
     */
    public boolean unload(Gob vehicle, Boolean front) throws InterruptedException {
        if (vehicle == null) return false;
        if (carry.loaded()) return true;
        if (!canProbe()) {
            note("cannot take anything off a vehicle from the UI thread.");
            return false;
        }
        List<Load> ls = loads(vehicle);
        lastLoads = ls;
        if (ls.isEmpty()) {
            note("nothing on the " + Gobs.shortName(Gobs.name(vehicle)) + " to take off.");
            return false;
        }
        // Sorted aft-to-fore, so the ends are the ends of the list.
        Load pick = (front == null) ? ls.get(ls.size() - 1)
                  : (front ? ls.get(ls.size() - 1) : ls.get(0));
        note("taking the " + ((front == null) ? "nearest"
                              : (front ? "FRONT" : "BACK")) + " load off the "
             + Gobs.shortName(Gobs.name(vehicle)) + " (" + pick + " of " + ls + ")");
        gui.map.clickProbed(pick.at, vehicle.rc, 3, pick.hit);
        if (wait.until(carry::loaded, 2_500)) {
            // Whatever came off is now attached to us. Wait for the server to
            // SAY so before naming it: the load is on the shoulder a moment
            // before its Following arrives, and a guess taken in that moment
            // falls back to "nearest gob", which is a bush.
            wait.until(() -> !haven.automated.movement.MoveProfile.shouldered(
                                 gui, gui.map.player()).isEmpty(), 2_000);
            Gob got = carry.held(null, vehicle.id);
            if (got != null) carry.tookOn(got);
            else note("something came off the " + Gobs.shortName(Gobs.name(vehicle))
                      + " but the server has not said what yet.");
            return true;
        }
        note("clicked the " + pick + " but nothing came onto the shoulder.");
        return false;
    }

    /**
     * Put what is on the shoulder into the vehicle.
     *
     * A right-click on the hull while carrying, which is the whole of it — the
     * server decides which slot. Confirmed by the shoulder emptying, not by a
     * pause: a full vehicle refuses silently, and a bot that assumed the stow
     * worked walks away carrying the thing it thinks it stowed.
     */
    public boolean stow(Gob vehicle) throws InterruptedException {
        if (vehicle == null || !carry.loaded()) return false;
        Gob load = carry.load();
        final long id = (load == null) ? 0 : load.id;
        String what = (load == null) ? "load" : Gobs.shortName(Gobs.name(load));

        act.rightClick(vehicle);
        if (!wait.until(() -> !carry.loaded(), 4_000)) {
            note("right-clicked the " + Gobs.shortName(Gobs.name(vehicle))
                 + " but the " + what + " is still on the shoulder.");
            return false;
        }
        // Off the shoulder, so it stops travelling with us as far as the walker
        // is concerned.
        carry.letGo();

        // But off the shoulder is NOT the same as aboard, and reporting the one
        // as the other is how a job walks away believing it stowed something it
        // set on the beach. Cargo is drawn as a MESH of the vehicle and has no
        // gob of its own — so the load's gob going away is the proof that it
        // went in. A load still standing there as an object went on the ground.
        if (id == 0) return true;
        if (wait.until(() -> gob(id) == null, 3_000)) return true;
        Gob still = gob(id);
        note("the " + what + " came off the shoulder but is still a separate object"
             + ((still == null) ? "" : (" at " + still.rc.floor(MCache.tilesz)))
             + " — it went on the ground, not into the "
             + Gobs.shortName(Gobs.name(vehicle)) + ". Is it full?");
        return false;
    }

    /**
     * The raw state byte a gob is wearing, as the client's own fullness
     * highlight reads it — {@code sdt.checkrbuf(0)}, the "rbuf" the object
     * inspector shows.
     *
     * @return -1 when there is nothing to read.
     */
    public static int rbuf(Gob g) {
        if (g == null) return -1;
        try {
            haven.ResDrawable rd = g.getattr(haven.ResDrawable.class);
            if (rd == null || rd.sdt == null) return -1;
            return rd.sdt.checkrbuf(0);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /**
     * Is this wheelbarrow carrying something?
     *
     * Known values, given rather than guessed: 0 empty and not being pulled,
     * 1 empty and being pulled, 6 full and not being pulled, 7 full and being
     * pulled. So the low bit is whether we have hold of it and the rest is
     * whether there is anything in it — which is the question, and it is
     * answerable the instant the barrow is on screen. No learning, no
     * bookkeeping, no remembering which end of the boat it came out of.
     *
     * @return null when the state cannot be read at all.
     */
    public static Boolean barrowLoaded(Gob g) {
        int v = rbuf(g);
        if (v < 0) return null;
        return ((v & ~1) != 0) ? Boolean.TRUE : Boolean.FALSE;
    }

    /** Have we got hold of it — the low bit of the same byte. */
    public static Boolean barrowHeld(Gob g) {
        int v = rbuf(g);
        if (v < 0) return null;
        return ((v & 1) != 0) ? Boolean.TRUE : Boolean.FALSE;
    }

    private Gob gob(long id) {
        try {
            return gui.ui.sess.glob.oc.getgob(id);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ── The renderer's hit test ──────────────────────────────────────────────

    /**
     * Every screen point that lies over this vehicle's body, from where the
     * camera currently is.
     *
     * Sized from the vehicle's own collision outline. Never from a table of
     * numbers per hull: a guessed extent sweeps half a knarr or sweeps the
     * water beside a dugout, and either way the failure looks like "there is
     * nothing aboard".
     */
    public List<Coord> over(Gob vehicle) {
        List<Coord> out = new ArrayList<>();
        for (Spot sp : sweep(vehicle)) out.add(sp.sc);
        return out;
    }

    /**
     * One probe point, and where it lies along the hull.
     *
     * The lattice is already built in the vehicle's OWN frame — that is what
     * makes it turn with the boat instead of describing the camera. So every
     * point in it knows how far forward or aft it is, and throwing that away on
     * the way out was the whole reason two loads aboard could not be told apart.
     * They can: one of them is nearer the bow.
     */
    public static final class Spot {
        public final Coord sc;
        /** Along the hull in its own frame. Positive is one end, negative the
         *  other, consistently — which is all "front" and "back" need to mean. */
        public final double along;
        Spot(Coord sc, double along) { this.sc = sc; this.along = along; }
    }

    public List<Spot> sweep(Gob vehicle) {
        List<Spot> out = new ArrayList<>();
        Coord3f base;
        try {
            base = vehicle.getc();
        } catch (RuntimeException e) {
            return out;
        }
        if (base == null) return out;

        double halfLong = UNKNOWN_HALF, halfWide = UNKNOWN_HALF;
        try {
            Obstacles.Box box = Obstacles.boxOf(vehicle);
            if (box != null) { halfLong = box.half.x; halfWide = box.half.y; }
        } catch (RuntimeException e) {
        }

        double c = Math.cos(vehicle.a), s = Math.sin(vehicle.a);
        for (double up = 0; up <= UP; up += STEP) {
            for (double along = -halfLong; along <= halfLong; along += STEP) {
                for (double side = -halfWide; side <= halfWide; side += STEP) {
                    float x = (float) (base.x + (along * c) - (side * s));
                    float y = (float) (base.y + (along * s) + (side * c));
                    Coord3f sc;
                    try {
                        sc = gui.map.screenxf(new Coord3f(x, y, (float) (base.z + up)));
                    } catch (RuntimeException e) {
                        continue;
                    }
                    if (sc == null) continue;
                    Coord p = new Coord((int) sc.x, (int) sc.y);
                    if (p.x < 0 || p.y < 0 || p.x >= gui.map.sz.x || p.y >= gui.map.sz.y)
                        continue;
                    out.add(new Spot(p, along));
                }
            }
        }
        return out;
    }

    /** One thing stowed on a vehicle: which mesh it is, and where it sits. */
    public static final class Load {
        public final int mesh;
        /** Mean position along the hull. Bigger is one end, smaller the other. */
        public final double along;
        /** A screen point over it, and the renderer's answer there, so it can
         *  be clicked without sweeping again. */
        public final Coord at;
        public final Object[] hit;
        Load(int mesh, double along, Coord at, Object[] hit) {
            this.mesh = mesh; this.along = along; this.at = at; this.hit = hit;
        }
        public String toString() { return String.format("mesh %d at %.1f", mesh, along); }
    }

    /**
     * Everything aboard, in order from one end of the hull to the other.
     *
     * This is what makes two identical wheelbarrows distinguishable: they have
     * no gob ids, but they are in different places, and the sweep knows where.
     * Sorted bow-to-stern so the last entry is the foremost.
     */
    public List<Load> loads(Gob vehicle) {
        List<Load> out = new ArrayList<>();
        if (vehicle == null || !canProbe()) return out;
        java.util.Map<Integer, double[]> acc = new java.util.HashMap<>();
        java.util.Map<Integer, Coord> where = new java.util.HashMap<>();
        java.util.Map<Integer, Object[]> hits = new java.util.HashMap<>();
        long by = System.currentTimeMillis() + CARGO_BUDGET_MS;
        for (Spot sp : sweep(vehicle)) {
            if (System.currentTimeMillis() > by) {
                note("gave up reading the load after " + CARGO_BUDGET_MS + "ms");
                break;
            }
            Object[] hit = probe(sp.sc);
            if (!onVehicle(hit, vehicle.id)) continue;
            int mesh = (Integer) hit[4];
            double[] a = acc.computeIfAbsent(mesh, k -> new double[2]);
            a[0] += sp.along;
            a[1]++;
            where.putIfAbsent(mesh, sp.sc);
            hits.putIfAbsent(mesh, hit);
        }
        for (java.util.Map.Entry<Integer, double[]> e : acc.entrySet()) {
            int mesh = e.getKey();
            out.add(new Load(mesh, e.getValue()[0] / e.getValue()[1],
                             where.get(mesh), hits.get(mesh)));
        }
        out.sort((a, b) -> Double.compare(a.along, b.along));
        lastCargo = out.size();
        lastCargoAt = System.currentTimeMillis();
        return out;
    }

    /** What is aboard and where, for a panel. */
    public String describeLoads(Gob vehicle) {
        List<Load> ls = lastLoads;
        if (ls == null || ls.isEmpty()) return "nothing seen aboard";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < ls.size(); i++) {
            if (i > 0) b.append(", ");
            b.append(i == ls.size() - 1 ? "FRONT " : (i == 0 ? "BACK " : ""))
             .append(String.format("%.1f", ls.get(i).along));
        }
        return ls.size() + " aboard: " + b;
    }

    private List<Load> lastLoads = null;
    public List<Load> lastLoads() { return lastLoads; }

    private Object[] probe(Coord sc) {
        try {
            return gui.map.probeAt(sc, PROBE_MS);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Did this probe land on something sitting ON the given vehicle? */
    public static boolean onVehicle(Object[] hit, long id) {
        if (hit == null || hit.length < 5) return false;
        if (!(hit[1] instanceof Integer)
            || ((Integer) hit[1]).longValue() != (int) id) return false;
        // A mesh of the vehicle is a thing on the vehicle. No mesh is the
        // vehicle itself, and clicking that boards or lifts it.
        return (hit[4] instanceof Integer) && ((Integer) hit[4]) >= 0;
    }

    /** What the character is sitting in, for a debug panel. */
    public String describe() {
        Gob v = ridden();
        if (v == null) return "on foot";
        Coord2d at = v.rc;
        return Gobs.shortName(Gobs.name(v)) + " id " + v.id
            + " at " + at.floor(MCache.tilesz)
            + " on " + haven.automated.movement.Waters.describe(gui, at.floor(MCache.tilesz));
    }

    private void note(String s) {
        if (noteSink != null) noteSink.accept(s);
    }
}
