package haven.automated.bots;

import haven.Area;
import haven.Button;
import haven.CheckBox;
import haven.Coord;
import haven.GameUI;
import haven.Label;
import haven.MCache;
import haven.MapView;
import haven.UI;
import haven.Window;
import haven.automated.areas.MarkedArea;
import haven.automated.helpers.AreaSelectCallback;
import haven.automated.helpers.FishingAtlas;
import haven.automated.world.Anchor;
import haven.widgets.MultiSelectList;
import haven.widgets.SingleSelectList;
import haven.widgets.TwoOptionSwitch;

import java.awt.Color;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Control panel for {@link Angler}.
 *
 * Three things at once, and they are three because the job has three kinds of
 * unknown:
 *
 * <ul>
 * <li><b>Choices.</b> Which pole, which tackle, which fish, which ground. The
 *     tackle lists are multi-select and an empty list means "anything of that
 *     kind" — a bot that refuses to start because a box was not ticked is a bot
 *     nobody starts twice.</li>
 * <li><b>Steps.</b> Every interaction on its own button, testable standing next
 *     to the thing. Most of this job is a guess about a protocol nobody wrote
 *     down, and a wrong guess inside a round trip surfaces twenty minutes and
 *     three miles from its cause.</li>
 * <li><b>Readings.</b> What the bot can <em>see</em>, refreshed from the world
 *     rather than reported by the bot as it works — so they stay true while it
 *     is idle, while it is stopped, and while it is wrong.</li>
 * </ul>
 */
public class AnglerWindow extends Window {
    private static final String STORE = "angler.txt";
    /**
     * Characters that fit across the reading column.
     *
     * Matched to the window width on purpose. Set it too low and every line
     * wraps onto a second row, the rows run past the last label, and the tail
     * of the readings is silently dropped — which is the same failure as a
     * window taller than the screen, wearing a different hat.
     */
    private static final int WRAP = 110;

    private final GameUI gui;
    private Angler bot;
    private Thread thread;

    private Anchor delivery, tackle, homeWater, bestSpot;

    /** The two stages, as a list like everything else. */
    public static final java.util.List<String> STAGES =
        java.util.Arrays.asList("Surveying", "Fishing");

    private final SingleSelectList<String> stageList;
    /** Several fish, in the order they were chosen: preference, not a
     *  single choice. The window offers four at once. */
    private final MultiSelectList<String> fishList;
    private final TwoOptionSwitch<String> poleSwitch;
    private final MultiSelectList<String> lineList, hookList, baitList, lureList;
    private final Label baitLabel;
    private final CheckBox anyFishBox;
    private final Label deliveryLbl, tackleLbl, waterLbl, spotLbl, statusLbl;
    /**
     * Rows for the readings, with slack for wrapping.
     *
     * There are a dozen readings and several of them are long, so the row count
     * is not the reading count — a line that wraps takes two. Sized for the
     * worst case, because a reading that exists and is not drawn is worse than
     * one that was never written: the panel looks complete.
     */
    private final Label[] readings = new Label[18];

    private static final java.awt.Color[] TINT = {
        new java.awt.Color(60, 160, 255, 160),      // delivery
        new java.awt.Color(230, 190, 60, 160),      // tackle
        new java.awt.Color(80, 230, 200, 150),      // home water
        new java.awt.Color(255, 90, 200, 170),      // the marked fishing spot
    };
    private final MCache.RectOverlay[] ols = new MCache.RectOverlay[TINT.length];
    private final Area[] drawn = new Area[TINT.length];
    private final MCache.OverlayInfo[] info = new MCache.OverlayInfo[TINT.length];
    private double sinceDraw = 0, sinceRead = 0;

    /*
     * Laid out to FIT, which is not a detail.
     *
     * The readings are the whole point of the panel and they are at the bottom,
     * so a window taller than the screen puts exactly the part worth having
     * where nobody can read it — and it looks like the bot is telling you
     * something. Three columns across the top instead of a tall stack, short
     * words on the step buttons so six fit in a row, and the reading block
     * ending well inside the window.
     */
    private static final int W = 780, H = 640;
    /** Column origins. */
    private static final int C1 = 0, C2 = 160, C3 = 350;

    public AnglerWindow(GameUI gui) {
        super(UI.scale(new Coord(W, H)), "Angler");
        // The X button did nothing at all.
        //
        // It sends wdgmsg("close"), which for a window the client made itself
        // goes to a parent that has never heard of it. Pointed at show(false)
        // rather than at a destroy, because GameUI holds these windows for the
        // life of the session and toggles them with show(!visible) — tearing
        // one down would leave it holding a dead reference and the menu entry
        // would stop working. Each window's own show(false) already stops its
        // bot and clears its overlays.
        reqclose(() -> show(false));
        this.gui = gui;
        for (int i = 0; i < TINT.length; i++) info[i] = MarkedArea.makeInfo(TINT[i]);

        int c1 = UI.scale(C1), c2 = UI.scale(C2), c3 = UI.scale(C3);

        // ── Column 1: what to run, and the gear that has few options ─────────
        int y = 0;
        add(new Label("Stage:"), new Coord(c1, y));
        y += UI.scale(16);
        stageList = add(new SingleSelectList<>(UI.scale(150, 44), 18, STAGES),
                        new Coord(c1, y));
        y += UI.scale(50);
        add(new Label("Pole:"), new Coord(c1, y));
        y += UI.scale(16);
        poleSwitch = add(new TwoOptionSwitch<String>(UI.scale(150, 36), 18,
                                                    FishingAtlas.fishingPoles) {
            protected void changed(String sel, int idx) { poleChanged(sel); }
        }, new Coord(c1, y));
        y += UI.scale(42);
        add(new Label("Hook:"), new Coord(c1, y));
        y += UI.scale(16);
        hookList = add(new MultiSelectList<>(UI.scale(150, 54), 18,
                                             FishingAtlas.fishingHooks),
                       new Coord(c1, y));

        // ── Column 2: line, and which fish the fisher chases ─────────────────
        y = 0;
        add(new Label("Fishline:"), new Coord(c2, y));
        y += UI.scale(16);
        lineList = add(new MultiSelectList<>(UI.scale(180, 100), 18,
                                             FishingAtlas.fishingLines),
                       new Coord(c2, y));
        y += UI.scale(106);
        add(new Label("Fish to go after (any of these):"), new Coord(c2, y));
        y += UI.scale(16);
        fishList = add(new MultiSelectList<>(UI.scale(180, 100), 18,
                                             FishingAtlas.fishingOptions),
                       new Coord(c2, y));

        // ── Column 3: what goes on the hook, and the ground ──────────────────
        y = 0;
        baitLabel = add(new Label("Bait:"), new Coord(c3, y));
        y += UI.scale(16);
        baitList = add(new MultiSelectList<>(UI.scale(400, 100), 18,
                                             FishingAtlas.fishingBaits),
                       new Coord(c3, y));
        lureList = add(new MultiSelectList<>(UI.scale(400, 100), 18,
                                             FishingAtlas.fishingLures),
                       new Coord(c3, y));
        lureList.hide();
        y += UI.scale(106);

        add(new Label("Where the bot works:"), new Coord(c3, y));
        y += UI.scale(16);
        deliveryLbl = add(new Label(""), new Coord(c3, y));
        y += UI.scale(15);
        tackleLbl = add(new Label(""), new Coord(c3, y));
        y += UI.scale(15);
        waterLbl = add(new Label(""), new Coord(c3, y));
        y += UI.scale(15);
        spotLbl = add(new Label(""), new Coord(c3, y));
        y += UI.scale(20);

        int c3b = c3 + UI.scale(172);
        add(new Button(UI.scale(165), "Mark fish delivery",
                       () -> mark("delivery", a -> { delivery = a; saved(); })),
            new Coord(c3, y));
        add(new Button(UI.scale(165), "Mark tackle cupboards",
                       () -> mark("tackle", a -> { tackle = a; saved(); })),
            new Coord(c3b, y));
        y += UI.scale(26);
        add(new Button(UI.scale(165), "Mark home water",
                       () -> mark("home water", a -> { homeWater = a; saved(); })),
            new Coord(c3, y));
        // The override that lets the fisher be tested before there is an atlas.
        add(new Button(UI.scale(165), "Mark fishing spot",
                       () -> mark("fishing spot", a -> { bestSpot = a; saved(); })),
            new Coord(c3b, y));
        y += UI.scale(26);
        add(new Button(UI.scale(165), "Clear marks", () -> {
            delivery = null; tackle = null; homeWater = null; bestSpot = null; saved();
        }), new Coord(c3, y));
        add(new Button(UI.scale(165), "Clear fishing spot",
                       () -> { bestSpot = null; saved(); }), new Coord(c3b, y));

        // ── Full width from here down ────────────────────────────────────────
        y = UI.scale(286);
        anyFishBox = add(new CheckBox("Take whatever is biting if the chosen kind isn't offered"),
                         new Coord(c1, y));
        y += UI.scale(24);

        add(new Button(UI.scale(110), "Start", this::start), new Coord(c1, y));
        add(new Button(UI.scale(110), "Stop", this::stop), new Coord(UI.scale(120), y));
        add(new Button(UI.scale(150), "Report state",
                       () -> step("report", b -> b.stepReport())),
            new Coord(UI.scale(240), y));
        add(new Button(UI.scale(150), "Clear the atlas", this::clearAtlas),
            new Coord(UI.scale(400), y));
        add(new Button(UI.scale(150), "Clear map marks", this::clearMarks),
            new Coord(UI.scale(560), y));
        y += UI.scale(28);

        add(new Label("Test one step, standing next to the thing:"), new Coord(c1, y));
        y += UI.scale(18);

        // Short words on purpose: six across is one row saved, and a row saved
        // at the top is a reading visible at the bottom.
        String[][] steps = {
            {"Launch", "launch"},
            {"Ashore", "ashore"},
            {"Mend rod", "mend"},
            {"Cast here", "cast"},
            {"Survey 1", "survey"},
            {"Fish once", "fish"},
            {"Stow catch", "stow"},
            {"Off boat", "unload"},
            {"Into boat", "stowboat"},
            {"Deliver", "deliver"},
            {"Restock", "restock"},
            {"Trip home", "home"},
        };
        for (int i = 0; i < steps.length; i++) {
            final String what = steps[i][1];
            int bx = (i % 6) * UI.scale(116);
            int by = y + ((i / 6) * UI.scale(26));
            add(new Button(UI.scale(110), steps[i][0], () -> step(what, b -> runStep(b, what))),
                new Coord(bx, by));
        }
        y += (UI.scale(26) * 2) + UI.scale(6);

        statusLbl = add(new Label(""), new Coord(c1, y));
        y += UI.scale(18);

        add(new Label("Live readings:"), new Coord(c1, y));
        y += UI.scale(16);
        for (int i = 0; i < readings.length; i++) {
            readings[i] = add(new Label(""), new Coord(c1, y));
            y += UI.scale(14);
        }
        load();
        refresh();

        // Size the window to what is actually in it, rather than to a number
        // arrived at by adding up the layout by hand.
        //
        // The readings are the whole point of the panel and they are the last
        // thing in it, so an arithmetic slip puts exactly the useful part off
        // the bottom edge — and the window still looks finished, which is what
        // makes that mistake expensive rather than obvious. Asking the widgets
        // where they ended cannot be off by a row.
        //
        // After load(), because that shows one of the bait/lure lists and hides
        // the other, and contentsz() only counts what is visible.
        pack();
    }

    /** Which stage is selected. Defaults to surveying, because a list can be
     *  clicked back to nothing and "nothing" is not a job. */
    private boolean surveying() {
        return !STAGES.get(1).equals(stageList.getSelected());
    }

    private void poleChanged(String pole) {
        boolean casting = pole != null && pole.toLowerCase().contains("casting");
        if (casting) { baitList.hide(); lureList.show(); baitLabel.settext("Lure:"); }
        else { lureList.hide(); baitList.show(); baitLabel.settext("Bait:"); }
        stop();
    }

    // ── The bot ──────────────────────────────────────────────────────────────

    /**
     * The bot, kept alive between runs and re-configured from the panel every
     * time it is touched.
     *
     * One instance rather than a fresh one per press, because the atlas it has
     * loaded and the tiles it has given up on are worth keeping across a stop
     * and a start — and because the readings below have to be able to ask
     * something even while nothing is running.
     */
    private Angler bot() {
        if (bot == null) {
            bot = new Angler(gui);
            bot.statusSink = this::status;
            // Rigged straight away, because the readings below ask it questions
            // continuously and every helper is null until this has run.
            bot.ready();
        }
        // Never while it is running.
        //
        // The readings below call this twice a second. Pushing the panel's
        // settings in on every tick would overwrite anything the bot had
        // decided for itself half a second after it decided it, for ever, and
        // the symptom would be a bot ignoring its own state with nothing in the
        // log to explain it.
        if (thread == null || !thread.isAlive()) configure(bot);
        return bot;
    }

    private void configure(Angler b) {
        b.gear.pole = poleSwitch.getSelected();
        set(b.gear.lines, lineList.getSelected());
        set(b.gear.hooks, hookList.getSelected());
        set(b.gear.baits, baitList.getSelected());
        set(b.gear.lures, lureList.getSelected());
        set(b.targets, fishList.getSelected());
        b.mode = surveying() ? Angler.Mode.SURVEY : Angler.Mode.FISH;
        b.anyFish = anyFishBox.a;
        b.delivery = delivery;
        b.tackle = tackle;
        b.homeWater = homeWater;
        b.bestSpot = bestSpot;
    }

    private static void set(Set<String> into, List<String> from) {
        into.clear();
        if (from != null) into.addAll(from);
    }

    private void start() {
        if (thread != null && thread.isAlive()) { status("Already running"); return; }
        Angler b = bot();
        configure(b);                       // the panel wins at the moment of starting
        if (!b.surveyMode() && b.targets.isEmpty() && !b.anyFish) {
            status("Fishing needs at least one fish picked, or tick 'any fish'");
            return;
        }
        thread = new Thread(b, "Angler");
        thread.setDaemon(true);
        thread.start();
        status("Running");
    }

    private void stop() {
        if (bot != null) bot.halt();
        if (thread != null) thread.interrupt();
        status("Stopped");
    }

    private void clearAtlas() {
        if (thread != null && thread.isAlive()) { status("Stop the run first"); return; }
        bot().atlas.clear(gui);
        status("Atlas cleared");
    }

    /** Take the survey's pins off the map. Only ours — matched by the name
     *  prefix, so the player's own markers are never touched. */
    private void clearMarks() {
        if (thread != null && thread.isAlive()) { status("Stop the run first"); return; }
        int n = haven.automated.world.MapMarks.clear(gui, Angler.MARK_PREFIX);
        status("Removed " + n + " map marks");
    }

    private interface Step { void run(Angler b) throws InterruptedException; }

    private void step(String label, Step what) {
        if (thread != null && thread.isAlive()) { status("Stop the run first"); return; }
        final Angler b = bot();
        Thread t = new Thread(() -> {
            try {
                what.run(b);
            } catch (InterruptedException e) {
                status("Step interrupted");
            } catch (Throwable e) {
                gui.error("Angler step '" + label + "': " + e);
                e.printStackTrace();
            }
        }, "Angler-" + label);
        t.setDaemon(true);
        t.start();
        status("Running step: " + label);
    }

    private static void runStep(Angler b, String what) throws InterruptedException {
        switch (what) {
            case "launch":   b.stepLaunch(); break;
            case "ashore":   b.stepAshore(); break;
            case "mend":     b.stepMend(); break;
            case "cast":     b.stepCastHere(); break;
            case "survey":   b.stepSurveyOne(); break;
            case "fish":     b.stepFishOnce(); break;
            case "stow":     b.stepStow(); break;
            case "unload":   b.stepUnloadBoat(); break;
            case "stowboat": b.stepStowBoat(); break;
            case "deliver":  b.stepDeliver(); break;
            case "restock":  b.stepRestock(); break;
            case "home":     b.stepHome(); break;
            default: break;
        }
    }

    // ── Marks ────────────────────────────────────────────────────────────────

    private void mark(String what, java.util.function.Consumer<Anchor> got) {
        MapView mv = gui.map;
        if (mv == null) return;
        mv.registerAreaSelect(new AreaSelectCallback() {
            public void areaselect(Coord ul, Coord br) {
                Anchor a = Anchor.of(gui, what, ul, br);
                if (a == null) {
                    status("Couldn't mark that — is the ground loaded?");
                    return;
                }
                got.accept(a);
                gui.msg("Angler: " + what + " marked (" + a.size.x + "×" + a.size.y
                        + " tiles)", Color.WHITE);
            }
        });
        mv.areaSelect = true;
        status("Drag a rectangle on the ground for the " + what);
    }

    private void saved() { save(); refresh(); }

    private void refresh() {
        deliveryLbl.settext("delivery:     " + describe(delivery));
        tackleLbl.settext("tackle:       " + describe(tackle));
        waterLbl.settext("home water:   " + describe(homeWater));
        spotLbl.settext("fishing spot: " + describe(bestSpot)
                        + (bestSpot == null ? " — using the atlas" : " — overrides the atlas"));
    }

    private String describe(Anchor a) {
        if (a == null) return "(not marked)";
        Area t = a.tiles(gui);
        return a.size.x + "×" + a.size.y + (t == null ? " (elsewhere)" : " (here)");
    }

    // ── Readings ─────────────────────────────────────────────────────────────

    public void tick(double dt) {
        super.tick(dt);
        sinceRead += dt;
        if (sinceRead >= 0.5) {
            sinceRead = 0;
            // Capturing the bot is a widget read and belongs here; everything
            // the READINGS need is worked out on the reader thread.
            try {
                subject = bot();
            } catch (RuntimeException e) {
            }
            if (reader == null) startReader();
            readings();
        }
        sinceDraw += dt;
        if (sinceDraw < 1.0) return;
        sinceDraw = 0;
        try {
            if (gui.map == null || gui.map.glob == null) return;
            MCache map = gui.map.glob.map;
            Anchor[] all = {delivery, tackle, homeWater, bestSpot};
            for (int i = 0; i < all.length; i++) band(map, i, all[i]);
        } catch (RuntimeException e) {
            // Decoration never takes the window down.
        }
    }

    /**
     * Ask the world, not the bot.
     *
     * Deliberately reading through a bot instance that may not be running: what
     * is wanted here is what a bot standing where the character stands would
     * see, and that is exactly as useful when nothing is running — more so,
     * because that is when someone is trying to work out why.
     *
     * <h2>None of it happens on the UI thread</h2>
     *
     * This used to be computed here, in {@link #tick}, which runs holding
     * {@code synchronized(ui)}. Some of these lines are not cheap and one of
     * them is not remotely cheap: {@code nextLine} calls {@code nextSample},
     * which floods the water out to {@code reachTiles} — thousands of tile
     * reads, several times a second, on the thread that draws the game. That is
     * not a slow panel, it is a frozen client, and it gets worse the longer a
     * survey runs because the search grows.
     *
     * The general form of trap 21: a reading must never do work the UI thread
     * has to wait for. So the work moved to a thread of its own that publishes
     * finished strings, and the tick does nothing but copy them into labels.
     * A reading half a second stale costs nothing to look at.
     */
    private void readings() {
        String[] rows = published;
        for (int i = 0; i < readings.length; i++)
            if (readings[i] != null)
                readings[i].settext(i < rows.length ? rows[i] : "");
    }

    /** Finished lines, written by the reader thread and read by the tick. */
    private volatile String[] published = new String[0];
    /** The bot the reader should ask. Captured on the UI thread, because
     *  {@link #bot()} reads the widgets and those belong to it. */
    private volatile Angler subject = null;
    private Thread reader;

    private void startReader() {
        reader = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(500);
                    Angler b = subject;
                    if (b != null) published = compose(b);
                } catch (InterruptedException e) {
                    return;
                } catch (RuntimeException e) {
                    published = new String[] { "readings unavailable: " + e };
                }
            }
        }, "Angler readings");
        reader.setDaemon(true);
        reader.start();
    }

    /** Every reading, wrapped to the label width. Off the UI thread. */
    private String[] compose(Angler b) {
        String[] lines = {
            b.vitalsLine(),
            b.waterLine(),
            b.profileLine(),
            b.landingLine(),
            b.boatLine(),
            b.bagLine(),
            b.barrowLine(),
            b.planLine(),
            b.gear.describe(b),
            b.atlasLine(),
            b.actionLine(),
            b.nextLine(),
            b.marksLine(),
            b.guessLine(),
            "doing: " + b.note
                + (thread != null && thread.isAlive() ? "  (running)" : "  (stopped)"),
        };
        List<String> rows = new ArrayList<>();
        for (String line : lines) {
            if (line == null) continue;
            while (line.length() > WRAP) {
                int cut = line.lastIndexOf(' ', WRAP);
                if (cut <= 0) cut = WRAP;
                rows.add(line.substring(0, cut));
                line = "    " + line.substring(cut).trim();
            }
            rows.add(line);
        }
        return rows.toArray(new String[0]);
    }

    private void band(MCache map, int i, Anchor a) {
        Area want = (a == null) ? null : a.tiles(gui);
        if (want == null) {
            if (ols[i] != null) { map.remove(ols[i]); ols[i] = null; }
            drawn[i] = null;
            return;
        }
        if (ols[i] != null && want.equals(drawn[i])) return;
        if (ols[i] != null) map.remove(ols[i]);
        ols[i] = map.new RectOverlay(info[i], want);
        map.add(ols[i]);
        drawn[i] = want;
    }

    private void undraw() {
        try {
            if (gui.map != null && gui.map.glob != null) {
                MCache map = gui.map.glob.map;
                for (int i = 0; i < ols.length; i++)
                    if (ols[i] != null) map.remove(ols[i]);
            }
        } catch (RuntimeException ignored) {
        }
        for (int i = 0; i < ols.length; i++) { ols[i] = null; drawn[i] = null; }
    }

    private void status(String s) {
        if (statusLbl != null) statusLbl.settext(s);
    }

    // ── Storage ──────────────────────────────────────────────────────────────

    private void save() {
        try (PrintWriter w = new PrintWriter(Anchor.dataFile(STORE))) {
            if (delivery != null) w.println("delivery " + delivery.store());
            if (tackle != null) w.println("tackle " + tackle.store());
            if (homeWater != null) w.println("water " + homeWater.store());
            if (bestSpot != null) w.println("spot " + bestSpot.store());
            w.println("stage|" + (surveying() ? STAGES.get(0) : STAGES.get(1)));
            w.println("pole|" + poleSwitch.getSelected());
            w.println("lines|" + String.join(";", lineList.getSelected()));
            w.println("hooks|" + String.join(";", hookList.getSelected()));
            w.println("baits|" + String.join(";", baitList.getSelected()));
            w.println("lures|" + String.join(";", lureList.getSelected()));
            w.println("fish|" + String.join(";", fishList.getSelected()));
            w.println("anyfish|" + anyFishBox.a);
        } catch (Exception e) {
            status("Couldn't save: " + e.getMessage());
        }
    }

    private void load() {
        File f = Anchor.dataFile(STORE);
        if (!f.isFile()) return;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                int bar = line.indexOf('|');
                if (bar > 0) {
                    String key = line.substring(0, bar), val = line.substring(bar + 1);
                    switch (key) {
                        case "pole":    poleSwitch.select(val); break;
                        case "lines":   lineList.select(split(val)); break;
                        case "hooks":   hookList.select(split(val)); break;
                        case "baits":   baitList.select(split(val)); break;
                        case "lures":   lureList.select(split(val)); break;
                        case "fish":    fishList.select(split(val)); break;
                        case "stage":   stageList.select(val); break;
                        case "anyfish": anyFishBox.a = Boolean.parseBoolean(val); break;
                        default: break;
                    }
                    continue;
                }
                int sp = line.indexOf(' ');
                if (sp < 0) continue;
                Anchor a = Anchor.parse(line.substring(sp + 1));
                if (a == null) continue;
                switch (line.substring(0, sp)) {
                    case "delivery": delivery = a; break;
                    case "tackle":   tackle = a; break;
                    case "water":    homeWater = a; break;
                    case "spot":     bestSpot = a; break;
                    default: break;
                }
            }
        } catch (Exception ignored) {
        }
        // A list can be clicked back to nothing, and a file written before this
        // setting existed has no stage line at all. Either way, default.
        if (stageList.getSelected() == null) stageList.select(STAGES.get(0));
        poleChanged(poleSwitch.getSelected());
    }

    private static Set<String> split(String s) {
        Set<String> out = new LinkedHashSet<>();
        if (s == null || s.isEmpty()) return out;
        for (String p : s.split(";")) if (!p.trim().isEmpty()) out.add(p.trim());
        return out;
    }

    public void close() { stop(); save(); undraw(); reqdestroy(); }

    public void destroy() {
        if (reader != null) { reader.interrupt(); reader = null; }
        undraw();
        super.destroy();
    }

    public boolean show(boolean show) {
        if (!show) { stop(); save(); undraw(); }
        return super.show(show);
    }
}
