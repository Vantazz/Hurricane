package haven.automated.bots;

import haven.Button;
import haven.CheckBox;
import haven.Coord;
import haven.GameUI;
import haven.Label;
import haven.TextEntry;
import haven.UI;
import haven.Window;
import haven.GobIconCategoryList.GobCategory;

/**
 * Control panel for {@link Discoverer}.
 *
 * Two jobs, and the second is the one that earns its space. It starts and stops
 * the bot — and it prints, continuously, <b>what the bot can see</b>: the menu
 * it last read, verbatim; the bearing it chose and what was behind the choice;
 * what the pack is protecting from being dropped. Every guess in this job is a
 * word on a flower menu, and a word on a flower menu can be checked against the
 * screen in a glance if somebody prints it. That is cheaper than a run.
 *
 * None of the composing happens on the UI thread — see FRAMEWORK.md trap 21.
 * Reading the icon catalogue walks a few thousand settings rows, and doing that
 * twice a second inside {@code tick} is not a slow panel, it is a stuttering
 * client. A reader thread publishes finished strings and the tick copies them.
 */
public class DiscovererWindow extends Window {
    private final GameUI gui;
    private final Label[] readings;
    private final Label statusLbl;
    private final TextEntry chopEntry, foodEntry;
    private final CheckBox treeBox, bushBox, herbBox, chopBushBox;

    private Discoverer bot;
    private Thread thread;
    private double sinceRead = 0;

    private static final int ROWS = 9;

    public DiscovererWindow(GameUI gui) {
        super(UI.scale(new Coord(360, 400)), "Discoverer");
        // The X button sends wdgmsg("close") to a parent that has never heard of
        // this window, so it is pointed at show(false) — GameUI holds these for
        // the life of the session and toggles them.
        reqclose(() -> show(false));
        this.gui = gui;

        int y = 0;
        add(new Label("Meet one of every kind, try every option, drop the lot."),
            new Coord(0, y));
        y += UI.scale(20);

        add(new Button(UI.scale(110), "Start", this::start), new Coord(0, y));
        add(new Button(UI.scale(110), "Stop", this::stop), new Coord(UI.scale(120), y));
        add(new Button(UI.scale(110), "Reset ledger", this::reset),
            new Coord(UI.scale(240), y));
        y += UI.scale(28);

        add(new Label("Look for:"), new Coord(0, y));
        y += UI.scale(16);
        treeBox = add(new CheckBox("Trees"), new Coord(0, y));
        bushBox = add(new CheckBox("Bushes"), new Coord(UI.scale(90), y));
        herbBox = add(new CheckBox("Forageables"), new Coord(UI.scale(190), y));
        treeBox.a = bushBox.a = herbBox.a = true;
        y += UI.scale(24);

        // Every guess in this bot is one of these two words, so both are typed
        // rather than compiled in. See FRAMEWORK.md: a guess that cannot be
        // corrected without a rebuild costs a debugging session each time.
        add(new Label("Felling petal:"), new Coord(0, y));
        chopEntry = add(new TextEntry(UI.scale(90), "Chop"), new Coord(UI.scale(95), y));
        add(new Label("Food:"), new Coord(UI.scale(195), y));
        foodEntry = add(new TextEntry(UI.scale(110), ""), new Coord(UI.scale(240), y));
        y += UI.scale(26);

        chopBushBox = add(new CheckBox("Use that petal on bushes too (discovers nothing — off)"),
                          new Coord(0, y));
        chopBushBox.a = false;
        y += UI.scale(26);

        add(new Label("Test one step, wherever you're standing:"), new Coord(0, y));
        y += UI.scale(18);
        add(new Button(UI.scale(150), "Read nearest menu",
                       () -> step("read", Discoverer::stepReadMenu)), new Coord(0, y));
        add(new Button(UI.scale(90), "Drop litter",
                       () -> step("drop", Discoverer::stepDrop)), new Coord(UI.scale(160), y));
        add(new Button(UI.scale(100), "Re-read pack",
                       () -> step("keep", b -> b.stepKeep())), new Coord(UI.scale(258), y));
        y += UI.scale(28);

        readings = new Label[ROWS];
        for (int i = 0; i < ROWS; i++) {
            readings[i] = add(new Label(""), new Coord(0, y));
            y += UI.scale(16);
        }
        y += UI.scale(6);
        statusLbl = add(new Label(""), new Coord(0, y));
    }

    // ── Running it ───────────────────────────────────────────────────────────

    /**
     * The bot, configured from the panel.
     *
     * Kept between runs so the ledger it has loaded, the kinds it has given up
     * on and the counters all survive a stop and a start — which is what makes
     * pressing Stop to look at something a free action.
     */
    private Discoverer bot() {
        if (bot == null) {
            bot = new Discoverer(gui);
            bot.statusSink = this::status;
        }
        bot.chopOption = chopEntry.text().trim();
        bot.food = foodEntry.text().trim();
        bot.chopBushes = chopBushBox.a;
        bot.categories.clear();
        if (treeBox.a) bot.categories.add(GobCategory.TREE);
        if (bushBox.a) bot.categories.add(GobCategory.BUSHES);
        if (herbBox.a) bot.categories.add(GobCategory.HERBS);
        return bot;
    }

    private void start() {
        if (thread != null && thread.isAlive()) { status("Already running"); return; }
        if (chopEntry.text().trim().isEmpty()) {
            status("Name the petal that fells a tree first");
            return;
        }
        Discoverer b = bot();
        if (b.categories.isEmpty()) { status("Tick at least one thing to look for"); return; }
        thread = new Thread(b, "Discoverer");
        thread.setDaemon(true);
        thread.start();
        status("Running");
    }

    private void stop() {
        if (bot != null) bot.halt();
        if (thread != null) thread.interrupt();
        status("Stopped");
    }

    /**
     * Start the checklist over.
     *
     * Rarely what anyone wants — an item discovered stays discovered, so a
     * cleared ledger is a walk round the whole wood to earn nothing. It is here
     * because a ledger written while a guess was wrong records the wrong thing,
     * and then the only way to retry those options is to forget them.
     */
    private void reset() {
        if (thread != null && thread.isAlive()) { status("Stop the run first"); return; }
        bot().ledger().forget();
        status("Ledger cleared");
    }

    private interface Step { void run(Discoverer b) throws InterruptedException; }

    /**
     * Run one step off the UI thread.
     *
     * Every one of them blocks — on a walk, on a menu coming back from the
     * server — and blocking the UI thread would freeze the client while waiting
     * for the client.
     */
    private void step(String label, Step what) {
        if (thread != null && thread.isAlive()) { status("Stop the run first"); return; }
        final Discoverer b = bot();
        Thread t = new Thread(() -> {
            try {
                what.run(b);
            } catch (InterruptedException e) {
                status("Step interrupted");
            } catch (Throwable e) {
                gui.error("Step '" + label + "': " + e);
                e.printStackTrace();
            }
        }, "Discoverer-" + label);
        t.setDaemon(true);
        t.start();
    }

    private void status(String s) {
        if (statusLbl != null) statusLbl.settext(s);
    }

    // ── Readings ─────────────────────────────────────────────────────────────

    public void tick(double dt) {
        super.tick(dt);
        sinceRead += dt;
        if (sinceRead < 0.5) return;
        sinceRead = 0;
        try {
            // Capturing the bot reads widgets and so belongs on this thread;
            // everything the readings need is worked out on the reader's.
            subject = bot();
        } catch (RuntimeException e) {
        }
        if (reader == null) startReader();
        String[] rows = published;
        for (int i = 0; i < readings.length; i++)
            if (readings[i] != null)
                readings[i].settext(i < rows.length ? rows[i] : "");
    }

    private volatile String[] published = new String[0];
    private volatile Discoverer subject = null;
    private Thread reader;

    private void startReader() {
        reader = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(500);
                    Discoverer b = subject;
                    if (b != null) published = compose(b);
                } catch (InterruptedException e) {
                    return;
                } catch (RuntimeException e) {
                    published = new String[] { "readings unavailable: " + e };
                }
            }
        }, "Discoverer readings");
        reader.setDaemon(true);
        reader.start();
    }

    /** Off the UI thread. What the bot can see, not what it concluded. */
    private String[] compose(Discoverer b) {
        boolean running = thread != null && thread.isAlive();
        return new String[] {
            b.tally(),
            b.progressLine() + "   " + b.logsLine(),
            "doing: " + b.note + (running ? "   (running)" : "   (stopped)"),
            "target: " + (b.target.isEmpty() ? "-" : b.target),
            "heading: " + (b.heading.isEmpty() ? "-" : b.heading),
            "last menu on " + (b.lastMenuOn.isEmpty() ? "-" : b.lastMenuOn) + ":",
            "  [" + b.lastMenu + "]",
            "pack: " + b.litter() + " to drop, keeping " + b.keep.size()
                + " kind(s) it started with",
            b.taken + " options taken, " + b.finished + " kinds finished, "
                + b.dropped + " items dropped",
        };
    }

    public void close() {
        stop();
        reqdestroy();
    }

    public void destroy() {
        if (reader != null) reader.interrupt();
        super.destroy();
    }

    public boolean show(boolean show) {
        if (!show) stop();
        return super.show(show);
    }
}
