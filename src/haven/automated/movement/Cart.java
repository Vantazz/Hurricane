package haven.automated.movement;

import haven.Coord2d;
import haven.Gob;
import haven.Loading;
import haven.Resource;
import haven.automated.helpers.HitBoxes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A towed vehicle, and where it ends up when you walk.
 *
 * A cart is not part of the character's body, and treating it as one — a single
 * fat disc with the two of them inside — is wrong in both directions. It is too
 * strict standing still, because the character can circle the cart freely
 * without shifting it at all; and too lax while moving, because the cart cuts
 * the inside of every corner and hits things the character has already walked
 * safely past.
 *
 * What actually happens is a leash. The cart holds still while the character
 * stays within some radius of it, and the moment the character leaves that
 * radius the cart is dragged straight towards them, coming to rest on the line
 * between the two at exactly that distance. Nothing about the character's
 * heading enters into it, and no turning circle is involved: the cart's pose is
 * a pure function of where the character has been.
 *
 * That is the useful part. Given a proposed path there is exactly one place the
 * cart will be at each step, so the whole route can be checked before a single
 * step of it is walked — no search over cart angles, no new state space. The
 * planner keeps routing the character, and this says where the load goes.
 */
public class Cart {
    /** How finely the outline is sampled when testing for a collision. Under
     *  one nav cell, so a corner cannot slip between two samples. */
    private static final double SAMPLE = 2.0;
    /** Nothing sane tows on a longer rope than this; caps a bad measurement. */
    private static final double MAX_LEASH = 4 * haven.MCache.tilesz.x;
    /** Assumed half-extent before the real hitbox is known. */
    private static final double UNKNOWN_HALF_EXTENT = haven.MCache.tilesz.x;

    /**
     * Measured leash length per vehicle resource.
     *
     * The radius is the server's business and is not published anywhere the
     * client can read, so it is measured — but measured at the right moment,
     * which is the only moment that means anything.
     *
     * The obvious reading, the furthest the character has ever been from the
     * load, is not the leash. It is the leash plus however far the load was
     * lagging at the time, and while running that lag is substantial. Taking it
     * as the radius makes the simulation believe the load stays put through
     * stretches where it is really being dragged along — so runs that haul the
     * cart into a wall are checked as though the cart never moved, and pass.
     *
     * The leash is the distance at which the load STARTS to move, and the client
     * is told exactly when that happens: a {@link haven.Homing} appears on it.
     * The separation at that instant is the radius, near enough, and the
     * smallest such reading is the best of them.
     */
    private static final Map<String, Double> leashes = new HashMap<>();

    /**
     * How close the load ends up, once it has finished moving.
     *
     * Not the same number as the leash, and assuming it was is what made small
     * pulls overshoot. Stepping a unit outside the circle does not shift the
     * load a unit: it lunges, and comes to rest nearer than the radius that set
     * it off. Two distances, then — one that starts it, one that stops it — and
     * a plan built on only the first asks the character to walk a certain
     * distance to move the load a certain distance, gets more movement than it
     * asked for, overshoots, corrects, overshoots the other way.
     *
     * Measured at the other end of the same event the leash is measured at: the
     * separation once the load stops, which is when its {@link haven.Homing}
     * goes away.
     */
    private static final Map<String, Double> settles = new HashMap<>();
    /** Whether the latched load was already under way last time we looked, so
     *  the moments it starts and stops can both be told from the fact that it
     *  is moving. */
    private static boolean wasHoming = false;

    /**
     * The drawable state a vehicle wears while it is on the rope.
     *
     * A cart looks entirely different when it is being pulled — it tilts up
     * behind the character, and sits flat on the ground when it is not. That is
     * a rendering state, and for a vehicle the render comes from a
     * {@link haven.ResDrawable}, whose {@code sdt} is what the server sends to
     * choose between such variants. It is not a pose: poses belong to composite
     * models, which is why asking a cart for them returns nothing at all and
     * told us nothing at all.
     *
     * Which value means "tilted" is not written down anywhere, so it is learned
     * rather than guessed: whenever a cart is seen with a {@link haven.Homing}
     * on it — beyond doubt being dragged — whatever state it is wearing goes in
     * here. From then on that state alone identifies a load on the rope, with no
     * need to move, no probe, and no waiting to see what follows.
     */
    private static final java.util.Set<Integer> towedLook = new java.util.HashSet<>();
    /** Masks seen on a vehicle that was definitely NOT on the rope, so one
     *  common to both is struck off rather than trusted. */
    private static final java.util.Set<Integer> looseLook = new java.util.HashSet<>();
    /** What each vehicle was last seen wearing. A change on one gob is a change
     *  of state, whatever the value means, because what a thing is made of does
     *  not change while you are looking at it. */
    private static final Map<Long, Integer> lastLook = new HashMap<>();
    /** What each KIND of vehicle has been seen wearing while sitting on the
     *  ground. Per resource, because the state carries the material too and
     *  comparing a cart against a plow would be comparing what they are made
     *  of rather than what they are doing. */
    private static final Map<String, java.util.Set<Integer>> looseByRes = new HashMap<>();


    /**
     * The animation mask the server has set on this gob, or null if it has none.
     *
     * This is the actual mechanism behind the tilt, not a proxy for it. A
     * vehicle draws through a {@link haven.SkelSprite}, which keeps the mask in
     * {@code curfl} and uses it in {@code chposes} to decide which of the
     * resource's pose layers are switched on — {@code (mask & (1 << pose.id))}.
     * Tilted up behind the character and flat on the ground are two such poses,
     * so the two states differ in one bit of this number and in nothing else the
     * client can see.
     *
     * With no server state at all the mask is {@code 0xffff0000}: every pose
     * whose id is negative, which is the resource's own idea of at rest. So a
     * vehicle wearing anything else has been told to look like something in
     * particular, and for a cart there is only one something.
     */
    private static Integer look(Gob g) {
        try {
            haven.ResDrawable rd = g.getattr(haven.ResDrawable.class);
            if (rd == null) return null;
            // A skeletal sprite has already decoded it; anything else has not,
            // so decode it the same way the sprite would. A cart turns out to
            // be the latter — its state arrives as a single byte, one for
            // sitting on the ground and another for tilted up on the rope.
            if (rd.spr instanceof haven.SkelSprite)
                return ((haven.SkelSprite) rd.spr).curfl;
            if (rd.sdt == null) return null;
            haven.MessageBuf b = rd.sdt.clone();
            return b.eom() ? AT_REST : haven.Sprite.decnum(b);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The mask a resource wears when the server has said nothing about it. */
    private static final int AT_REST = 0xffff0000;

    public final long gobId;
    public final String res;
    /**
     * Collision outlines in the vehicle's own frame, unrotated.
     *
     * Kept as separate polygons rather than one vertex list, because a
     * collision layer may carry several ({@code Resource.Obstacle.p} is
     * {@code Coord2d[][]}). Concatenating them would describe a shape that
     * jumps from the end of one to the start of the next, and the edges being
     * sampled would include long diagonals through empty air — collisions
     * reported for obstacles that aren't there. A cart happens to use one, so
     * this costs nothing today and is simply correct.
     */
    private final Coord2d[][] outline;
    /** How far the character may get before the load starts moving. */
    public final double leash;
    /** How far behind the character the load comes to rest, once it has moved.
     *  Never more than the leash, and usually less. */
    public final double settle;

    private Cart(long gobId, String res, Coord2d[][] outline, double leash, double settle) {
        this.gobId = gobId;
        this.res = res;
        this.outline = outline;
        this.leash = leash;
        this.settle = settle;
    }

    /**
     * The vehicle currently being towed by {@code me}, or null.
     *
     * Towing is a {@link haven.Homing} on the VEHICLE aimed at the character —
     * the cart is chasing us. It is emphatically not the rider relationship:
     * that one is a {@link haven.Following} on the character aimed at the
     * vehicle, which is why looking in {@code occupants} finds nothing when you
     * pick up a cart and it tips up behind you.
     */
    /**
     * Which vehicle we are towing, latched.
     *
     * {@link haven.Homing} is a Moving attribute, so the server only sends it
     * while the cart is actually in motion and drops it the moment the cart
     * comes to rest. Reading it directly therefore says "towing" while walking
     * and "on foot" whenever you stop — which is exactly backwards for a
     * planner, since the interesting decisions all get made standing still.
     *
     * So the sighting is latched: once a cart has been seen homing on us it is
     * held as ours until there is real evidence otherwise, which is it being
     * further away than the leash can stretch to.
     */
    private static long latchGob = 0;
    private static long latchFor = 0;
    /** Survives losing the load, so there is something to go back for. */
    private static long lastGob = 0;
    /** A load we watched come off the rope. Near it and wearing the towed
     *  state is not enough to call it ours again. */
    private static long shedGob = 0;
    /** Slack past the leash before a cart counts as let go rather than lagging. */
    private static final double DROPPED_SLACK = haven.MCache.tilesz.x;
    /** How far off a vehicle must be before it counts as certainly parked.
     *  Well past any rope, so a lagging load is never mistaken for scenery. */
    private static final double LOOSE_LESSON = (MAX_LEASH * 2) + DROPPED_SLACK;

    /** Weight given to a new reading. Slow enough that one bad sample cannot
     *  move the estimate far, quick enough to settle within a short walk. */
    private static final double EMA_ALPHA = 0.25;

    private static double ema(Double have, double now) {
        return (have == null) ? now : (have * (1 - EMA_ALPHA)) + (now * EMA_ALPHA);
    }

    /**
     * Who is on the rope — asked as often as anyone likes.
     *
     * What is behind this is a state machine, not a query. It remembers what
     * each load was wearing last time so it can tell a change from a still, and
     * that only means anything if it is driven once per change. The movement
     * layer does exactly that, once a tick, from one thread, which is why it has
     * always read correctly.
     *
     * A bot polling it several times a second from its own thread drives the
     * same machine much harder, and the readings in between are not new
     * information — they are the same instant, read again, with the memory of
     * the previous instant overwritten each time. That is enough to lose a
     * transition, and losing the wrong one taught a parked cart's look as
     * meaning towed.
     *
     * So the reading is worked out at most a few times a second and shared. The
     * answer is no staler than the thing it describes, extra callers cost
     * nothing, and there is exactly one writer of the memory again.
     */
    public static synchronized Cart towedBy(Gob me, Iterable<Gob> gobs) {
        long now = System.currentTimeMillis();
        long who = (me == null) ? 0 : me.id;
        if (who == evalFor && (now - evalAt) < EVAL_MS) return evalWas;
        Cart r = evaluate(me, gobs);
        evalAt = now; evalFor = who; evalWas = r;
        return r;
    }

    /** How long a reading stands for. Well under the time anything it describes
     *  takes to change, and well over the rate a caller can usefully ask. */
    private static final long EVAL_MS = 200;
    private static long evalAt = 0, evalFor = 0;
    private static Cart evalWas = null;

    private static Cart evaluate(Gob me, Iterable<Gob> gobs) {
        load();
        if (me == null) { latchGob = 0; wasHoming = false; return null; }

        Gob homing = null, latched = null;
        for (Gob g : gobs) {
            if (g.id == me.id) continue;
            if (latchGob != 0 && g.id == latchGob && latchFor == me.id) latched = g;
            haven.Moving mv;
            try {
                mv = g.getattr(haven.Moving.class);
            } catch (RuntimeException e) {
                continue;
            }
            if (!(mv instanceof haven.Homing)) continue;
            if (((haven.Homing) mv).tgt != me.id) continue;
            if (isVehicleRes(resName(g))) { homing = g; break; }
        }

        // Remember what everything is wearing, before deciding anything from it.
        java.util.Map<Long, Integer> nowLook = new HashMap<>();
        for (Gob g : gobs) {
            if (g.id == me.id || !isVehicleRes(resName(g))) continue;
            Integer v = look(g);
            if (v != null) nowLook.put(g.id, v);
        }

        // Learn the at-rest look from vehicles that plainly are not on a rope.
        //
        // There are usually a few parked about, and each one is a free lesson:
        // whatever they are wearing is what "sitting on the ground" looks like.
        // That is what makes the answer available without moving — one state is
        // learned from the scenery, so the other needs no demonstration.
        for (Gob g : gobs) {
            if (g.id == me.id || !isVehicleRes(resName(g))) continue;
            // Never our own load, however far off it has got. A cart left
            // behind mid-haul is still wearing the towed state, and one lesson
            // like that poisons the reference permanently: the towed value gets
            // filed as "what a parked cart looks like", and from then on
            // nothing is ever recognised again. Which is what a detector that
            // worked and then stopped looks like.
            if (lastGob != 0 && g.id == lastGob) continue;
            if (me.rc.dist(g.rc) <= LOOSE_LESSON) continue;
            Integer rest = look(g);
            if (rest == null || towedLook.contains(rest)) continue;
            looseLook.add(rest);
            looseByRes.computeIfAbsent(resName(g), k -> new java.util.HashSet<>())
                      .add(rest);
        }

        if (homing != null && homing.id == shedGob) shedGob = 0;

        // And what a load on the rope looks like, from one that certainly is.
        if (homing != null) {
            Integer seen = look(homing);
            if (seen != null && seen != AT_REST) learnTowed(resName(homing), seen);
        }

        // And recognise one by its look alone, which needs no movement at all.
        //
        // Kept SEPARATE from the homing sighting, and that separation matters.
        // The two answer different questions: the look says whether a load is
        // on the rope, while a homing says it is on the rope AND moving right
        // now. The distances are only meaningful at the moments of moving —
        // starting is where the leash is read, stopping is where the settle
        // is — so feeding a look-based sighting into them records the
        // separation of a cart standing still beside us, which is not a leash
        // and not a settle and drags both estimates down to nothing.
        Gob byLook = null;
        if (homing == null) {
            for (Gob g : gobs) {
                if (g.id == me.id || !isVehicleRes(resName(g))) continue;
                if (g.id == shedGob) continue;      // on the ground until shown otherwise
                if (me.rc.dist(g.rc) > MAX_LEASH + DROPPED_SLACK) continue;
                Integer seen = look(g);
                if (seen == null) continue;
                String rn = resName(g);

                // What a parked one of ITS OWN kind wears, not what any vehicle
                // anywhere has been seen wearing.
                //
                // The two sets are not interchangeable. The per-kind one is
                // evidence; the global one is a pile of every state ever
                // observed on anything, and one bad lesson in it is permanent
                // and total. A load left behind while its identity had been
                // wiped is exactly such a lesson: it is far away, so it teaches
                // "this is what a parked cart looks like" — while wearing the
                // towed state. From that moment the towed state IS a parked
                // state as far as this test is concerned, every cart reads as
                // sitting on the ground, and a detector that worked yesterday
                // never fires again.
                //
                // So the kind's own record decides where there is one, and the
                // global pile only stands in where there is nothing better.
                // Which lets the sighting through, and the sighting is what
                // corrects the record: proving a value means towed strikes it
                // out of loose on the way past.
                java.util.Set<Integer> restKnown = looseByRes.get(rn);
                boolean haveRest = (restKnown != null) && !restKnown.isEmpty();
                if (haveRest ? restKnown.contains(seen) : looseLook.contains(seen))
                    continue;

                // A value we have never seen is NOT evidence of towing.
                //
                // That state carries the material as well — which is why a
                // plow reads differently from a cart and always will. Treating
                // anything unfamiliar as "must be tilted" therefore reads a
                // different WOOD as a load on the rope, which is precisely the
                // mistake worth avoiding.
                //
                // Two things do count. A value already proven to mean towed,
                // seen with a homing on it. Or this very gob's own value having
                // CHANGED since we last looked at it — material does not change,
                // so on a cart standing beside us that is a lift, and it is
                // readable the instant it happens without anything moving.
                // A change is a change. It is not a lift.
                //
                // "This gob's own state changed, so it was picked up" is only
                // half true and the other half is ruinous: putting a cart DOWN
                // changes its state by exactly the same amount, so the drop
                // teaches the resting look as meaning towed. From then on a cart
                // sitting on the ground reads as held, letting go of one can
                // never be noticed, and the record says so in as many words —
                // proven=true on the parked value, with the parked set emptied
                // because learning a value as towed strikes it out of rest.
                //
                // What direction a change was in is knowable, but only from the
                // side we already have a name for: a load that has just STOPPED
                // wearing what a parked one wears has been lifted. Changing to
                // something unrecognised, from something unrecognised, says
                // nothing at all and is left alone.
                Integer had = lastLook.get(g.id);
                boolean changed = (had != null) && !had.equals(seen)
                    && haveRest && restKnown.contains(had);

                // Or: this KIND of vehicle has been seen parked, and this one
                // is not wearing what a parked one wears.
                //
                // I took this out on the grounds that it made recognising your
                // cart depend on other carts being about. That was the wrong
                // reading of it. The reference is any sighting of the same kind
                // at rest — including your own cart, before you walked up and
                // picked it up, which is how every haul begins. Other carts are
                // a convenience, not a requirement.
                //
                // And materials are not the objection they looked like: they
                // live in the VarMats attribute, which every one of these gobs
                // carries separately. What is left in the state byte is the
                // state.
                // ...and that is NOT enough on its own.
                //
                // "This kind has been seen parked and this one looks different"
                // reads every unfamiliar state as a tow. Every vehicle has more
                // states than parked-and-tilted — a boat afloat, a boat on
                // grass, a cart with something in it — so standing near any of
                // them was enough to be told we were hauling it.
                //
                // What that cost: a bot that had just set its boat down at the
                // hearth latched onto a vehicle standing nearby, switched to
                // TOWING, and asked the router for a haul route to the tackle
                // cupboards. "No way through for the cart", for a cart nobody
                // was touching, on a walk that had nothing to do with carts.
                //
                // Being near a load that looks unusual is not evidence of
                // towing it. Two things are, and both are kept: a state already
                // PROVEN to mean towed by a homing sighting, and this gob's own
                // state having changed out of a known parked look, which is a
                // lift happening in front of us. An unfamiliar state is simply
                // unfamiliar.
                if (!towedLook.contains(seen) && !changed) continue;
                // Whichever way it was worked out, it is worth keeping: once
                // written down, the next session knows it outright and none of
                // this reasoning has to happen again.
                if (changed) learnTowed(rn, seen);
                // Either a state already proven to mean towed, or one the server
                // has set for reasons of its own — and a cart has only the one
                // reason. A load standing tilted behind us is not a subtle
                // thing, and the alternative is asking it to move before anyone
                // can say what it is doing.
                byLook = g;
                break;
            }
        }

        // Committed only after everything has been decided from it, so a
        // change is noticed once rather than erased by the act of looking.
        lastLook.putAll(nowLook);

        Gob cart = (homing != null) ? homing : (byLook != null) ? byLook : latched;
        if (cart == null) {
            // Not in the gob list right now. That is not evidence of anything:
            // ids are stable object identity, and the same cart comes back under
            // the same id once its grid is loaded again — which is exactly what
            // happens for a second or two on either side of a portal. Dropping
            // the latch here would make every level change look like the cart
            // being left behind.
            return null;
        }

        String rn = resName(cart);
        if (!isVehicleRes(rn)) { latchGob = 0; return null; }

        // Put it down and it is down.
        //
        // The look tells both halves of the story, and only one of them was
        // being read. A load that has been lowered goes back to wearing the
        // at-rest state, but the latch held on regardless — so the walker went
        // on believing it was hauling something that was sitting on the ground
        // beside it, and planned every route for a cart it was not pulling.
        //
        // Only a KNOWN at-rest look counts. Anything unrecognised is left alone,
        // because "not a state we have seen before" is not evidence of anything,
        // and letting it drop the latch would undo the towing detection the
        // moment a cart wore something unexpected.
        // By its own kind's record, for the same reason as above.
        //
        // Fixing only the first of these two tests fixed nothing. This one runs
        // on the cart that test just picked out: it works out from the per-kind
        // record that the load is up, hands it over, and then this asks the
        // global pile whether that same state means "sitting on the ground",
        // gets told yes by a single bad lesson, and drops it on the spot. The
        // recogniser reaches the right answer and then throws it away one line
        // later — which is the detector that reads odd=true and reports on foot.
        java.util.Set<Integer> ownRest = looseByRes.get(rn);
        boolean knowRest = (ownRest != null) && !ownRest.isEmpty();
        Integer worn = look(cart);
        if (worn != null && (knowRest ? ownRest.contains(worn) : looseLook.contains(worn))) {
            // Only if there is one. The latch is cleared by any tick that
            // cannot see the player — which is every tick for a moment after a
            // level change — so assigning it wholesale here writes a zero over
            // the very identity that is about to be needed, and the load left on
            // the far side of the doorway becomes a thing nobody can name.
            if (latchGob != 0) lastGob = latchGob;
            latchGob = 0;
            wasHoming = false;
            return null;
        }

        double reach = me.rc.dist(cart.rc);
        Coord2d[][] shape = outlineOf(rn);
        Double known = leashes.get(rn);

        // The instant it starts moving, and only that instant. Once it is under
        // way the separation is the leash plus the lag, and the lag is whatever
        // the server felt like; once it has stopped the separation is whatever
        // the character wandered to inside the radius. Neither is the radius.
        boolean starting = (homing != null) && !wasHoming;
        boolean stopping = (homing == null) && wasHoming;
        wasHoming = (homing != null);

        // Averaged, not minimised.
        //
        // Taking the smallest reading ever seen looked like the careful choice —
        // sampling lags, so an observation can only overstate the distance, so
        // the minimum must be closest to the truth. It is not, because not every
        // reading is of the same thing: the load gets nudged, shoved, caught on
        // something, and any one freak sample drags the estimate down for good
        // and never lets it back up. The result was a believed leash well under
        // the distance the load was plainly trailing at, and three separate
        // decisions taking their orders from it — whether we are behind the
        // load, how far past a waypoint to walk, how wide to stand off.
        //
        // An average of recent readings drifts to the right answer and, more to
        // the point, drifts back when a reading was rubbish.
        if (starting && reach <= MAX_LEASH && reach >= extent(shape))
            leashes.put(rn, ema(known, reach));
        known = leashes.get(rn);

        Double rest = settles.get(rn);
        if (stopping && reach <= MAX_LEASH && reach >= extent(shape) * 0.5)
            settles.put(rn, ema(rest, reach));
        rest = settles.get(rn);

        // Priors, until the character has walked far enough to say otherwise.
        double leash = (known == null) ? 2.0 * haven.MCache.tilesz.x : known;
        double settle = (rest == null) ? leash * 0.9 : rest;
        // The load cannot come to rest further out than the distance that sets
        // it moving; if the readings say so, the readings are what is wrong.
        if (settle > leash) leash = settle;

        // Neither can be smaller than the load is.
        //
        // These are measured, so they drift, and there is nothing in the
        // measurement to stop them drifting somewhere impossible. A leash
        // shorter than the load's own size means every position derived from
        // it — where to stand, where to walk round to — lands inside the cart,
        // and the character spends the rest of the walk clicking at the middle
        // of the thing they are pulling. The load's size is not a measurement;
        // it is known, and it is a floor.
        double floor = extent(shape) + MoveProfile.FOOT_RADIUS + 2.0;
        if (leash < floor) leash = floor;
        if (settle < floor) settle = floor;
        if (settle > leash) settle = leash;

        // Too far to be on any rope, so whatever it is wearing is not the
        // towed look. Worth recording: a state that turns up on a loose cart as
        // well as a towed one identifies nothing, and is better struck out than
        // relied upon.
        if (reach > MAX_LEASH + DROPPED_SLACK) {
            Integer seen = look(cart);
            if (seen != null) { looseLook.add(seen); towedLook.remove(seen); }
        }

        if (homing == null && byLook == null && reach > leash + DROPPED_SLACK) {
            // Off the rope — and the look agrees, or it would have said so.
            // Which id it was is exactly what is needed next — to
            // walk back and pick it up — so the towing latch is dropped but the
            // identity is not. Clearing both is why a load left behind could
            // never be fetched: by the time anyone asked what to go back for,
            // the answer had been thrown away in the same breath as the question
            // being raised.
            if (latchGob != 0) lastGob = latchGob;
            latchGob = 0;
            // And it stays off until something shows it back on.
            //
            // A load shed mid-haul is still wearing the towed state — it was
            // towed a moment ago and nothing has told it otherwise — so walking
            // back towards it puts it within recognising distance of a test
            // that reads exactly that state and concludes we are towing it
            // again. We are not; it is lying on the ground. Then the plan walks
            // away, the separation grows, this test sheds it a second time, and
            // the pair oscillate: back for it, towing, off again, back for it,
            // twice a second, with the cart never moving an inch.
            //
            // Being near a load that looks towed is not evidence of towing it.
            // Being handed one is: a homing aimed at us, or our own hand on it.
            // Until one of those, this gob is on the ground.
            shedGob = cart.id;
            return null;
        }
        shedGob = 0;
        latchGob = cart.id;
        lastGob = cart.id;
        latchFor = me.id;
        return new Cart(cart.id, rn, shape, leash, settle);
    }

    /** The vehicle we were last towing, whether or not we still are — including
     *  one just let go of, which is the case that matters. */
    public static Long lastTowed() {
        return (lastGob == 0) ? null : lastGob;
    }


    /**
     * We let go of it on purpose.
     *
     * The latch is the detector's BELIEF that a load is on the rope, and it is
     * inferred — from a homing, or from the load wearing something a parked one
     * of its kind does not wear. Inference is all there is when watching someone
     * else, but it is second-best when the hands are ours: a bot that has just
     * clicked to set a cart down knows something the pictures do not show yet,
     * and in a wood with no other cart to have learned the parked look from,
     * the pictures may never show it. The belief then outlives the fact and the
     * job stops on a cart that is plainly on the ground.
     *
     * So the actor tells the detector. Nothing is learned or unlearned by this —
     * no look is filed as meaning anything — and if the cart is in fact still on
     * the rope the very next reading latches it straight back. It only clears a
     * belief whose owner has said it is wrong.
     *
     * The identity is kept, because a load just let go of is exactly the one
     * that might need fetching.
     */
    public static void letGo() {
        evalAt = 0; evalWas = null;             // our own doing; do not serve a stale yes
        if (latchGob != 0) { lastGob = latchGob; shedGob = latchGob; }
        latchGob = 0;
        wasHoming = false;
    }

    /** The state a load is wearing, for a caller that wants to compare it
     *  against the same thing later. */
    public static Integer lookOf(Gob g) {
        return look(g);
    }

    /**
     * We let go of it, and here is the proof.
     *
     * If the load is wearing something different from what it wore while we
     * held it, then the release demonstrably happened — and the thing it is
     * wearing NOW is what this kind of load looks like at rest. That is a
     * demonstration rather than an inference, which is what makes it safe to
     * write down: the one way to mislearn here would be for the click to have
     * done nothing, and then the state would not have changed and nothing is
     * recorded.
     *
     * It also repairs the opposite mistake. Filing a value as at-rest strikes it
     * out of the towed record, so a resting look that was wrongly learned as
     * towed — by a drop being read as a lift — is corrected the first time a
     * cart is put down deliberately.
     */
    public static void letGo(Gob cart, Integer before) {
        letGo();
        // Put down on purpose stays put down.
        //
        // Dropping the latch is not enough by itself: the load is standing right
        // next to us still wearing whatever it wore a second ago, and the
        // look-based recogniser will happily latch it again on the next reading.
        // Then the walker plans hauls for a cart nobody is holding, gets nowhere,
        // and the recovery sets off to fetch a cart that is exactly where it was
        // left — between every pair of trees, for ever.
        if (cart != null) shedGob = cart.id;
        if (cart == null || before == null) return;
        Integer now = look(cart);
        if (now == null || now.equals(before)) return;
        String rn = resName(cart);
        if (rn == null) return;
        learnParked(rn, now);
    }

    private static void learnParked(String res, int value) {
        java.util.Set<Integer> rest =
            looseByRes.computeIfAbsent(res, k -> new java.util.HashSet<>());
        boolean fresh = rest.add(value);
        looseLook.add(value);
        boolean cured = towedLook.remove(value);
        java.util.Set<Integer> towed = towedByRes.get(res);
        if (towed != null) cured |= towed.remove(value);
        if (fresh || cured) save();
    }

    public static void forget() {
        latchGob = 0;
        lastGob = 0;
        wasHoming = false;
    }

    /** Has the leash been measured, or is the tucked-in guess still in use? */
    public boolean leashMeasured() {
        return leashes.containsKey(res);
    }

    /**
     * Pick a vehicle back up.
     *
     * Same two messages the manual hotkey sends: arm the carry action, then
     * left-click the gob. Issued from wherever we are — the server walks the
     * last step, which for something we are standing next to is fine.
     */
    public static void lift(haven.GameUI gui, Gob cart) {
        if (cart != null && cart.id == shedGob) shedGob = 0;
        evalAt = 0; evalWas = null;
        // A right-click on the vehicle, and nothing else.
        //
        // This used to arm the carry action and left-click, copied from the
        // hotkey that loads loose objects INTO a cart. That is a different
        // interaction with a different verb: carry is for picking a thing up and
        // holding it, and a cart is not picked up, it is taken hold of. Armed
        // against a vehicle the action simply never resolves, so the character
        // stands with a cursor up and a status reading "picking the cart back
        // up" until somebody stops the bot.
        haven.Coord rc = cart.rc.floor(haven.OCache.posres);
        gui.map.wdgmsg("click", haven.Coord.z, rc, 3, 0, 0, (int) cart.id, rc, 0, -1);
    }

    private static boolean isVehicleRes(String rn) {
        return rn != null && rn.startsWith("gfx/terobjs/vehicle/");
    }

    /** Largest distance from the vehicle's centre to its own outline. */
    public static double extent(Coord2d[][] shape) {
        double max = 0;
        for (Coord2d[] poly : shape)
            for (Coord2d p : poly) max = Math.max(max, p.abs());
        return (max > 0) ? max : MoveProfile.FOOT_RADIUS;
    }

    public double extent() {
        return extent(outline);
    }

    /**
     * How far from the load's centre to stand when getting ready to pull.
     *
     * Not simply the settling distance. That figure describes where the load
     * ends up BEHIND the puller, and it is measured centre to centre — so when
     * it comes out shorter than the load is long, the spot it names is inside
     * the load's own body. The character is then sent to stand in the middle of
     * the cart, walks into it, and stops.
     *
     * Anywhere inside the leash leaves the load undisturbed, so there is no cost
     * to standing further out than the settling distance; there is every cost to
     * standing nearer than the load's own size.
     */
    public double standOff() {
        // Clear of the load with room to spare. Touching distance is not a place
        // to be sent: the load is longer than it is wide, so a mark that clears
        // it at one heading is inside it at another, and the character walks at
        // it, stops on it, and the walker calls the click refused.
        double clear = extent() + MoveProfile.FOOT_RADIUS + STAND_SLACK;
        return Math.min(leash * 0.9, Math.max(settle, clear));
    }

    /** Room beyond bare contact when choosing where to stand. */
    private static final double STAND_SLACK = 3.0;

    /**
     * Half the load's narrow dimension.
     *
     * The right figure for deciding how far from a wall a route must pass,
     * because a load being hauled points along its direction of travel — so what
     * has to fit beside the wall is its width, not its length. Using the full
     * extent instead refuses every gap shorter than the cart, which is most of
     * them.
     */
    public double halfWidth() {
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        for (Coord2d[] poly : outline)
            for (Coord2d p : poly) {
                minX = Math.min(minX, p.x); minY = Math.min(minY, p.y);
                maxX = Math.max(maxX, p.x); maxY = Math.max(maxY, p.y);
            }
        if (minX > maxX) return MoveProfile.FOOT_RADIUS;
        return Math.max(MoveProfile.FOOT_RADIUS, Math.min(maxX - minX, maxY - minY) / 2);
    }

    /** One position the cart passes through while the character walks a path. */
    public static final class Pose {
        public final Coord2d at;
        public final double angle;
        /** Index into the character's path that put the cart here. */
        public final int step;
        /** The cart has actually shifted from where it started. Until it has,
         *  the character is merely walking around inside the leash radius and
         *  the load is exactly where it already was. */
        public final boolean moved;

        Pose(Coord2d at, double angle, int step, boolean moved) {
            this.at = at; this.angle = angle; this.step = step; this.moved = moved;
        }
    }

    /**
     * Where the cart goes as the character walks {@code path}.
     *
     * The rule, straight from the behaviour: while the character is inside the
     * leash radius the cart does not move at all; once they leave it, the cart
     * is pulled along the line between them until it is exactly a leash behind.
     */
    public List<Pose> trail(List<Coord2d> path, Coord2d from, double angle) {
        List<Pose> out = new ArrayList<>();
        Coord2d cart = from;
        double a = angle;
        boolean moved = false;
        for (int i = 0; i < path.size(); i++) {
            Coord2d p = path.get(i);
            Coord2d d = p.sub(cart);
            double e = d.abs();
            if (e > leash) {
                a = Math.atan2(d.y, d.x);
                cart = p.sub(d.mul(leash / e));
                moved = true;
            }
            out.add(new Pose(cart, a, i, moved));
        }
        return out;
    }

    /**
     * First step of {@code path} at which the cart would hit something, or -1.
     *
     * Tested against {@link Nav#rawAt}, the obstacles at their true size, since
     * the cart brings its own footprint and must not also be charged the
     * character's.
     */
    public int firstClip(Nav nav, List<Coord2d> path, Coord2d from, double angle) {
        // Already touching something — parked against another cart, shoved into
        // a fence by whatever happened last. Every route out of that starts from
        // a fouled pose, so enforcing the check would veto all of them and leave
        // us standing there refusing to move for the sake of a collision we are
        // already in. Moving is the only thing that ends it; the load's own
        // radius is in the route's footprint anyway, so it will not get worse.
        if (hits(nav, new Pose(from, angle, 0, false))) return -1;

        for (Pose pose : trail(path, from, angle)) {
            // Steps that don't shift the load can't foul it: inside the leash
            // radius the character moves and the cart simply stays put.
            if (pose.moved && hits(nav, pose)) return pose.step;
        }
        return -1;
    }

    /** Would the load sit clear of everything, placed here at this angle? */
    public boolean fits(Nav nav, Coord2d at, double angle) {
        return !hits(nav, new Pose(at, angle, 0, false));
    }

    /**
     * The load's outline placed in the world, as edges.
     *
     * For callers working against the real polygons rather than a rasterised
     * copy of them: an edge-to-edge distance test is exact at any angle, where
     * sampling points along the outline can only ever be as fine as the sample
     * spacing.
     */
    /** The outlines placed in the world as {xs, ys} pairs, one per polygon. */
    public List<double[][]> outlinePolys(Coord2d at, double angle) {
        double c = Math.cos(angle), s = Math.sin(angle);
        List<double[][]> out = new ArrayList<>();
        for (Coord2d[] poly : outline) {
            double[] xs = new double[poly.length], ys = new double[poly.length];
            for (int i = 0; i < poly.length; i++) {
                Coord2d p = poly[i];
                xs[i] = at.x + p.x * c - p.y * s;
                ys[i] = at.y + p.x * s + p.y * c;
            }
            out.add(new double[][] { xs, ys });
        }
        return out;
    }

    public List<Coord2d[]> outlineWorld(Coord2d at, double angle) {
        double c = Math.cos(angle), s = Math.sin(angle);
        List<Coord2d[]> out = new ArrayList<>();
        for (Coord2d[] poly : outline) {
            for (int i = 0; i < poly.length; i++) {
                Coord2d p = poly[i], q = poly[(i + 1) % poly.length];
                out.add(new Coord2d[] {
                    new Coord2d(at.x + p.x * c - p.y * s, at.y + p.x * s + p.y * c),
                    new Coord2d(at.x + q.x * c - q.y * s, at.y + q.x * s + q.y * c) });
            }
        }
        return out;
    }

    private boolean hits(Nav nav, Pose pose) {
        double c = Math.cos(pose.angle), s = Math.sin(pose.angle);
        for (Coord2d[] poly : outline) {
            for (int i = 0; i < poly.length; i++) {
                Coord2d p = poly[i], q = poly[(i + 1) % poly.length];
                // Walk the edge, not just its ends: a post can sit between two
                // corners of a long cart and be missed entirely otherwise.
                int steps = Math.max(1, (int) Math.ceil(p.dist(q) / SAMPLE));
                for (int k = 0; k < steps; k++) {
                    double t = (double) k / steps;
                    double lx = p.x + (q.x - p.x) * t, ly = p.y + (q.y - p.y) * t;
                    Coord2d w = new Coord2d(pose.at.x + lx * c - ly * s,
                                            pose.at.y + lx * s + ly * c);
                    if (nav.rawAt(w)) return true;
                }
            }
        }
        return false;
    }

    /** Collision outlines for a vehicle resource, or a square of its extent. */
    private static Coord2d[][] outlineOf(String rn) {
        HitBoxes.CollisionBoxSecondary[] boxes = HitBoxes.collisionBoxMap.get(rn);
        List<Coord2d[]> polys = new ArrayList<>();
        if (boxes != null) {
            for (HitBoxes.CollisionBoxSecondary box : boxes) {
                // Same reader as everything else. A load whose own outline was
                // read differently from the walls it has to miss is a load that
                // fits in theory and not in the world.
                Coord2d[] shape = Nav.shapeOf(box.coords);
                if (shape != null) polys.add(shape);
            }
        }
        if (!polys.isEmpty()) return polys.toArray(new Coord2d[0][]);
        // No hitbox cached yet. Guess big rather than small: a load modelled
        // smaller than it is gets dragged through the walls this check exists to
        // catch. The real shape replaces this within a tick or two, once the
        // gob's resource settles.
        double r = UNKNOWN_HALF_EXTENT;
        return new Coord2d[][] {{ new Coord2d(-r, -r), new Coord2d(r, -r),
                                  new Coord2d(r, r), new Coord2d(-r, r) }};
    }

    private static String resName(Gob g) {
        try {
            Resource res = g.getres();
            return (res == null) ? null : res.name;
        } catch (Loading l) {
            return null;
        }
    }

    /**
     * What this code currently believes about a vehicle, and on what grounds.
     *
     * Every other explanation of a detection failure has been a guess. This is
     * the reading itself: the state it is wearing, what its own kind has been
     * seen wearing while parked, and which of the three tests fired.
     */
    /**
     * Record that this state means "on the rope", and keep it.
     *
     * Which value means tilted is a property of the game, not of this session,
     * so learning it again at every client start is pointless — and it is what
     * made the first lift after launching unrecognisable. Written out the moment
     * it is learned, so the very next run already knows.
     */
    private static void learnTowed(String res, int value) {
        java.util.Set<Integer> set =
            towedByRes.computeIfAbsent(res, k -> new java.util.HashSet<>());
        if (!set.add(value)) return;
        towedLook.add(value);
        looseLook.remove(value);
        java.util.Set<Integer> loose = looseByRes.get(res);
        if (loose != null) loose.remove(value);
        save();
    }

    private static final Map<String, java.util.Set<Integer>> towedByRes = new HashMap<>();
    private static final String FILE = "botcarts.txt";
    private static final String NL = System.lineSeparator();
    private static boolean loaded = false;

    /** Read what previous sessions worked out. */
    private static synchronized void load() {
        if (loaded) return;
        loaded = true;
        java.io.File f = haven.automated.areas.BotAreaManager.dataFile(FILE);
        if (!f.exists()) return;
        try {
            for (String line : java.nio.file.Files.readAllLines(
                    f.toPath(), java.nio.charset.StandardCharsets.UTF_8)) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] p = line.split(java.util.regex.Pattern.quote("|"));
                if (p.length < 2) continue;
                try {
                    int v = Integer.parseInt(p[1].trim());
                    towedByRes.computeIfAbsent(p[0], k -> new java.util.HashSet<>()).add(v);
                    towedLook.add(v);
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static synchronized void save() {
        java.io.File f = haven.automated.areas.BotAreaManager.dataFile(FILE);
        java.io.File dir = f.getParentFile();
        if (dir != null) dir.mkdirs();
        try (java.io.Writer w = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(f), java.nio.charset.StandardCharsets.UTF_8)) {
            w.write("# Vehicle states that mean pulled. resource|value" + NL);
            for (Map.Entry<String, java.util.Set<Integer>> e : towedByRes.entrySet())
                for (int v : e.getValue())
                    w.write(e.getKey() + "|" + v + NL);
        } catch (Exception ignored) {
        }
    }

    public static String explain(Gob me, Gob g) {
        try {
            String rn = resName(g);
            Integer seen = look(g);
            java.util.Set<Integer> loose = looseByRes.get(rn);
            Integer had = lastLook.get(g.id);
            return String.format("look=%s parkedLooks=%s proven=%s changed=%s unfamiliar=%s(ignored)",
                seen, loose, (seen != null) && towedLook.contains(seen),
                (had != null) && !had.equals(seen),
                (loose != null) && !loose.isEmpty() && (seen != null) && !loose.contains(seen));
        } catch (RuntimeException e) {
            return "explain failed";
        }
    }

    public String name() {
        int i = res.lastIndexOf('/');
        return (i < 0) ? res : res.substring(i + 1);
    }
}
