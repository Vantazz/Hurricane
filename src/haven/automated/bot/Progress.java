package haven.automated.bot;

/**
 * Telling a slow round from a round that cannot finish.
 *
 * Every step in a bot can honestly answer "not yet, try me again". That is
 * right when it is waiting on a walk or a craft, and wrong when the reason will
 * still be true next time — the fire is out, the pack is too full to carry a
 * block, so it walks to the pile, fails, walks back, and does that until
 * somebody notices. Nothing in the step itself can tell the difference, because
 * from inside a step both look identical.
 *
 * What can tell the difference is the round: if a whole pass changed nothing at
 * all, going round again will not change anything either. A few passes of
 * grace, so a genuine wait is never mistaken for a stall, and then say so
 * out loud rather than doing it quietly forever.
 *
 * A bot that stops with a reason is worth far more than one that loops, because
 * the reason is the bug report.
 */
public class Progress {
    /** How many changeless rounds before calling it stuck. */
    public int limit = 5;

    private String last = "";
    private int idle = 0;

    /**
     * @param shape everything about the bot's situation that would change if
     *              any progress had been made — counts carried, counts made,
     *              free space, what it thinks it is doing. Deliberately broad:
     *              the point is only to detect a round that did nothing at all.
     * @return false when it has been stuck for {@link #limit} rounds.
     */
    public boolean saw(String shape) {
        if (!shape.equals(last)) {
            last = shape;
            idle = 0;
            return true;
        }
        return ++idle < limit;
    }

    public int idleRounds() { return idle; }

    public void reset() { last = ""; idle = 0; }
}
