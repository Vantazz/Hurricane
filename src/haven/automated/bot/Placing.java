package haven.automated.bot;

import haven.Coord2d;
import haven.GameUI;
import haven.Gob;

/**
 * Putting a carried object down on a chosen spot.
 *
 * The protocol is three steps and skipping any one of them fails in a way that
 * looks like something else:
 *
 * <ol>
 * <li>Right-click the carried object. The server answers with a "place" message
 *     and the client raises a {@code Plob} — a ghost that follows the mouse.</li>
 * <li>Confirm the ghost exists. It is not instant, and it is <em>less</em>
 *     instant for an object the server has just created (one lifted off a cart,
 *     say) than for one that has been lying around. A bot that clicks and
 *     proceeds places the first object of a load and silently fails on the
 *     next, which reads as a problem with that object rather than with timing.</li>
 * <li>Send the position explicitly with {@code placeAt}. This is the step that
 *     matters most: the ghost tracks the mouse, so anything that leaves the
 *     placement to "where the cursor is" puts the object wherever the player
 *     last moved the mouse — including a pixel of drift between the click and
 *     the confirm. The bot must never move the mouse and must never depend on
 *     where it is.</li>
 * </ol>
 *
 * Nothing here decides <em>where</em> to place. That is packing, and it belongs
 * to the caller.
 */
public class Placing {
    private final GameUI gui;
    private final Wait wait;
    private final Act act;

    public Placing(GameUI gui, Wait wait, Act act) {
        this.gui = gui; this.wait = wait; this.act = act;
    }

    /** Is a placement ghost up right now? */
    public boolean active() {
        try {
            return gui.map != null && gui.map.placingItem();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Right-click a carried object to turn "carrying" into "placing".
     *
     * @return true once the ghost is up.
     */
    public boolean start(Gob carried) throws InterruptedException {
        if (carried == null) return false;
        if (active()) return true;
        act.rightClick(carried);
        return wait.until(this::active, 2_000);
    }

    /**
     * Turn an item held in the hand into a placement ghost.
     *
     * The other way a ghost comes up, and it starts from the cursor rather than
     * from a gob: an item is taken into the hand, right-clicked on bare ground,
     * and the server answers with the same "place" message a shouldered object
     * gives. This is how a stockpile is begun — there is no stockpile object to
     * right-click, because until this happens there is no stockpile.
     *
     * The spot passed here only has to be ground; where the thing ends up is
     * decided by {@link #at}, exactly as for {@link #start}.
     *
     * @return true once the ghost is up.
     */
    public boolean startFromHand(Coord2d ground) throws InterruptedException {
        if (active()) return true;
        if (gui.vhand == null || ground == null) return false;
        act.useGround(ground, 0);
        return wait.until(this::active, 2_000);
    }

    /**
     * Commit the placement at a world position and angle.
     *
     * @return true if the ghost went away, which is the only evidence the
     *         object actually went down.
     */
    public boolean at(Coord2d where, double angle) throws InterruptedException {
        if (where == null) return false;
        gui.map.placeAt(where, angle);
        return wait.until(() -> !active(), 3_000);
    }

    /** The whole sequence, for the common case. */
    public boolean put(Gob carried, Coord2d where, double angle)
            throws InterruptedException {
        return start(carried) && at(where, angle);
    }

    /**
     * Abandon a placement that is in progress.
     *
     * Worth calling before anything else touches the world: a ghost left up
     * swallows the next click, so an abandoned placement makes the step after
     * it look broken.
     */
    public void cancel() {
        if (!active() || gui.map == null) return;
        // Two halves, and the old version did neither.
        //
        // It sent wdgmsg("place", (Object[]) null) — a null ARRAY, not a null
        // argument — so the very first thing the message code does is read
        // args.length and throw. The bot then died of its own cleanup, on the
        // path taken when something had already gone wrong.
        //
        // The server side of a cancel is the same empty "act" that puts down
        // any other pending action; the client side is the "unplace" teardown
        // MapView already has for when the server says so.
        act.disarm();
        try {
            gui.map.uimsg("unplace");
        } catch (RuntimeException e) {
        }
    }
}
