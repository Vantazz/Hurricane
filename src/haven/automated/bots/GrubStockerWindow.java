package haven.automated.bots;

import haven.Area;
import haven.Button;
import haven.Coord;
import haven.GameUI;
import haven.Label;
import haven.MCache;
import haven.MapView;
import haven.UI;
import haven.Window;
import haven.automated.areas.MarkedArea;
import haven.automated.helpers.AreaSelectCallback;
import haven.automated.world.Anchor;

import java.awt.Color;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.PrintWriter;

/**
 * Control panel for {@link GrubStocker}.
 *
 * Four patches of ground, marked here and stored here in the bot's own file.
 * Drawn in the world as well, because a job defined by four rectangles nobody
 * can see is a job whose every failure begins with an argument about where it
 * was told to go.
 */
public class GrubStockerWindow extends Window {
    private static final String STORE = "grubstocker.txt";

    private final GameUI gui;
    private Anchor thicket, fire, cupboards, wood;
    private final Label thicketLbl, fireLbl, cupLbl, woodLbl, statusLbl;
    private final Button dangerBtn;
    private GrubStocker bot;
    private Thread thread;

    private static final java.awt.Color[] TINT = {
        new java.awt.Color(90, 200, 60, 150),       // thicket
        new java.awt.Color(255, 140, 40, 170),      // fire
        new java.awt.Color(60, 120, 255, 170),      // cupboards
        new java.awt.Color(180, 120, 60, 150),      // woodpile
    };
    private final MCache.RectOverlay[] ols = new MCache.RectOverlay[4];
    private final Area[] drawn = new Area[4];
    private final MCache.OverlayInfo[] info = new MCache.OverlayInfo[4];
    private double sinceDraw = 0;
    private double sinceRead = 0;
    /**
     * Room for the readings to wrap into.
     *
     * They were written as one long line each and drawn into a window barely a
     * third their width, so most of every reading was off the edge of the
     * screen — which makes a debug panel worse than none, since it looks like
     * it is telling you something.
     */
    private final Label[] debug = new Label[22];

    /** Characters that fit across the panel. */
    private static final int WRAP = 74;

    public GrubStockerWindow(GameUI gui) {
        super(UI.scale(new Coord(560, 620)), "Grub Stocker");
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
        for (int i = 0; i < 4; i++) info[i] = MarkedArea.makeInfo(TINT[i]);

        int y = 0;
        add(new Label("Mark the four places this round trip uses:"), new Coord(0, y));
        y += UI.scale(18);

        thicketLbl = add(new Label(""), new Coord(0, y));
        y += UI.scale(15);
        fireLbl = add(new Label(""), new Coord(0, y));
        y += UI.scale(15);
        cupLbl = add(new Label(""), new Coord(0, y));
        y += UI.scale(15);
        woodLbl = add(new Label(""), new Coord(0, y));
        y += UI.scale(20);

        add(new Button(UI.scale(130), "Mark thicket",
                       () -> mark("thicket", a -> { thicket = a; done(); })), new Coord(0, y));
        add(new Button(UI.scale(130), "Mark fireplace",
                       () -> mark("fireplace", a -> { fire = a; done(); })),
            new Coord(UI.scale(140), y));
        y += UI.scale(26);
        add(new Button(UI.scale(130), "Mark cupboards",
                       () -> mark("cupboards", a -> { cupboards = a; done(); })), new Coord(0, y));
        add(new Button(UI.scale(130), "Mark woodpile",
                       () -> mark("woodpile", a -> { wood = a; done(); })),
            new Coord(UI.scale(140), y));
        y += UI.scale(28);

        add(new Button(UI.scale(130), "Start", this::start), new Coord(0, y));
        add(new Button(UI.scale(130), "Stop", this::stop), new Coord(UI.scale(140), y));
        y += UI.scale(28);

        // Each interaction on its own, for the same reason the chopper has them:
        // most of this job is a guess about a protocol nobody wrote down, and a
        // wrong guess inside a round trip surfaces minutes away from its cause.
        add(new Label("Test one step, wherever you're standing:"), new Coord(0, y));
        y += UI.scale(18);
        add(new Button(UI.scale(130), "Collect ticks",
                       () -> step("gather", b -> b.stepGather())), new Coord(0, y));
        add(new Button(UI.scale(130), "Cook",
                       () -> step("cook", b -> b.stepCook())), new Coord(UI.scale(140), y));
        y += UI.scale(26);
        add(new Button(UI.scale(130), "Light fire",
                       () -> step("light", b -> b.stepLight())), new Coord(0, y));
        add(new Button(UI.scale(130), "Store food",
                       () -> step("store", b -> b.stepDeposit())), new Coord(UI.scale(140), y));
        y += UI.scale(26);
        // The one that settles the threshold: it prints what the meters actually
        // read, so "keep above 8000%" can be turned into the number this client
        // holds instead of a guess about which readout was meant.
        add(new Button(UI.scale(130), "Report state",
                       () -> step("report", b -> b.stepReport())), new Coord(0, y));
        dangerBtn = add(new Button(UI.scale(130), dangerLabel(), this::toggleDanger),
                        new Coord(UI.scale(140), y));
        y += UI.scale(28);

        statusLbl = add(new Label(""), new Coord(0, y));
        y += UI.scale(20);

        // Everything the bot can see, said out loud and kept current.
        //
        // Most of what goes wrong in a job like this is a disagreement between
        // what the world is and what the bot believes — a fireplace it thinks is
        // lit, a cupboard it thinks has room, a threshold set against the wrong
        // readout. None of that is visible from the outside, and reconstructing
        // it from chat after the fact is how the last week went.
        //
        // These are read from the world every half second rather than reported
        // by the bot as it works, so they stay true while it is idle, while it
        // is stopped, and while it is wrong.
        add(new Label("Live readings:"), new Coord(0, y));
        y += UI.scale(16);
        for (int i = 0; i < debug.length; i++) {
            debug[i] = add(new Label(""), new Coord(0, y));
            y += UI.scale(14);
        }

        load();
        refresh();
    }

    private void done() { save(); refresh(); }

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
                gui.msg("Grub Stocker: " + what + " marked (" + a.size.x + "×"
                        + a.size.y + " tiles)", Color.WHITE);
            }
        });
        mv.areaSelect = true;
        status("Drag a rectangle on the ground for the " + what);
    }

    public void tick(double dt) {
        super.tick(dt);
        sinceRead += dt;
        if (sinceRead >= 0.5) {
            sinceRead = 0;
            readings();
        }
        sinceDraw += dt;
        if (sinceDraw < 1.0) return;
        sinceDraw = 0;
        try {
            if (gui.map == null || gui.map.glob == null) return;
            MCache map = gui.map.glob.map;
            Anchor[] all = {thicket, fire, cupboards, wood};
            for (int i = 0; i < 4; i++) band(map, i, all[i]);
        } catch (RuntimeException e) {
            // Decoration never takes the window down.
        }
    }

    /** Ask the world, not the bot. */
    private void readings() {
        try {
            if (bot == null) bot = new GrubStocker(gui, thicket, fire, cupboards, wood);
            bot.thicket = thicket;
            bot.fire = fire;
            bot.store = cupboards;
            bot.wood = wood;
            String[] lines = {
                bot.vitals(),
                bot.bag(),
                bot.fireplace(),
                bot.shelves(),
                bot.piles(),
                bot.craft(),
                bot.ground(),
                "doing: " + bot.note
                    + (thread != null && thread.isAlive() ? "  (running)" : "  (stopped)"),
            };
            // Wrapped at word boundaries, so a long reading spills onto the
            // next row instead of off the window.
            java.util.List<String> rows = new java.util.ArrayList<>();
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
            for (int i = 0; i < debug.length; i++)
                if (debug[i] != null)
                    debug[i].settext(i < rows.size() ? rows.get(i) : "");
        } catch (RuntimeException e) {
            if (debug[0] != null) debug[0].settext("readings unavailable: " + e);
        }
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
                for (int i = 0; i < 4; i++) if (ols[i] != null) map.remove(ols[i]);
            }
        } catch (RuntimeException ignored) {
        }
        for (int i = 0; i < 4; i++) { ols[i] = null; drawn[i] = null; }
    }

    private void refresh() {
        thicketLbl.settext("Thicket:    " + describe(thicket));
        fireLbl.settext("Fireplace:  " + describe(fire));
        cupLbl.settext("Cupboards:  " + describe(cupboards));
        woodLbl.settext("Woodpile:   " + describe(wood));
    }

    private String describe(Anchor a) {
        if (a == null) return "(not marked)";
        return a.size.x + "×" + a.size.y + (a.tiles(gui) == null ? " (elsewhere)" : " (here)");
    }

    private String dangerLabel() {
        boolean on = gui.botAreaManager != null && gui.botAreaManager.dangerMActive();
        return on ? "Mouse=animal: ON" : "Mouse=animal: OFF";
    }

    private void toggleDanger() {
        if (gui.botAreaManager == null) { status("Area manager isn't up yet"); return; }
        gui.botAreaManager.toggleDangerM();
        dangerBtn.change(dangerLabel());
    }

    private void start() {
        if (thicket == null || fire == null || cupboards == null) {
            status("Mark the thicket, fireplace and cupboards first");
            return;
        }
        if (thread != null && thread.isAlive()) { status("Already running"); return; }
        bot = new GrubStocker(gui, thicket, fire, cupboards, wood);
        bot.statusSink = this::status;
        thread = new Thread(bot, "GrubStocker");
        thread.setDaemon(true);
        thread.start();
        status("Running");
    }

    private void stop() {
        if (bot != null) bot.halt();
        if (thread != null) thread.interrupt();
        status("Stopped");
    }

    private interface Step { void run(GrubStocker b) throws InterruptedException; }

    private void step(String label, Step what) {
        if (thread != null && thread.isAlive()) { status("Stop the run first"); return; }
        if (bot == null) bot = new GrubStocker(gui, thicket, fire, cupboards, wood);
        bot.statusSink = this::status;
        final GrubStocker b = bot;
        Thread t = new Thread(() -> {
            try {
                what.run(b);
            } catch (InterruptedException e) {
                status("Step interrupted");
            } catch (Throwable e) {
                gui.error("Step '" + label + "': " + e);
                e.printStackTrace();
            }
        }, "GrubStocker-" + label);
        t.setDaemon(true);
        t.start();
    }

    private void status(String s) {
        if (statusLbl != null) statusLbl.settext(s);
    }

    private void save() {
        try (PrintWriter w = new PrintWriter(Anchor.dataFile(STORE))) {
            if (thicket != null) w.println("thicket " + thicket.store());
            if (fire != null) w.println("fire " + fire.store());
            if (cupboards != null) w.println("cup " + cupboards.store());
            if (wood != null) w.println("wood " + wood.store());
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
                int sp = line.indexOf(' ');
                if (sp < 0) continue;
                Anchor a = Anchor.parse(line.substring(sp + 1));
                if (a == null) continue;
                switch (line.substring(0, sp)) {
                    case "thicket": thicket = a; break;
                    case "fire": fire = a; break;
                    case "cup": cupboards = a; break;
                    case "wood": wood = a; break;
                    default: break;
                }
            }
        } catch (Exception ignored) {
        }
    }

    public void close() { stop(); undraw(); reqdestroy(); }

    public void destroy() { undraw(); super.destroy(); }

    public boolean show(boolean show) {
        if (!show) { stop(); undraw(); }
        return super.show(show);
    }
}
