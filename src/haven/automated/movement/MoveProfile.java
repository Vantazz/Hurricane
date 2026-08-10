package haven.automated.movement;

import haven.Coord2d;
import haven.GameUI;
import haven.Gob;
import haven.Loading;
import haven.Resource;
import haven.automated.helpers.HitBoxes;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * How the character moves right now: on foot, or encumbered by a vehicle.
 *
 * Pulling a cart changes two things that the planner cannot afford to guess at.
 * The footprint stops being the character and becomes the whole rig, so gaps
 * that were passable on foot no longer are; and ridges stop being merely
 * expensive and become genuinely impassable, since you cannot haul a cart up a
 * cliff at any price.
 *
 * Expressing that as a profile rather than as conditionals inside the planner
 * keeps the one-world-model property: {@link Nav} still just asks "how wide am
 * I and may I climb", and every bot inherits cart-awareness without knowing
 * carts exist.
 */
public class MoveProfile {
    /** Character's own collision radius in world units. */
    public static final double FOOT_RADIUS = 3.0;
    /** Vehicles live under this prefix. */
    private static final String VEHICLE_PREFIX = "gfx/terobjs/vehicle/";

    /** Config-space radius: obstacles are grown by this. */
    public final double radius;
    /** May cross ridge edges at all. */
    public final boolean cliffs;
    /** Gobs that travel with us and so must not be treated as obstacles. */
    public final Set<Long> ignore;
    public final String label;
    /** The towed vehicle, when there is one on the end of a leash rather than
     *  underneath us. Null when riding or on foot. */
    public final Cart cart;

    public MoveProfile(double radius, boolean cliffs, Set<Long> ignore, String label) {
        this(radius, cliffs, ignore, label, null);
    }

    public MoveProfile(double radius, boolean cliffs, Set<Long> ignore, String label,
                       Cart cart) {
        this.radius = radius;
        this.cliffs = cliffs;
        this.ignore = ignore;
        this.label = label;
        this.cart = cart;
    }

    public static final MoveProfile ON_FOOT =
        new MoveProfile(FOOT_RADIUS, true, Collections.emptySet(), "on foot");

    public boolean encumbered() {
        return !ignore.isEmpty();
    }

    /**
     * The same profile with the towed load treated as the solid object it is.
     *
     * The load is left out of the obstacle set while its OWN route is worked
     * out, for the obvious reason. It has no business being left out of the
     * character's: they collide with their cart exactly like anyone else's, and
     * a planner that cannot see it will send them through it and then wonder why
     * they stopped.
     */
    public MoveProfile withLoadSolid() {
        if (cart == null || !ignore.contains(cart.gobId)) return this;
        Set<Long> less = new HashSet<>(ignore);
        less.remove(cart.gobId);
        return new MoveProfile(radius, cliffs, less, label, cart);
    }

    /** The same profile, additionally ignoring these gobs. */
    public MoveProfile plusIgnore(Set<Long> extra) {
        if (extra == null || extra.isEmpty()) return this;
        Set<Long> merged = new HashSet<>(ignore);
        merged.addAll(extra);
        return new MoveProfile(radius, cliffs, merged, label, cart);
    }

    /**
     * Work out the current profile from the world.
     *
     * Two quite different attachments, which the protocol represents in opposite
     * directions and which need opposite treatment:
     *
     * <ul>
     *   <li><b>Riding.</b> The CHARACTER gets a {@link haven.Following} aimed at
     *       the vehicle, so {@code occupiedGobID} is set and the character sits
     *       in the vehicle's {@code occupants}. Character and vehicle are one
     *       rigid body; one fat radius describes it exactly.</li>
     *   <li><b>Towing.</b> The VEHICLE gets a {@link haven.Homing} aimed at the
     *       character — it is chasing us on a leash. Nothing is set on the
     *       character at all, which is why looking in {@code occupants} finds
     *       nothing when you pick up a cart and it tips up behind you. The two
     *       are not one body and a single radius cannot express it; see
     *       {@link Cart}.</li>
     * </ul>
     */
    public static MoveProfile detect(GameUI gui) {
        Gob me = (gui == null || gui.map == null) ? null : gui.map.player();
        if (me == null) return ON_FOOT;

        // Towed first: it is the common case and the one that used to be missed.
        try {
            Cart cart = Cart.towedBy(me, haven.Utils.getAllGobs(gui));
            if (cart != null) {
                Set<Long> ignore = new HashSet<>();
                ignore.add(cart.gobId);
                // The CHARACTER's own width, not the load's.
                //
                // Widening this to the load looked right — plan corridors the
                // cart can follow — and was wrong once the haul route moved to
                // CartSolve, which reasons about the load's real polygon at its
                // real pose. All this radius does now is decide where the
                // character may stand, and charging them the cart's width there
                // means a tight spot reads as having no standable ground at all:
                // stepping off a minehole into a corner and being told you are
                // enclosed, when you could have walked out and towed the cart
                // after you.
                return new MoveProfile(FOOT_RADIUS, false, ignore,
                                       "pulling " + cart.name(), cart);
            }
        } catch (RuntimeException e) {
            // fall through to riding / on foot
        }

        Gob vehicle = null;
        try {
            if (me.occupiedGobID != null)
                vehicle = gui.ui.sess.glob.oc.getgob(me.occupiedGobID);
            if (vehicle == null || !isVehicle(vehicle)) {
                vehicle = null;
                synchronized (me.occupants) {
                    for (Gob g : me.occupants) {
                        if (isVehicle(g)) { vehicle = g; break; }
                    }
                }
            }
        } catch (RuntimeException e) {
            return ON_FOOT;
        }
        if (vehicle == null) return ON_FOOT;

        Set<Long> ignore = new HashSet<>();
        ignore.add(vehicle.id);
        // Anything riding the vehicle (draft animals, other players) moves with
        // the rig too and must not be planned around.
        try {
            synchronized (vehicle.occupants) {
                for (Gob g : vehicle.occupants) ignore.add(g.id);
            }
        } catch (RuntimeException ignored) {
        }

        double r = Math.max(FOOT_RADIUS, extent(vehicle));
        return new MoveProfile(r, false, ignore, "riding " + name(vehicle));
    }

    private static boolean isVehicle(Gob g) {
        try {
            Resource res = g.getres();
            return res != null && res.name != null && res.name.startsWith(VEHICLE_PREFIX);
        } catch (Loading l) {
            return false;
        }
    }

    /**
     * Half-extent of a vehicle, taken from its own collision geometry rather
     * than a table of sizes — a cart, a wagon and a sleigh then all work without
     * anyone naming them.
     */
    private static double extent(Gob vehicle) {
        String rn;
        try {
            Resource res = vehicle.getres();
            if (res == null || res.name == null) return FOOT_RADIUS;
            rn = res.name;
        } catch (Loading l) {
            return FOOT_RADIUS;
        }
        HitBoxes.CollisionBoxSecondary[] boxes = HitBoxes.collisionBoxMap.get(rn);
        if (boxes == null) return FOOT_RADIUS;
        double max = 0;
        for (HitBoxes.CollisionBoxSecondary box : boxes) {
            if (box.coords == null) continue;
            for (Coord2d p : box.coords)
                max = Math.max(max, Math.hypot(p.x, p.y));
        }
        return (max > 0) ? max : FOOT_RADIUS;
    }

    private static String name(Gob vehicle) {
        try {
            Resource res = vehicle.getres();
            if (res == null || res.name == null) return "vehicle";
            String n = res.name;
            int i = n.lastIndexOf('/');
            return i < 0 ? n : n.substring(i + 1);
        } catch (Loading l) {
            return "vehicle";
        }
    }

    public String toString() {
        return String.format("%s (r=%.1f, cliffs=%s)", label, radius, cliffs);
    }
}
