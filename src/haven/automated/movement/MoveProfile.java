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
    /**
     * Sitting in something that floats.
     *
     * This inverts the terrain rules rather than adjusting them: water becomes
     * the floor and land becomes the wall. Every layer that reads tiles has to
     * agree about which way round it is, so it lives here with the rest of
     * "how am I moving" instead of being asked separately by each of them —
     * the same reason the cart's width does.
     *
     * Read from the world rather than from a list of boat names: the character
     * is riding a vehicle, and that vehicle is sitting on water. Both halves
     * are things the client can see, and neither needs a table to be kept up
     * to date as the game adds hulls.
     */
    public final boolean afloat;

    /**
     * How far the body reaches from its centre — its half-LENGTH, where
     * {@link #radius} is its half-width.
     *
     * The two are the same for a person and are not remotely the same for a
     * boat, and they answer different questions. {@code radius} decides what a
     * route may fit through, so it must be the narrow dimension. This decides
     * how far back to stand from something being clicked, so it must be the
     * long one — a stand-off measured at the width leaves half the hull inside
     * whatever is being approached.
     */
    public final double extent;

    /**
     * The body that collides with OBJECTS, as opposed to with the ground.
     *
     * These are the same thing on foot and are emphatically not the same thing
     * afloat. A boat rides up onto the shore — the terrain under it is walked at
     * the character's own width, which is why {@link #radius} is the foot radius
     * out on the water — but the hull is still a large solid object as far as a
     * tree standing on that shore is concerned, and it will bump it.
     *
     * Expressing it as one number was wrong in both directions at once. The
     * character's width against objects picks landings the hull cannot reach and
     * then stalls grinding against them; the hull's width against terrain fences
     * off every shoreline a boat is ever launched from or landed at.
     */
    public final double obstacleRadius;

    /**
     * Are we a rig — towing something, or sitting in something?
     *
     * Because solidity is not a property of the world alone. A hearth fire has
     * a footprint and no collision a person can hit: you run straight through
     * it on foot, and a cart has to go round. So "is this in the way" depends on
     * what is being moved, and there is no way to answer it from the resource.
     */
    public final boolean rig;

    public MoveProfile(double radius, boolean cliffs, Set<Long> ignore, String label) {
        this(radius, cliffs, ignore, label, null, false, radius);
    }

    public MoveProfile(double radius, boolean cliffs, Set<Long> ignore, String label,
                       Cart cart) {
        this(radius, cliffs, ignore, label, cart, false, radius);
    }

    public MoveProfile(double radius, boolean cliffs, Set<Long> ignore, String label,
                       Cart cart, boolean afloat) {
        this(radius, cliffs, ignore, label, cart, afloat, radius);
    }

    public MoveProfile(double radius, boolean cliffs, Set<Long> ignore, String label,
                       Cart cart, boolean afloat, double extent) {
        this(radius, cliffs, ignore, label, cart, afloat, extent, radius);
    }

    public MoveProfile(double radius, boolean cliffs, Set<Long> ignore, String label,
                       Cart cart, boolean afloat, double extent, double obstacleRadius) {
        this(radius, cliffs, ignore, label, cart, afloat, extent, obstacleRadius,
             (cart != null) || afloat);
    }

    public MoveProfile(double radius, boolean cliffs, Set<Long> ignore, String label,
                       Cart cart, boolean afloat, double extent, double obstacleRadius,
                       boolean rig) {
        this.rig = rig;
        this.radius = radius;
        this.cliffs = cliffs;
        this.ignore = ignore;
        this.label = label;
        this.cart = cart;
        this.afloat = afloat;
        this.extent = Math.max(radius, extent);
        this.obstacleRadius = Math.max(radius, obstacleRadius);
    }

    public static final MoveProfile ON_FOOT =
        new MoveProfile(FOOT_RADIUS, true, Collections.emptySet(), "on foot");

    public boolean encumbered() {
        return !ignore.isEmpty();
    }

    /**
     * Things that carry collision geometry and stop nothing.
     *
     * The client's obstacle layers describe where an object may not be BUILT as
     * well as where a body may not go, and nothing in the resource distinguishes
     * the two. A fishing net has a footprint and everything walks and sails
     * straight through it — so a planner that believes the geometry fences off
     * every net in the water and then reports the objective walled off, which is
     * a correct answer to a question nobody asked.
     *
     * A named list, not a rule, because there is no readable property to test.
     * Names go in only once they have been seen on screen; this one came off a
     * boat refusing to sail past one. Public and mutable so the next can be
     * added without a rebuild, since it will be found the same way.
     */
    public static final Set<String> NOT_SOLID =
        new java.util.concurrent.CopyOnWriteArraySet<>(
            java.util.Arrays.asList("gfx/terobjs/fishingnet"));

    /**
     * Is this resource an obstacle to the body currently being moved?
     *
     * Asked of the profile so that every layer which stamps or tests obstacles
     * goes through one question, and none of them has to know what the answer
     * depends on.
     */
    public boolean solid(String resName) {
        if (resName == null) return false;
        return !NOT_SOLID.contains(resName);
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
        return new MoveProfile(radius, cliffs, less, label, cart, afloat, extent, obstacleRadius);
    }

    /** The same profile, additionally ignoring these gobs. */
    public MoveProfile plusIgnore(Set<Long> extra) {
        if (extra == null || extra.isEmpty()) return this;
        Set<Long> merged = new HashSet<>(ignore);
        merged.addAll(extra);
        return new MoveProfile(radius, cliffs, merged, label, cart, afloat, extent, obstacleRadius);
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
    /**
     * The last profile worked out, without working one out.
     *
     * {@link #detect} walks every gob and drives {@link Cart}'s state machine,
     * both of which belong on the walking thread. A debug panel redraws from
     * inside a widget {@code tick}, holding {@code synchronized(ui)}, and a
     * reading taken there contends with the thread that is actually moving —
     * see trap 21. A stale answer costs nothing to look at; a live one costs
     * the client.
     */
    public static MoveProfile last() {
        MoveProfile p = latest;
        return (p == null) ? ON_FOOT : p;
    }

    private static volatile MoveProfile latest = null;

    public static MoveProfile detect(GameUI gui) {
        MoveProfile p = detect0(gui);
        latest = p;
        return p;
    }

    private static MoveProfile detect0(GameUI gui) {
        Gob me = (gui == null || gui.map == null) ? null : gui.map.player();
        if (me == null) return ON_FOOT;

        // Whatever is bolted to the body, in every branch below.
        //
        // A shouldered load stands exactly where the character stands, so left
        // in the obstacle field it is a wall drawn round them at zero range and
        // every route out of it is blocked. That is "enclosed" reported from the
        // middle of an empty beach, and it does not depend at all on how we are
        // moving — so it is answered once, here, rather than in the branch that
        // happened to notice it.
        Set<Long> onBody = shouldered(gui, me);

        // Hands do one thing at a time.
        //
        // A character with something on their shoulder is not pulling anything,
        // because the game gives them one pair of hands and both jobs need it.
        // The towing latch does not know that — it holds a belief about a cart
        // and goes on holding it — so a walk taken while carrying a log gets
        // planned as a haul, at a cart's width, against a cart that is parked
        // twenty feet away. It reports no way through for a load nobody is
        // pulling, and the step that only wanted to carry a log ten tiles fails.
        //
        // Whatever the latch believes, this is not arguable from the pose.
        try {
            if (me.getPoses().contains("banzai")) return afoot(onBody);
        } catch (RuntimeException e) {
            // Poses not readable yet; fall through and let the latch answer.
        }

        // What we are sitting in, before what we might be dragging.
        //
        // These two are not equally well known and must not be consulted in the
        // order that flatters the older code. Riding is STATED: the server sets
        // occupiedGobID and puts us in the vehicle's occupants, and that is
        // either so or it is not. Towing is INFERRED, from a state byte whose
        // meaning had to be learned by watching — and a hull sitting in water
        // wears a different byte from one sitting on grass, which is exactly the
        // "not wearing what a parked one wears" test. So the moment a boat was
        // launched, the latch called it a tow.
        //
        // The character was then in the boat and pulling it at the same time. A
        // foot-width profile with afloat false, so every route was planned on
        // land while floating, and a bot asking "am I afloat yet" was told no
        // from inside the boat and tried to board it again, for ever.
        //
        // Nothing is lost by asking in this order. Towing a vehicle you are
        // sitting in is not a thing that happens, and a cart behind a horse we
        // are riding homes on the HORSE, not on us, so Cart never claimed it.
        Gob vehicle = occupied(gui, me);

        // Towed next: still the common case on foot, and the one that used to be
        // missed altogether.
        try {
            Cart cart = (vehicle != null) ? null
                : Cart.towedBy(me, haven.Utils.getAllGobs(gui));
            if (cart != null) {
                Set<Long> ignore = new HashSet<>(onBody);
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

        if (vehicle == null) return afoot(onBody);

        Set<Long> ignore = new HashSet<>(onBody);
        ignore.add(vehicle.id);
        // The rider is part of the rig, not an obstacle in it.
        //
        // Riding, the vehicle IS the body: one shape, moving as one thing, and
        // the character's own hitbox sits inside it. Left in the field, that
        // hitbox is grown by the vehicle's radius like any other obstacle — so
        // the boat is charged its own width against a copy of itself sitting at
        // its centre, every cell around the start comes out blocked, and the
        // walker reports being enclosed while floating in open water.
        //
        // Added explicitly rather than relying on the occupants list, which is
        // known not to keep up: it does not reliably drop people who have got
        // out, so it cannot be trusted to reliably contain the one who is in.
        ignore.add(me.id);
        // Anything else riding along (draft animals, other players) moves with
        // the rig too and must not be planned around.
        try {
            synchronized (vehicle.occupants) {
                for (Gob g : vehicle.occupants) ignore.add(g.id);
            }
        } catch (RuntimeException ignored) {
        }

        // Afloat is a question about the ground, not about the vehicle.
        //
        // A rowboat on a trailer and a rowboat on a lake are the same
        // resource, and a cart is a cart wherever it is; what decides whether
        // land is a wall is what the thing we are sitting in is currently
        // sitting on. Asked of the vehicle rather than of the character
        // because the character's own position lags it slightly while boarding,
        // and a moment of "on land" would replan the whole route ashore.
        boolean floating = false;
        try {
            // Two conditions, and the second is a safety catch.
            //
            // Afloat inverts the world — land becomes wall — so getting it
            // wrong in the TRUE direction is far worse than getting it wrong in
            // the false direction. A stall is loud; a character routing over
            // land as though sailing is silent.
            //
            // The first condition is the real one: the thing we are in is
            // sitting on water. The second guards against being wrong about
            // WHICH thing we are in. A wheelbarrow stowed in a boat sits on
            // water too, so a misread that named the barrow would report afloat
            // while the character stood on the beach. Whatever we are riding is
            // underneath us; if it is not, we are not riding it, whatever the
            // occupancy flags say.
            boolean onWater = Waters.sailable(gui, vehicle.rc.floor(haven.MCache.tilesz));
            boolean underUs = me.rc.dist(vehicle.rc) <= (1.5 * haven.MCache.tilesz.x);
            floating = onWater && underUs;
        } catch (RuntimeException e) {
        }

        // Afloat, the body is still the CHARACTER.
        //
        // This looked wrong and is not. A boat is plainly a big object, so it
        // seemed obvious that a boat had to be routed as one — first at its
        // half-diagonal, then at its half-width when that fenced off every
        // shore. Both are wrong, because the size never mattered: the server
        // moves the character and the hull follows, so what has to fit through a
        // gap is a person.
        //
        // Everything that went wrong here followed from getting that backwards,
        // and each symptom looked like a separate bug. Enclosed the moment the
        // boat was launched, because land grown by a hull's radius swallows
        // every bank a boat is launched from. Then no landing anywhere, because
        // the water close enough to hop ashore from is exactly the water a fat
        // radius forbids. Then good landing spots the boat "could not be brought
        // onto" — same wall, reported from the other side.
        //
        // What afloat genuinely changes is the GROUND, not the body: water is
        // the floor and land is the wall. That inversion is real and stays.
        //
        // Only afloat. Whether a wagon on a road needs its own width is a
        // separate question that nothing here has tested, so the answer for land
        // vehicles is left exactly as it was.
        // Three measurements of one hull, and each answers a different question.
        //
        //   beam  — what must fit between two objects. The narrow dimension,
        //           because a hull travels along its length.
        //   reach — how far it sticks out from its centre, for standing back
        //           from something being clicked.
        //   ground— what the TERRAIN charges. Afloat that is the character:
        //           a boat rides up onto the shore.
        //
        // Using reach where beam belongs grows every object by a tile and a
        // half, and a boat is against the shore whenever any of this matters —
        // so the start cell and everything the escape search can see come out
        // blocked, and the walker reports being enclosed in open water.
        double beam = Math.max(FOOT_RADIUS, halfWidth(vehicle));
        double reach = Math.max(beam, extent(vehicle));
        double ground = floating ? FOOT_RADIUS : reach;
        return new MoveProfile(ground, false, ignore, "riding " + name(vehicle)
                               + (floating ? " (afloat: ground as the character, "
                                           + "objects at the beam)" : ""),
                               null, floating, reach, beam, true);
    }

    /**
     * The vehicle the character is sitting in, or null.
     *
     * Public because {@link haven.automated.bot.Vehicles} needs exactly this
     * answer and the two must not be able to differ. When they did — the bot
     * asking "am I aboard" and getting yes, the planner asking "am I riding" and
     * getting no — the result was a bot climbing into a boat it was already in,
     * several hundred times a second.
     */
    public static Gob occupied(GameUI gui, Gob me) {
        if (gui == null || me == null) return null;

        // Which way the attachment points is the answer.
        //
        // Riding puts a Following on the CHARACTER aimed at the vehicle: we
        // hang off the boat, so the boat carries us. Pushing a wheelbarrow is
        // the other way round — the barrow hangs off us. Both set
        // occupiedGobID, and once the barrow is stowed IN the boat they are at
        // the same spot, so neither the id nor the distance can tell them
        // apart. The direction can, and it is stated rather than inferred.
        try {
            haven.Moving mv = me.getattr(haven.Moving.class);
            if (mv instanceof haven.Following) {
                Gob v = gui.ui.sess.glob.oc.getgob(((haven.Following) mv).tgt);
                if (v != null && isVehicle(v)) return v;
            }
        } catch (RuntimeException e) {
        }

        Gob best = null;
        // The weak claim gets the tight range.
        //
        // occupiedGobID is not taken back reliably when you step out of a boat,
        // and the hop only puts you a tile clear of it — so at RIDE_RANGE this
        // went on reporting us aboard after we had plainly got out. Vehicles.leave
        // then waited out its full timeout, gave up, walked to the next landing
        // and did it again, for as many landings as it had. Something we are
        // sitting IN is underneath us, not a tile away; the generous range
        // belongs to the authoritative checks above, which have to tolerate the
        // lag while boarding.
        double bestD = UNDER_US * haven.MCache.tilesz.x;
        // Anything hanging off US is something we are pushing or carrying, and
        // is never something we are riding in.
        Set<Long> ours = shouldered(gui, me);

        // A vehicle we are riding has US in ITS occupants.
        //
        // That is the direction the relationship is stored in, and the old code
        // read it backwards — it looked for vehicles inside `me.occupants`,
        // which is the list of things riding on the CHARACTER. A wheelbarrow
        // ends up there and a boat we are sitting in does not, so the reading
        // named the barrow every time.
        try {
            for (Gob g : haven.Utils.getAllGobs(gui)) {
                if (g.id == me.id || !isVehicle(g) || ours.contains(g.id)) continue;
                if (g.rc.dist(me.rc) > RIDE_RANGE * haven.MCache.tilesz.x) continue;
                synchronized (g.occupants) {
                    for (Gob o : g.occupants) {
                        if (o != null && o.id == me.id) return g;
                    }
                }
            }
        } catch (RuntimeException e) {
        }
        try {
            java.util.List<Gob> claims = new java.util.ArrayList<>();
            if (me.occupiedGobID != null) {
                Gob v = gui.ui.sess.glob.oc.getgob(me.occupiedGobID);
                if (v != null) claims.add(v);
            }
            synchronized (me.occupants) {
                claims.addAll(me.occupants);
            }
            // Whatever we are in is where we are.
            //
            // Both of these claims go stale, and a stale one is not harmless.
            // Taking hold of a wheelbarrow makes the client call it occupied,
            // and putting it in the boat does not always take that back — so a
            // character sitting in a rowboat was reported as riding a barrow
            // four tiles away on the beach. Everything downstream then followed
            // correctly from that: the boat was approached at the barrow's
            // width, boarding returned "already aboard" without boarding, and
            // afloat came back false because a barrow on sand is not on water.
            //
            // A vehicle you are in cannot be somewhere else. That is not a
            // heuristic, it is what riding means, and it settles both claims
            // without having to know which of them lies.
            for (Gob g : claims) {
                if (g == null || g.id == me.id || !isVehicle(g)) continue;
                if (ours.contains(g.id)) continue;      // we push it; it does not carry us
                double d;
                try {
                    d = g.rc.dist(me.rc);
                } catch (RuntimeException e) {
                    continue;
                }
                if (d < bestD) { bestD = d; best = g; }
            }
        } catch (RuntimeException e) {
        }
        return best;
    }

    /** How far a vehicle that LISTS US as an occupant may be and still count.
     *  Generous, because positions lag each other while boarding. */
    private static final double RIDE_RANGE = 3;
    /** How far a merely-claimed vehicle may be. Tight: a thing we are sitting
     *  in is underneath us, and this claim is the one that goes stale. */
    private static final double UNDER_US = 1.2;

    /** On foot, but possibly holding something that must not be walked around. */
    private static MoveProfile afoot(Set<Long> onBody) {
        if (onBody.isEmpty()) return ON_FOOT;
        return new MoveProfile(FOOT_RADIUS, true, onBody, "on foot, carrying");
    }

    /**
     * Everything strapped to the character's own body.
     *
     * This is read, not inferred. Lifting something makes the server attach it
     * to a bone of the lifter, and the client is told so directly: the LOAD gets
     * a {@link haven.Following} whose {@code tgt} is the character and whose
     * {@code xfname} names the bone it hangs off. So the question "what am I
     * carrying" has an exact answer at any instant, for any character, with no
     * pose to read, no distance threshold, and no bookkeeping that a bot could
     * forget to do.
     *
     * That last point is the whole reason this exists. {@link Carry} records
     * what it lifts, which covers everything a bot picks up while running and
     * nothing it was already holding when it started — and a bot handed a boat
     * at startup is the normal way to begin a trip. The walker then planned
     * around a hull sitting at zero range from the character and reported being
     * enclosed without taking a step.
     *
     * Note the direction. Riding is the mirror image: a {@code Following} on
     * the CHARACTER aimed at the vehicle. Only attachments aimed at us are ours.
     */
    public static Set<Long> shouldered(GameUI gui, Gob me) {
        Set<Long> out = new HashSet<>();
        if (gui == null || me == null) return out;
        try {
            for (Gob g : haven.Utils.getAllGobs(gui)) {
                if (g.id == me.id) continue;
                haven.Moving mv;
                try {
                    mv = g.getattr(haven.Moving.class);
                } catch (RuntimeException e) {
                    continue;
                }
                if (!(mv instanceof haven.Following)) continue;
                if (((haven.Following) mv).tgt != me.id) continue;
                out.add(g.id);
            }
        } catch (RuntimeException e) {
        }
        return out;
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


    /**
     * Half the vehicle's narrow dimension, from its own collision geometry.
     *
     * The figure for "what has to fit between two things", because a hull
     * travels along its length — so what passes between a pair of trees is its
     * beam, not its bow-to-stern. Charging the half-diagonal instead grows every
     * object by a tile and a half, and since a boat is normally right up against
     * the shore when any of this matters, the start cell and everything the
     * escape search can reach come out blocked: enclosed, in open water, again.
     *
     * The box is taken in the vehicle's OWN frame, where the outline is stored,
     * so "narrow" means narrow across the beam however the hull is pointing.
     * Same reasoning as {@link Cart#halfWidth}, which has always done this for
     * loads on the end of a rope.
     */
    private static double halfWidth(Gob vehicle) {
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
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        for (HitBoxes.CollisionBoxSecondary box : boxes) {
            if (box.coords == null) continue;
            for (Coord2d p : box.coords) {
                minX = Math.min(minX, p.x); minY = Math.min(minY, p.y);
                maxX = Math.max(maxX, p.x); maxY = Math.max(maxY, p.y);
            }
        }
        if (minX > maxX) return FOOT_RADIUS;
        return Math.max(FOOT_RADIUS, Math.min(maxX - minX, maxY - minY) / 2);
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
        return String.format("%s (ground r=%.1f, objects r=%.1f, reach=%.1f, cliffs=%s, afloat=%s)",
                             label, radius, obstacleRadius, extent, cliffs, afloat);
    }
}
