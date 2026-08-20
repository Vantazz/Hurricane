package haven.automated.bot;

import haven.GameUI;

/**
 * The craft window.
 *
 * <h2>Closing it does not destroy it</h2>
 *
 * {@code gui.makewnd} is built once at login and shown and hidden thereafter,
 * so its caption still names the last recipe long after you have shut it. The
 * caption answers "which recipe"; it never answers "is it open". Code that
 * conflated the two believed a recipe was open indefinitely — including the
 * checks guarding the craft itself, not merely a status readout.
 *
 * <h2>Opening a recipe and crafting it are separate</h2>
 *
 * A menu action like "Light fire" opens a <em>recipe</em>. It does not hand you
 * the product. Waiting for the product straight after the action waits for
 * something nobody asked for, and re-issuing the action each retry reopens the
 * window on top of whatever is running — which cancels it, including crafts the
 * player started.
 *
 * <h2>Craft All is one batch, not the whole job</h2>
 *
 * One press makes one item. And "done" is not "the ingredients reached zero": a
 * recipe that consumes two at a time always leaves an odd one behind, so a wait
 * for zero never returns. Done is the recipe no longer being fillable.
 */
public class Craft {
    /** {@code make, 0} is Craft; {@code make, 1} is Craft All. */
    public static final int ONE = 0, ALL = 1;

    private final GameUI gui;
    private final Wait wait;
    private final Act act;

    public Craft(GameUI gui, Wait wait, Act act) {
        this.gui = gui; this.wait = wait; this.act = act;
    }

    /** Is the craft window actually on screen? */
    public boolean open() {
        return gui.makewnd != null && gui.makewnd.visible && gui.makewnd.cap != null;
    }

    /** The recipe on screen, or null if none is. */
    public String recipe() {
        return open() ? gui.makewnd.cap : null;
    }

    /** The recipe the window last held, open or not — for reporting only. */
    public String lastRecipe() {
        return (gui.makewnd == null) ? null : gui.makewnd.cap;
    }

    public boolean showing(String cap) {
        return open() && cap != null && cap.equalsIgnoreCase(gui.makewnd.cap);
    }

    public boolean ready() {
        return open() && gui.makewnd.makeWidget != null;
    }

    /**
     * Open a recipe by the name on its menu button, if it is not already up.
     *
     * @param button the name written on the menu button — looked up rather than
     *               guessed, because a guessed action string produces a silent
     *               nothing that gets misdiagnosed as the next step failing.
     * @param cap    the caption the recipe opens under, or null if unknown; when
     *               null, any craft window that is not {@code notThis} counts.
     */
    public boolean show(String button, String cap, String notThis)
            throws InterruptedException {
        if (isUp(cap, notThis)) return true;
        if (!act.menuAct(button)) return false;
        return wait.until(() -> isUp(cap, notThis));
    }

    private boolean isUp(String cap, String notThis) {
        if (!open()) return false;
        if (cap != null) return cap.equalsIgnoreCase(gui.makewnd.cap);
        return notThis == null || !notThis.equalsIgnoreCase(gui.makewnd.cap);
    }

    /** Press Craft, or Craft All. */
    public void press(int howMany) {
        if (ready()) gui.makewnd.makeWidget.wdgmsg("make", howMany);
    }

    /**
     * Keep crafting while the recipe can still be filled.
     *
     * @param have      how much of the ingredient is carried, asked fresh
     * @param perCraft  how much one craft consumes
     * @return how much of the ingredient was used up
     */
    public int untilShort(java.util.function.IntSupplier have, int perCraft)
            throws InterruptedException {
        int start = have.getAsInt();
        while (have.getAsInt() >= perCraft) {
            wait.idle(gui);
            final int had = have.getAsInt();
            press(ALL);
            if (!wait.until(() -> have.getAsInt() < had, 10_000)) break;
            wait.until(() -> gui.prog == null, 120_000);
        }
        return start - have.getAsInt();
    }
}
