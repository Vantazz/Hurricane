package haven.automated.bot;

import haven.Coord2d;
import haven.GameUI;
import haven.MCache;
import haven.automated.movement.Steersman;

import java.util.function.Consumer;

/**
 * Staying out of harm's way, for any bot that stands still to work.
 *
 * The walker already refuses to route through danger. That is not enough on its
 * own, and the difference is the whole reason this exists: routing danger is a
 * line on a map, and a character walking past the edge of it is fine because it
 * is already moving. A character rooted in a thicket collecting ticks, or
 * standing under a tree waiting for logs to fall, is not moving, and by the time
 * something reaches that same line it is a second away.
 *
 * So there are two radii and they answer different questions — refuse to route
 * within one, refuse to keep working within a larger one ({@link
 * Steersman#alarmTiles}) — and every bot has to check the second one itself,
 * because only the bot knows when it is between actions.
 *
 * Running away is not a route to somewhere nice. It is directly away from the
 * thing, with alternatives fanned out either side, because a random bearing
 * sends the character past whatever it is fleeing and a refusal to move at all
 * is the one response guaranteed to be wrong.
 */
public class Safety {
    /** How many bearings to try, fanning out from straight away. */
    private static final int FAN = 7;
    /** How long to wait for the coast to clear before giving up on the wait. */
    private static final int PATIENCE_MS = 120_000;
    /** Idle cadence while waiting — not a wait for anything in particular. */
    private static final int WATCH_MS = 500;

    private final GameUI gui;
    private final Steersman steer;
    private final Wait wait;

    public Consumer<String> statusSink = null;
    public Consumer<String> saySink = null;

    /**
     * Somewhere nothing can reach us, whatever the radius says.
     *
     * The danger check measures distance, and distance is the wrong question
     * wherever the ground itself is the defence. A character sitting in a boat
     * on deep water is out of reach of every animal on the bank, and running
     * from one is not merely unnecessary — it is actively wrong, because the
     * only route away crosses the shallows the animal is standing in. So the
     * bot that knows it is somewhere unreachable says so here, and the flee
     * step declines to fire.
     *
     * Deliberately a supplier rather than a flag: whether it holds changes with
     * every tile crossed, and a flag set once at the start of a trip is a claim
     * about a place we have since left.
     */
    public java.util.function.BooleanSupplier sanctuary = null;

    /** Are we somewhere nothing can get at us? */
    public boolean safeHere() {
        try {
            return sanctuary != null && sanctuary.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    public Safety(GameUI gui, Steersman steer, Wait wait) {
        this.gui = gui; this.steer = steer; this.wait = wait;
    }

    /** Is something close enough that work should stop? */
    public boolean threatened() {
        return steer != null && steer.inDanger() && !safeHere();
    }

    public double dangerTiles() {
        return (steer == null) ? -1 : steer.dangerTiles();
    }

    /**
     * If anything is too close, back away and wait for it to leave.
     *
     * Call this between actions, everywhere. A bot that only checks before a
     * long job is a bot that dies during one.
     *
     * @return true if it had to run, meaning whatever the caller was doing was
     *         abandoned and the round should start over.
     */
    public boolean fleeIfNeeded() throws InterruptedException {
        if (!threatened()) return false;
        say(String.format("something is %.0f tiles off — backing away.", dangerTiles()));

        boolean got = false;
        Coord2d me = Gobs.here(gui), from = steer.dangerAt();
        if (me != null) {
            Coord2d away = (from == null) ? null : me.sub(from);
            double base = (away == null || away.abs() < 1e-6)
                ? 0 : Math.atan2(away.y, away.x);
            double far = (steer.alarmTiles + 4) * MCache.tilesz.x;
            for (int i = 0; i < FAN; i++) {
                // Straight away first, then alternately either side of it.
                double ang = base + (((i + 1) / 2) * (Math.PI / 5)
                                     * (((i % 2) == 0) ? 1 : -1));
                final Coord2d to = me.add(Coord2d.sc(ang, far));
                steer.arriveTolTiles = 4;
                Steersman.Result r = steer.walkTo(() -> to);
                if (r == Steersman.Result.INTERRUPTED) throw new InterruptedException();
                if (r == Steersman.Result.ARRIVED) { got = true; break; }
            }
        }

        // Could not get away, and it is still on us.
        //
        // The waiting loop below does not care WHY it is still threatened.
        // Cornered by a fence, a cliff or a corner, every bearing refused, the
        // character stood still for two minutes while an animal killed them,
        // printing that it was waiting for a way out.
        //
        // There is nothing here that can save that character — so this stops
        // and says so, rather than continuing to work or continuing to wait.
        // Handing control back is the only move a bot out of moves has.
        if (!got && threatened()) {
            say("CORNERED AND CANNOT ESCAPE — STOPPING. Take over now.");
            try {
                gui.error("Bot: cornered by something and cannot escape. STOPPED.");
            } catch (RuntimeException e) {
            }
            throw new InterruptedException();
        }

        long by = System.currentTimeMillis() + PATIENCE_MS;
        while (threatened() && System.currentTimeMillis() < by) {
            // Only ever reached having actually got clear, so this is waiting
            // out of reach rather than waiting in the jaws.
            Thread.sleep(WATCH_MS);
        }
        status("Clear again — back to work.");
        return true;
    }


    private void say(String s) { if (saySink != null) saySink.accept(s); }
    private void status(String s) { if (statusSink != null) statusSink.accept(s); }
}
