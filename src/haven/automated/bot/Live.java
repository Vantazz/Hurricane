package haven.automated.bot;

/**
 * The client telling us something happened, instead of us asking repeatedly.
 *
 * Everything in this framework waited by polling: look at the widget tree, look
 * at the pack, sleep ten milliseconds, look again, give up after a timeout. That
 * shape is wrong in three ways at once and every one of them has cost a run.
 *
 * <ul>
 * <li><b>It is late.</b> A menu that appears is not noticed until the next poll,
 *     and a caller that gives up a moment before it arrives concludes there was
 *     none — then walks away with the menu opening behind it.</li>
 * <li><b>It cannot tell "not yet" from "never".</b> A timeout is the same value
 *     for both, so the only recovery is a longer timeout, which is the same bug
 *     with more waiting in it.</li>
 * <li><b>It misses anything that happens and un-happens between polls.</b> An
 *     item that arrives and stacks, a menu answered by something else.</li>
 * </ul>
 *
 * So the client says when. A flower menu signals as it is added to the widget
 * tree; an inventory signals as its contents change. A waiter blocks on the
 * monitor and wakes on the event itself, with no polling interval to be on the
 * wrong side of.
 *
 * <h2>Sequence numbers, not flags</h2>
 *
 * A flag set by the event and cleared by the waiter loses every event that
 * arrives before anybody is waiting — which is most of them, since the whole
 * point is that the reply can beat the code that asked for it. A counter cannot
 * lose one: the waiter reads the count <b>before</b> acting, then waits for it
 * to differ. An event that lands in between has already moved the count, so the
 * wait returns immediately rather than hanging for something that is already
 * done.
 */
public class Live {
    private static final Object lock = new Object();
    private static long menuSeq = 0, invSeq = 0;

    private Live() {}

    /** Read before doing the thing that should cause the event. */
    public static long menuMark() {
        synchronized (lock) { return menuSeq; }
    }

    public static long invMark() {
        synchronized (lock) { return invSeq; }
    }

    /** Called from {@code FlowerMenu.added}. */
    public static void menuArrived() {
        synchronized (lock) { menuSeq++; lock.notifyAll(); }
    }

    /** Called from {@code Inventory} whenever its contents change. */
    public static void invChanged() {
        synchronized (lock) { invSeq++; lock.notifyAll(); }
    }

    /**
     * Block until a menu has arrived since {@code mark}.
     *
     * @return true if one did. False means the time ran out with nothing —
     *         which, unlike a poll timing out, genuinely means nothing arrived,
     *         because an arrival cannot be missed between checks.
     */
    public static boolean awaitMenu(long mark, long ms) throws InterruptedException {
        return await(true, mark, ms);
    }

    /** Block until the inventory has changed since {@code mark}. */
    public static boolean awaitInv(long mark, long ms) throws InterruptedException {
        return await(false, mark, ms);
    }

    private static boolean await(boolean menu, long mark, long ms)
            throws InterruptedException {
        long by = System.currentTimeMillis() + Math.max(0, ms);
        synchronized (lock) {
            while (true) {
                if ((menu ? menuSeq : invSeq) != mark) return true;
                long left = by - System.currentTimeMillis();
                if (left <= 0) return false;
                // A bounded wait, so a missed notify cannot hang the bot for
                // ever — the notify is the fast path, this is only the floor.
                lock.wait(Math.min(left, 250));
            }
        }
    }
}
