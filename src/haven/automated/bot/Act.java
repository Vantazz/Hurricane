package haven.automated.bot;

import haven.Coord;
import haven.Coord2d;
import haven.FlowerMenu;
import haven.GameUI;
import haven.Gob;
import haven.Loading;
import haven.MenuGrid;
import haven.Utils;
import haven.WItem;

import static haven.OCache.posres;

/**
 * Doing things to the world: clicks, held items, menus.
 *
 * The client speaks several different messages that all look like "clicking on
 * something" from the outside, and picking the wrong one fails silently — the
 * server simply does nothing, which is indistinguishable from a slow reply. Two
 * of these cost days:
 *
 * <ul>
 * <li>A plain {@code click} is what an <em>empty hand</em> sends. Right-clicking
 *     a hearth while holding a lit brand with {@code click} pokes the hearth and
 *     ignores the brand, which then burns out. Applying a held item is
 *     {@code itemact} — see {@link #useOn}.</li>
 * <li>Raising a flower menu and answering it are two separate steps. Every
 *     caller that forgot the second one looked like it had worked: the fireplace
 *     opened a menu nobody answered, and so did eating. See {@link #pick}.</li>
 * </ul>
 *
 * Nothing here touches the mouse. Every interaction is the widget message the
 * client would send, addressed by gob id — so an overlapping window can never
 * intercept anything, and the camera angle is irrelevant.
 */
public class Act {
    private final GameUI gui;
    private final Wait wait;

    public Act(GameUI gui, Wait wait) { this.gui = gui; this.wait = wait; }

    // ── Clicks ───────────────────────────────────────────────────────────────

    /** Right-click a gob with whatever is (or is not) in hand. */
    public void rightClick(Gob g) {
        gui.map.wdgmsg("click", Coord.z, g.rc.floor(posres), 3, 0, 0,
                       (int) g.id, g.rc.floor(posres), 0, -1);
    }

    /** Left-click a gob. */
    public void leftClick(Gob g) {
        gui.map.wdgmsg("click", Coord.z, g.rc.floor(posres), 1, 0, 0,
                       (int) g.id, g.rc.floor(posres), 0, -1);
    }

    /**
     * Use whatever is on the cursor on a gob.
     *
     * Not the same message as clicking it, and the difference is invisible until
     * you notice the held item was never consumed. This is what the map sends
     * from {@code iteminteract}.
     */
    public void useOn(Gob g) {
        useOn(g, 0);
    }

    /**
     * The same, with modifier keys held.
     *
     * The modifiers are not decoration: shift on an {@code itemact} means "and
     * everything else like it", which is the difference between moving one fish
     * into a stockpile and moving the whole catch. The flags are the client's
     * own — {@link #SHIFT}, {@link #CTRL} — and nothing here presses a key; the
     * number is simply what the message carries.
     */
    public void useOn(Gob g, int modflags) {
        gui.map.wdgmsg("itemact", Coord.z, g.rc.floor(posres), modflags,
                       0, (int) g.id, g.rc.floor(posres), 0, -1);
    }

    /** The client's modifier bits, as {@code UI.modflags()} builds them. */
    public static final int SHIFT = haven.UI.MOD_SHIFT;
    public static final int CTRL = haven.UI.MOD_CTRL;

    /** Right-click with modifiers held. */
    public void rightClick(Gob g, int modflags) {
        gui.map.wdgmsg("click", Coord.z, g.rc.floor(posres), 3, modflags, 0,
                       (int) g.id, g.rc.floor(posres), 0, -1);
    }

    /** Is something on the cursor? */
    public boolean handFull() { return gui.vhand != null; }

    // ── Flower menus ─────────────────────────────────────────────────────────

    /**
     * Right-click a thing and take a named option from the menu it raises.
     *
     * By name, never by position. The menu draws its options numbered from one
     * and stores them from zero, so "the first option" means either 0 or 1
     * depending on who is asking — and the mistake does not fail safely: on a
     * fireplace, one past "Open" is "Put out", so an off-by-one stamps out the
     * fire the bot just spent two trips and a brand lighting. A name cannot be
     * off by one, and it is the thing on screen to check against.
     */
    public boolean pick(Gob g, String option) throws InterruptedException {
        rightClick(g);
        return chooseFrom(option, Gobs.shortName(Gobs.name(g)));
    }

    /** Use an item and take a named option from the menu it raises. */
    public boolean pick(WItem item, String option) throws InterruptedException {
        item.item.wdgmsg("iact", Coord.z, 0);
        return chooseFrom(option, "item");
    }

    /**
     * Answer whatever flower menu has just been raised.
     *
     * @return true if the named petal was found and chosen. False also closes
     *         the menu, so a wrong name does not leave one hanging open for the
     *         next interaction to trip over.
     */
    /**
     * Take an option from a menu if it is offered, quietly if it is not.
     *
     * For the case where the menu itself is the answer to a question — a
     * fireplace offers "Light my Fire" when it is warm enough to relight and
     * does not when it is stone cold, which is worth far more than trying to
     * infer warmth from its state byte. A missing option is information, not a
     * failure, so this does not complain.
     *
     * @return true if the option was there and was chosen.
     */
    public boolean pickIfOffered(Gob g, String option) throws InterruptedException {
        rightClick(g);
        FlowerMenu[] found = new FlowerMenu[1];
        if (!wait.until(() -> (found[0] = menu()) != null)) return false;
        FlowerMenu m = found[0];
        for (FlowerMenu.Petal p : m.opts) {
            if (p.name != null && p.name.equalsIgnoreCase(option)) {
                m.choose(p);
                return true;
            }
        }
        m.choose(null);
        return false;
    }

    public boolean chooseFrom(String option, String what) throws InterruptedException {
        FlowerMenu[] found = new FlowerMenu[1];
        if (!wait.until(() -> (found[0] = menu()) != null)) {
            note("no menu came up on the " + what);
            return false;
        }
        FlowerMenu m = found[0];
        for (FlowerMenu.Petal p : m.opts) {
            if (p.name != null && p.name.equalsIgnoreCase(option)) {
                m.choose(p);
                return true;
            }
        }
        note("no \"" + option + "\" on the " + what + " — menu was [" + options(m) + "]");
        m.choose(null);
        return false;
    }

    /** The options on screen right now, numbered as the array holds them. */
    public static String options(FlowerMenu m) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < m.opts.length; i++) {
            if (i > 0) b.append(", ");
            b.append(i).append(':').append(m.opts[i].name);
        }
        return b.toString();
    }

    /**
     * What this thing actually offers, by name.
     *
     * For the case where a petal name was a guess and the guess was wrong.
     * Reporting "it did not offer X" without saying what it <i>did</i> offer
     * leaves the reader with no way forward but another round trip, which is
     * precisely the debugging loop the house rule about printing live values
     * exists to prevent.
     *
     * Raises the menu and closes it again, so it is safe to call purely to
     * look. Returns an empty list if nothing came up.
     */
    public java.util.List<String> options(Gob g) throws InterruptedException {
        java.util.List<String> names = new java.util.ArrayList<>();
        rightClick(g);
        FlowerMenu[] found = new FlowerMenu[1];
        if(!wait.until(() -> (found[0] = menu()) != null))
            return names;
        FlowerMenu m = found[0];
        if(m.opts != null) {
            for(FlowerMenu.Petal p : m.opts)
                if((p != null) && (p.name != null)) names.add(p.name);
        }
        m.choose(null);
        return names;
    }

    public FlowerMenu menu() {
        try {
            for (FlowerMenu m : gui.ui.root.children(FlowerMenu.class)) return m;
        } catch (RuntimeException e) {
        }
        return null;
    }

    // ── Reading a menu before answering it ───────────────────────────────────

    /**
     * A menu that is up, readable, and not yet answered.
     *
     * {@link #pick} is the right shape when the bot already knows the word it
     * wants. It is the wrong shape when the menu <em>is</em> the question — when
     * what a thing offers depends on the season, on the tools being carried, or
     * on which of forty kinds of bush this one turned out to be. Asked that way
     * a bot can only guess a name and read silence when the guess is wrong, and
     * silence is the one answer that says nothing.
     *
     * So the menu is handed over intact. What it offers is on {@link #options},
     * in the order the server sent them; the choice is made afterwards with that
     * in hand, from the same menu, in one round trip — which is exactly what a
     * player does and half the traffic of raising it twice.
     *
     * Whoever opens one owes it an answer. A menu left hanging grabs the mouse
     * and the keyboard, so the next interaction of any kind trips over it —
     * hence {@link #cancel}, and hence {@link #open} closing any menu it finds
     * already up before raising its own.
     */
    public static final class Menu {
        /** What the thing offers, verbatim and in order. */
        public final java.util.List<String> options;

        private final FlowerMenu wdg;
        private boolean answered = false;

        Menu(FlowerMenu m) {
            this.wdg = m;
            java.util.List<String> got = new java.util.ArrayList<>();
            for (FlowerMenu.Petal p : m.opts) {
                if (p != null && p.name != null) got.add(p.name);
            }
            this.options = java.util.Collections.unmodifiableList(got);
        }

        public boolean has(String option) {
            for (String o : options) if (o.equalsIgnoreCase(option)) return true;
            return false;
        }

        /**
         * Take one of the options.
         *
         * By name, for the reason in {@link Act#pick}: the menu numbers its
         * petals from one and stores them from zero, and an off-by-one does not
         * fail safely.
         *
         * @return false if nothing on the menu was called that, in which case
         *         the menu is still open and still owed an answer.
         */
        public boolean choose(String option) {
            if (answered || option == null) return false;
            for (FlowerMenu.Petal p : wdg.opts) {
                if (p == null || p.name == null) continue;
                if (!p.name.equalsIgnoreCase(option)) continue;
                answered = true;
                // Marked as ours while it goes out. See ownAnswer().
                own++;
                try {
                    wdg.choose(p);
                } finally {
                    own--;
                }
                return true;
            }
            return false;
        }

        /** Close it without taking anything. */
        public void cancel() {
            if (answered) return;
            answered = true;
            try {
                wdg.choose(null);
            } catch (RuntimeException e) {
            }
        }

        public boolean answered() { return answered; }

        public String toString() { return String.join(", ", options); }
    }

    /**
     * Right-click a thing and hand back whatever menu it raises, unanswered.
     *
     * @return null when the click raised no menu at all — which is not a
     *         failure and is worth distinguishing: plenty of things in this game
     *         are simply picked up by the click, and "there was no menu" is the
     *         evidence that one of them just happened.
     */
    public Menu open(Gob g) throws InterruptedException {
        return open(g, Wait.DEFAULT_MS);
    }

    public Menu open(Gob g, int withinMs) throws InterruptedException {
        clearMenu();
        // Nothing else gets to answer this one.
        //
        // Two things in this client will choose a petal the instant the menu is
        // added, before anything has had a chance to read it: a pending
        // setNextSelection left behind by some other script, and the player's
        // own auto-select list. Either turns "read what this offers" into "an
        // option was taken and we cannot say which".
        FlowerMenu.setNextSelection(null);
        // Gone, not merely asked to go.
        //
        // clearMenu sends the cancel and returns; the widget lives until the
        // server answers. Right-clicking inside that gap means the next menu to
        // appear may be the OLD one still on its way out — read as this object's
        // options, answered on this object's behalf, and leaving the real menu
        // to arrive afterwards with nothing left to close it. That is a menu for
        // the wrong tree, and then a hang.
        wait.until(() -> menu() == null, 1_000);
        // Marked BEFORE the click, so a menu that beats us back cannot be
        // missed. See Live.
        long mark = Live.menuMark();
        rightClick(g);
        return awaitMenu(mark, withinMs);
    }

    /** The same for an item in the pack. */
    public Menu open(WItem item) throws InterruptedException {
        clearMenu();
        FlowerMenu.setNextSelection(null);
        long mark = Live.menuMark();
        item.item.wdgmsg("iact", Coord.z, 0);
        return awaitMenu(mark, Wait.DEFAULT_MS);
    }

    /**
     * Wait for a menu raised since {@code mark}, woken by its arrival.
     *
     * Not polled. The menu signals as it is added, so this returns the instant
     * it exists rather than up to a poll interval later — and because the mark
     * is taken before the click, one that arrives faster than this code runs is
     * already accounted for instead of being waited for all over again.
     */
    public Menu awaitMenu(long mark, int withinMs) throws InterruptedException {
        if (!Live.awaitMenu(mark, withinMs)) return null;
        FlowerMenu m = menu();
        // Arrived and already gone — answered by something else, or cancelled.
        // Real, and different from never having come up.
        return (m == null) ? null : new Menu(m);
    }

    /** For callers with no mark of their own; takes one now. */
    public Menu awaitMenu(int withinMs) throws InterruptedException {
        return awaitMenu(Live.menuMark(), withinMs);
    }

    /**
     * Close any menu that is up, or turns up within a moment.
     *
     * The grace period is the point. A menu that misses {@link #open}'s wait is
     * not cancelled — it simply arrives late, by which time the caller has
     * concluded there was none and started walking. It then grabs the mouse and
     * the keyboard, every step the walker issues is swallowed, and the
     * character stands still while the route is replanned around somebody who
     * never left. Exactly the stall an armed cursor causes, and invisible in
     * the same way.
     *
     * So anything that gave up waiting for a menu waits a little longer to
     * throw one away.
     */
    public static void clearMenuSoon(GameUI gui, int graceMs) {
        long by = System.currentTimeMillis() + Math.max(0, graceMs);
        do {
            try {
                for (FlowerMenu m : gui.ui.root.children(FlowerMenu.class)) {
                    m.choose(null);
                    return;
                }
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                return;
            }
        } while (System.currentTimeMillis() < by);
    }

    /** Close any menu that happens to be up. Cheap, and the alternative is
     *  reading a stale one and reporting its options as this thing's. */
    /**
     * Is the menu currently being answered one WE raised and answered?
     *
     * Anything watching menus to learn what the player did has to be able to
     * tell the player apart from the bot, and there is no way to do that from
     * inside {@code FlowerMenu.choose} — both arrive as the same call. Left
     * unanswerable, a watcher credits the bot's own choices to whatever object
     * the player last happened to right-click, and writes options into the
     * wrong kind's record. Which then reads as that kind having already been
     * done, so the next one of them goes straight to the felling petal with its
     * actual options never taken.
     *
     * A depth count rather than a flag, because a choice made while another is
     * unwinding must not clear the mark early.
     */
    private static int own = 0;

    public static boolean ownAnswer() { return own > 0; }

    public void clearMenu() {
        FlowerMenu m = menu();
        if (m != null) {
            try {
                m.choose(null);
            } catch (RuntimeException e) {
            }
        }
    }

    /**
     * The client's own auto-select, so a bot that reads menus can turn it off.
     *
     * Not a preference change — the stored preference is left alone and only the
     * live flag moves, so whatever the player set is what they get back when the
     * bot stops. Saved and restored by the caller; see {@code Discoverer}.
     */
    public static boolean autoSelect() {
        return haven.GameUI.flowerMenuAutoSelect;
    }

    public static void autoSelect(boolean on) {
        haven.GameUI.flowerMenuAutoSelect = on;
    }

    // ── Menu grid actions ────────────────────────────────────────────────────

    /**
     * Fire a menu action by the name written on its button.
     *
     * The wire name of an action and the name a player reads are different
     * things, and only one of them can be checked against what is on screen.
     * Guessing the wire name — {@code wdgmsg("act", "craft", "fire")} — produces
     * a silent nothing, which then gets misdiagnosed as whatever the next step
     * was waiting for. So the menu is searched for the button and the action it
     * carries is sent, which is exactly what clicking it does.
     */
    public boolean menuAct(String name) {
        if (gui.menu == null) return false;
        for (MenuGrid.Pagina pag : gui.menu.paginae) {
            try {
                MenuGrid.PagButton b = pag.button();
                if (b == null || b.name() == null) continue;
                if (!b.name().equalsIgnoreCase(name)) continue;
                gui.menu.wdgmsg("act", Utils.extend(
                    Utils.extend(new Object[0], b.act().ad),
                    new Object[]{gui.ui.modflags()}));
                return true;
            } catch (Loading l) {
            } catch (RuntimeException e) {
            }
        }
        return false;
    }

    /**
     * Fire a menu action by the RESOURCE its button is drawn from.
     *
     * The stronger of the two ways to reach an action, and the one to prefer
     * where the resource name is known. A button's caption is what a player
     * reads and is free to be reworded or translated; {@code paginae/act/fish}
     * is identity. Where {@link #menuAct} needs the word on the button to be
     * right, this needs only the path to be right, and the path can be read off
     * the client's own resource tree.
     *
     * Sent as {@code use} with the pagina's id, which is what the menu itself
     * sends when the button is pressed.
     */
    public boolean menuActRes(String resName) {
        if (gui.menu == null) return false;
        for (MenuGrid.Pagina pag : gui.menu.paginae) {
            try {
                if (pag.res == null || pag.res.get() == null) continue;
                if (!resName.equals(pag.res.get().name)) continue;
                if (!(pag.id instanceof Integer)) continue;
                gui.menu.wdgmsg("use", pag.id, 0);
                return true;
            } catch (Loading l) {
            } catch (RuntimeException e) {
            }
        }
        return false;
    }

    /** Is a menu action available at all? Worth asking before blaming a step
     *  that never ran for the failure of the step before it. */
    public boolean hasMenuRes(String resName) {
        if (gui.menu == null) return false;
        for (MenuGrid.Pagina pag : gui.menu.paginae) {
            try {
                if (pag.res != null && pag.res.get() != null
                    && resName.equals(pag.res.get().name)) return true;
            } catch (Loading l) {
            } catch (RuntimeException e) {
            }
        }
        return false;
    }

    /**
     * Is an action armed and waiting for a target?
     *
     * The cursor is the evidence. An armed action swaps the pointer for its own
     * image, so "the cursor is no longer the plain arrow" is exactly the state
     * where a click means "do it here" rather than "walk here" — and the
     * distinction matters, because a target click that arrives before the
     * action is armed is swallowed and reads afterwards as a cast that did
     * nothing.
     */
    public boolean armed() {
        try {
            return !gui.ui.checkCursorImage(haven.RootWidget.defaultCursor.name);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Put an armed action down.
     *
     * An armed cursor eats the next map click, and a bot that leaves one armed
     * does not merely fail the action — it stops being able to WALK. Every step
     * the walker issues is swallowed as "do it here" instead, so the character
     * stands still while the route is replanned around it, over and over, and
     * the log fills with clicks whose position never changes. Worse for an
     * action like fishing, where each swallowed step is a fresh cast that tears
     * down the window the bot was trying to read.
     *
     * An {@code act} message with no arguments is the client's own cancel — the
     * same thing pressing escape does.
     */
    public void disarm() { disarm(gui); }

    /**
     * The same, without needing an instance.
     *
     * Because the places that must not walk with a cursor armed are not all
     * bots: {@link Approach} drives the walker directly, and so does anything
     * else that walks without going through {@code Bot.walkTo}. A guard that
     * only covers one of the ways in covers none of them.
     */
    public static void disarm(GameUI gui) {
        // A right-click on the ground, which is what a player does.
        //
        // The first version of this sent an "act" message with no arguments, on
        // the assumption that it was the client's own cancel. It is not: nothing
        // in the client sends that, and Escape only walks back up the menu tree.
        // So the disarm did nothing at all, and every walk it was supposed to
        // protect still went out with the cursor armed and still went nowhere.
        //
        // With an action armed, left-click performs it and right-click puts it
        // down. Aimed at where the character already is, so that if it somehow
        // arrives as a movement instruction it asks for no movement.
        // A tile selection is client-side state with a UI grab, and no click
        // of any kind takes it down -- only destroying it does.
        try {
            if((gui.map != null) && gui.map.botCancelSelection())
                gui.ui.msg("bot: cancelled a leftover tile selection");
        } catch(RuntimeException e) {
        }
        try {
            Gob me = (gui.map == null) ? null : gui.map.player();
            Coord2d at = (me == null) ? null : me.rc;
            if (at == null) return;
            gui.map.wdgmsg("click", Coord.z, at.floor(posres), 3, 0);
        } catch (RuntimeException e) {
        }
    }

    /** Is an action armed? Static, for the same reason as {@link #disarm}. */
    public static boolean isArmed(GameUI gui) {
        try {
            return !gui.ui.checkCursorImage(haven.RootWidget.defaultCursor.name);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** What the cursor is, without an instance. */
    public static String cursor(GameUI gui) {
        try {
            haven.Indir<haven.Resource> c = gui.ui.root.cursor;
            return (c == null) ? haven.RootWidget.defaultCursor.name : c.get().name;
        } catch (RuntimeException e) {
            return "?";
        }
    }

    /**
     * Is the cursor something we are HOLDING rather than an action awaiting a
     * target?
     *
     * The two look identical from {@link #isArmed} — neither is the plain arrow
     * — and they must not be treated alike. Cancelling an armed action costs
     * nothing; "cancelling" a wheelbarrow means right-clicking the ground with
     * it, which is an instruction to put it down, and the game answers "That
     * site is occupied" and the barrow is no longer in hand. Everything after
     * that fails for reasons of its own.
     */
    public static boolean holdingLoad(GameUI gui) {
        return HAND.equals(cursor(gui));
    }

    /**
     * Put down anything armed, if anything is, and confirm it went.
     *
     * Confirmed because the previous version could not have worked and nobody
     * could tell: it sent a message the client does not use, the cursor stayed
     * up, and the only symptom was a walk that did not happen somewhere else
     * entirely.
     */
    public static boolean clearCursor(GameUI gui) {
        if (!isArmed(gui)) return true;
        // Leave a held load alone. See holdingLoad: putting it down is not the
        // same as putting an action down, and it is what a right-click means.
        if (holdingLoad(gui)) return true;
        disarm(gui);
        for (int i = 0; i < 20; i++) {              // ~1s, polled
            if (!isArmed(gui)) return true;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !isArmed(gui);
    }

    /** Put it down and confirm the cursor came back. */
    public boolean disarm(Wait wait, int ms) throws InterruptedException {
        if (!armed()) return true;
        disarm();
        return wait.until(() -> !armed(), ms);
    }

    /**
     * The cursor shown while something is taken hold of and ready to be pushed.
     *
     * A wheelbarrow is not picked up and it is not driven; it is taken hold of,
     * and the only sign that worked is the pointer changing to this. Known, not
     * guessed. Without it a bot right-clicks a barrow, waits a fixed moment,
     * and carries on regardless of whether anything happened — which is the
     * failure that looks like the step after it being broken.
     */
    public static final String HAND = "gfx/hud/curs/hand";
    /** The plain pointer. Anything else means something is armed or held. */
    public static final String ARROW = "gfx/hud/curs/arw";

    /** Is the cursor this particular resource right now? */
    public boolean cursorIs(String resName) {
        return resName != null && resName.equals(cursorName());
    }

    /** Have we got hold of something pushable? */
    public boolean holding() { return cursorIs(HAND); }

    /** What the cursor currently is, for a panel. */
    public String cursorName() {
        try {
            haven.Indir<haven.Resource> c = gui.ui.root.cursor;
            return (c == null) ? haven.RootWidget.defaultCursor.name : c.get().name;
        } catch (RuntimeException e) {
            return "?";
        }
    }

    /**
     * Aim an armed action at a point on the ground.
     *
     * Some menu actions arm a cursor and then want a target — fishing wants the
     * patch of water to cast at. That is two messages, and the second is a
     * click on the map at a WORLD position, which is why nothing here needs to
     * know where the mouse is.
     */
    public void clickGround(Coord2d where, int button) {
        clickGround(where, button, 0);
    }

    /**
     * The same, with modifiers.
     *
     * Sent straight to the map widget, so none of the client's own
     * modifier-click bindings intercept it — a ctrl+shift click here is a
     * ctrl+shift click as far as the <em>server</em> is concerned, and nothing
     * else.
     */
    public void clickGround(Coord2d where, int button, int modflags) {
        gui.map.wdgmsg("click", Coord.z, where.floor(posres), button, modflags);
    }

    /**
     * Use whatever is on the cursor on bare ground.
     *
     * The right-click half of {@link #useOn}, aimed at a spot rather than at an
     * object — which is a different message shape, not the same one with a null
     * in it: {@link haven.MapView#iteminteract} sends three arguments when the
     * click landed on nothing and appends the object's details only when it did.
     * Sending the long form with a zero id is not "no object", it is object
     * zero.
     *
     * What this is for: an item held in the hand and right-clicked on the ground
     * becomes a placement ghost, which is how a stockpile is started. The ghost
     * is then {@link Placing}'s business.
     */
    public void useGround(Coord2d where, int modflags) {
        gui.map.wdgmsg("itemact", Coord.z, where.floor(posres), modflags);
    }

    /**
     * Arm an action by its wire name.
     *
     * The last resort of the three, and the one to use only where the string is
     * <em>known</em> rather than guessed — a wrong wire name produces a silent
     * nothing that then gets misdiagnosed as whatever the next step was waiting
     * for. {@code "carry"} is known: it is what the client's own lift hotkey
     * sends and it has been carrying logs in this tree for months.
     *
     * Arming is not doing. The action puts a cursor up and waits for a target,
     * and in this game a target click is a <b>straight run</b> at the thing with
     * no routing whatever — so whatever fires this must already be standing
     * somewhere with a clear line. See {@link Approach}.
     */
    public void arm(String wireName) {
        gui.wdgmsg("act", wireName);
    }

    /** Menu actions whose names mention a word, so a wrong guess costs a look
     *  rather than a run. Worth printing in a debug panel permanently. */
    public String actionsLike(String word) {
        if (gui.menu == null) return "(no menu)";
        StringBuilder b = new StringBuilder();
        for (MenuGrid.Pagina pag : gui.menu.paginae) {
            try {
                String n = pag.button().name();
                if (n == null || !n.toLowerCase().contains(word.toLowerCase())) continue;
                if (b.length() > 0) b.append(", ");
                b.append('"').append(n).append('"');
            } catch (Loading l) {
            } catch (RuntimeException e) {
            }
        }
        return (b.length() == 0) ? "(none)" : b.toString();
    }

    // ── Reporting ────────────────────────────────────────────────────────────

    /** Where this class's own complaints go. Set by the bot. */
    public java.util.function.Consumer<String> noteSink = null;

    private void note(String s) {
        if (noteSink != null) noteSink.accept(s);
    }
}
