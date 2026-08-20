package haven.automated.bot;

import haven.GameUI;

import java.util.function.BooleanSupplier;

/**
 * Waiting for the server, without guessing how long it will take.
 *
 * Every bot in this tree started out with a scatter of {@code Thread.sleep(300)},
 * {@code sleep(800)}, {@code sleep(1200)} after each message it sent. Each of
 * those numbers is a guess at a round trip, and a guess is wrong in both
 * directions: too short and the next step runs before the thing happened, too
 * long and time is burned on a step that finished instantly — which matters
 * when the whole budget for using a lit brand is the couple of seconds before
 * it burns out.
 *
 * The deeper problem is not the duration. It is that sleeping tells the caller
 * nothing, so code written this way cannot distinguish "it worked" from "it did
 * not". That is how a failed craft got reported as a missing brand, and how a
 * partial take got reported as a completed errand. Everything here returns
 * whether the thing actually became true.
 *
 * There is one legitimate use of a fixed pause: an idle cadence, where nothing
 * is being waited *for* — standing in a thicket, or polling health while
 * resting. Those are not waits and do not belong here.
 */
public class Wait {
    /** Something that can abort a wait — usually the bot's own stop flag. */
    public interface Check { void check() throws InterruptedException; }

    /** How often a condition is re-tested. Small, because the shortest thing
     *  waited on here is a brand that is already burning. */
    public static final int POLL_MS = 10;

    /** The default patience for a server round trip. */
    public static final int DEFAULT_MS = 5_000;

    private final Check check;

    public Wait(Check check) { this.check = check; }

    /** Wait for a condition, with the usual patience. */
    public boolean until(BooleanSupplier cond) throws InterruptedException {
        return until(cond, DEFAULT_MS);
    }

    /**
     * Wait for a condition.
     *
     * @return true if it became true in time; false if it ran out. A caller
     *         that ignores this is back to sleeping and hoping.
     */
    public boolean until(BooleanSupplier cond, int withinMs) throws InterruptedException {
        long by = System.currentTimeMillis() + withinMs;
        while (System.currentTimeMillis() < by) {
            if (check != null) check.check();
            if (cond.getAsBoolean()) return true;
            Thread.sleep(POLL_MS);
        }
        return false;
    }

    /**
     * Wait for whatever the character is already doing to finish.
     *
     * Acting on top of a running action cancels it. Every bot that retried a
     * step by starting it again — walking off mid-craft, reopening a recipe
     * window, clicking a second time — was cancelling its own previous attempt
     * and reading the cancellation as a failure worth retrying, which cancels
     * the retry, and so on. Waiting the progress bar out first is the
     * difference between retrying and interrupting, and it applies just as much
     * when the action was started by the player rather than the bot.
     */
    public boolean idle(GameUI gui) throws InterruptedException {
        return idle(gui, 30_000);
    }

    public boolean idle(GameUI gui, int withinMs) throws InterruptedException {
        return until(() -> gui.prog == null, withinMs);
    }

    /** Is anything in progress right now? */
    public static boolean busy(GameUI gui) {
        return gui != null && gui.prog != null;
    }
}
