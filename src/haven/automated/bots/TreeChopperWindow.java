package haven.automated.bots;

import haven.Area;
import haven.Button;
import haven.Coord;
import haven.GameUI;
import haven.Gob;
import haven.GobPermanentHighlight;
import haven.Label;
import haven.Loading;
import haven.MCache;
import haven.MapView;
import haven.Resource;
import haven.UI;
import haven.Utils;
import haven.Window;
import haven.automated.areas.MarkedArea;
import haven.automated.bot.Needs;
import haven.automated.helpers.AreaSelectCallback;
import haven.automated.world.Anchor;

import java.awt.Color;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.PrintWriter;
import java.util.HashSet;
import java.util.Set;

/**
 * Control panel for {@link TreeChopper}.
 *
 * The bot's two patches of ground are marked from here and stored here, in the
 * bot's own file. It does not read the marked-area registry and does not care
 * what is in it: that window is a test harness for the movement framework, and
 * a job whose definition lives in a test harness is a job that breaks when
 * somebody clears it out to test something else.
 *
 * Marking is a drag on the ground, the same gesture the framework uses, because
 * it is the client's own gesture — but the rectangle it produces is turned into
 * an {@link Anchor} here and belongs to this bot alone.
 */
public class TreeChopperWindow extends Window {
    private static final String STORE = "treechopper.txt";

    private final GameUI gui;
    private Anchor chopArea, dropArea;
    private final Label chopLbl, dropLbl, needsLbl, statusLbl, progLbl;
    private final Button dangerBtn;
    private TreeChopper bot;
    private Thread thread;

    public TreeChopperWindow(GameUI gui) {
        super(UI.scale(new Coord(300, 372)), "Tree Chopper");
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

        int y = 0;
        add(new Label("Mark the two patches of ground this job uses:"), new Coord(0, y));
        y += UI.scale(18);

        chopLbl = add(new Label(""), new Coord(0, y));
        y += UI.scale(16);
        add(new Button(UI.scale(130), "Mark chop area", () -> mark("chop", a -> {
            chopArea = a;
            save();
            refresh();
        })), new Coord(0, y));
        add(new Button(UI.scale(130), "Mark delivery", () -> mark("delivery", a -> {
            dropArea = a;
            save();
            refresh();
        })), new Coord(UI.scale(140), y));
        y += UI.scale(26);

        dropLbl = add(new Label(""), new Coord(0, y));
        y += UI.scale(22);

        // Water and food are reported here and marked in Bot Needs.
        //
        // They were briefly markable from this window too, writing to the same
        // shared file — and that was still wrong. Two places to set one thing is
        // two places to look when it is set to the wrong thing, and the whole
        // reason the marks are shared is that a well belongs to the character
        // rather than to a job. One window owns them; every other window says
        // where they are and sends you there.
        needsLbl = add(new Label(""), new Coord(0, y));
        y += UI.scale(18);

        add(new Button(UI.scale(130), "Start", this::start), new Coord(0, y));
        add(new Button(UI.scale(130), "Stop", this::stop), new Coord(UI.scale(140), y));
        y += UI.scale(28);

        // One button per interaction the job depends on.
        //
        // Every one of these is a guess about a protocol nobody wrote down, and
        // run only as part of the whole job a wrong guess surfaces as "it
        // stopped" long after the thing that actually failed — with a walk to
        // the woods between each attempt. Pulled on its own, standing next to a
        // cart, each one answers in a second.
        add(new Label("Test one step, wherever you're standing:"), new Coord(0, y));
        y += UI.scale(18);
        add(new Button(UI.scale(130), "Take from cart",
                       () -> step("take", b -> b.stepTakeFromCart())), new Coord(0, y));
        add(new Button(UI.scale(130), "Put in cart",
                       () -> step("stow", b -> b.stepStow())), new Coord(UI.scale(140), y));
        y += UI.scale(26);
        add(new Button(UI.scale(130), "Count cart",
                       () -> step("count", b -> b.stepCount())), new Coord(0, y));
        add(new Button(UI.scale(130), "Place log",
                       () -> step("place", b -> b.stepPlace())), new Coord(UI.scale(140), y));
        y += UI.scale(28);

        // A hazard you can put wherever you like.
        //
        // Waiting for a boar to wander past is no way to find out whether the
        // bot backs off from one — the interesting cases are the ones you cannot
        // arrange: something arriving mid-chop, mid-haul, or standing between the
        // cart and the pile. Armed, the ground under the cursor counts as a
        // dangerous animal, so any of those can be staged in a second by moving
        // the mouse.
        //
        // The same probe the framework's own tester uses, so what is being
        // exercised here is the real avoidance path and not a copy of it.
        dangerBtn = add(new Button(UI.scale(272), dangerLabel(), this::toggleDanger),
                        new Coord(0, y));
        y += UI.scale(24);

        progLbl = add(new Label(""), new Coord(0, y));
        add(new Button(UI.scale(130), "Reset sweep", () -> {
            if (bot == null) bot = new TreeChopper(gui, chopArea, dropArea);
            if (job != null) job.reset();
            bot.resetProgress();
            refresh();
        }), new Coord(UI.scale(140), y));
        y += UI.scale(26);

        statusLbl = add(new Label(""), new Coord(0, y));
        load();
        Needs.load(gui);
        refresh();
    }

    /**
     * Arm a drag-select and turn whatever comes back into ground of our own.
     *
     * The callback is registered directly with the map rather than through the
     * area manager, which is the whole point: the gesture is the client's, the
     * result is the bot's.
     */
    private void mark(String what, java.util.function.Consumer<Anchor> done) {
        MapView mv = gui.map;
        if (mv == null) return;
        mv.registerAreaSelect(new AreaSelectCallback() {
            public void areaselect(Coord ul, Coord br) {
                Anchor a = Anchor.of(gui, what, ul, br);
                if (a == null) {
                    status("Couldn't mark that — is the ground loaded?");
                    return;
                }
                done.accept(a);
                gui.msg("Tree Chopper: " + what + " area marked ("
                        + a.size.x + "×" + a.size.y + " tiles)", Color.WHITE);
            }
        });
        mv.areaSelect = true;
        status("Drag a rectangle on the ground for the " + what + " area");
    }

    // ── Showing the job in the world ─────────────────────────────────────────
    //
    // Both ends of this job are rectangles of ground with nothing to see, and
    // the trees it means are indistinguishable from the trees it does not. A
    // marked area you cannot see is a marked area you cannot check, and every
    // report of the bot "going to the wrong place" begins with nobody being able
    // to tell where the right place was.

    private MCache.RectOverlay dropOl = null;
    private Area dropDrawn = null;
    /** The remaining job, whatever shape it has left. Not a rectangle: ground
     *  seen to be empty leaves it, so what is drawn is what is actually left. */
    private MCache.LocalOverlay jobOl = null;
    private ChopMap job = null;
    private final Set<Long> lit = new HashSet<>();
    private double sinceDraw = 0;

    private static final MCache.OverlayInfo DROP_INFO =
        MarkedArea.makeInfo(new java.awt.Color(60, 120, 255, 200));
    private static final MCache.OverlayInfo CHOP_INFO =
        MarkedArea.makeInfo(new java.awt.Color(90, 200, 60, 140));

    public void tick(double dt) {
        super.tick(dt);
        sinceDraw += dt;
        if (sinceDraw < 1.0) return;
        sinceDraw = 0;
        try {
            redraw();
        } catch (Loading l) {
            // Map still arriving; try again next second.
        } catch (RuntimeException e) {
            // Never let decoration take the window down.
        }
    }

    private void redraw() {
        if (gui.map == null || gui.map.glob == null) return;
        MCache map = gui.map.glob.map;
        dropOl = band(map, dropOl, dropArea, DROP_INFO, true);
        jobOverlay(map);
        lightTrees();
    }

    /**
     * Show what is left of the chop job, and keep it up to date by looking.
     *
     * The window observes as well as the bot, so the picture shrinks while you
     * stand there watching — before the job is even started, and whether or not
     * it is running. Which is what makes it useful: you can see what the bot
     * would consider left to do without setting it going.
     */
    private void jobOverlay(MCache map) {
        if (chopArea == null) {
            if (jobOl != null) { map.remove(jobOl); jobOl = null; }
            job = null;
            return;
        }
        if (job == null || !job.area.equals2(chopArea)) {
            if (jobOl != null) { map.remove(jobOl); jobOl = null; }
            job = new ChopMap(chopArea).exclude(dropArea);
        }
        job.observe(gui);
        if (jobOl == null) {
            jobOl = job.overlay(gui, CHOP_INFO);
            map.add(jobOl);
        }
        map.olseq++;                        // the shape changed; redraw it
    }

    /** The live job, so the bot and the picture are the same object. */
    ChopMap job() {
        if (job == null && chopArea != null) job = new ChopMap(chopArea).exclude(dropArea);
        return job;
    }

    /**
     * Keep one overlay matching one area, redrawing only when it has moved.
     *
     * The absolute tiles an anchor resolves to change whenever the level does,
     * so the rectangle is re-asked for every second — but replacing it every
     * second would flicker, so it is replaced only when the answer differs.
     */
    private MCache.RectOverlay band(MCache map, MCache.RectOverlay ol, Anchor a,
                                    MCache.OverlayInfo info, boolean drop) {
        Area want = (a == null) ? null : a.tiles(gui);
        if (want == null) {
            if (ol != null) { map.remove(ol); ol = null; }
            dropDrawn = null;
            return null;
        }
        if (ol != null && want.equals(dropDrawn)) return ol;
        if (ol != null) map.remove(ol);
        MCache.RectOverlay made = map.new RectOverlay(info, want);
        map.add(made);
        dropDrawn = want;
        return made;
    }

    /**
     * Mark the trees this job means, and unmark the ones it stops meaning.
     *
     * Tracked by id rather than recomputed, because a highlight left on a tree
     * that has been felled — or on one outside an area that has since been
     * re-marked — is worse than none: it says the bot intends something it does
     * not.
     */
    private void lightTrees() {
        // Highlighted by the same rule the ground is drawn by.
        //
        // Judging trees against the marked rectangle while drawing the ground
        // from the live map lets the two disagree — a tree lit up as work
        // standing on ground the map has struck off — and there is no way to
        // tell from outside which of the two is lying.
        ChopMap m = job();
        Set<Long> want = new HashSet<>();
        if (m != null) {
            for (Gob g : Utils.getAllGobs(gui)) {
                String rn;
                try {
                    Resource res = g.getres();
                    if (res == null || res.name == null) continue;
                    rn = res.name;
                } catch (Loading l) {
                    continue;
                }
                if (!rn.startsWith("gfx/terobjs/trees/")
                    || rn.endsWith("log") || rn.endsWith("stump")
                    || rn.equals("gfx/terobjs/trees/oldtrunk")) continue;
                if (!m.live(gui, g.rc.floor(MCache.tilesz))) continue;
                want.add(g.id);
                if (lit.add(g.id)) g.setattr(new GobPermanentHighlight(g));
            }
        }
        for (java.util.Iterator<Long> it = lit.iterator(); it.hasNext(); ) {
            long id = it.next();
            if (want.contains(id)) continue;
            it.remove();
            try {
                Gob g = gui.ui.sess.glob.oc.getgob(id);
                if (g != null) g.delattr(GobPermanentHighlight.class);
            } catch (RuntimeException ignored) {
            }
        }
    }

    /** Take the decoration back down with the window. */
    private void undraw() {
        try {
            if (gui.map != null && gui.map.glob != null) {
                MCache map = gui.map.glob.map;
                if (dropOl != null) map.remove(dropOl);
                if (jobOl != null) map.remove(jobOl);
            }
        } catch (RuntimeException ignored) {
        }
        dropOl = null;
        jobOl = null;
        dropDrawn = null;
        for (long id : lit) {
            try {
                Gob g = gui.ui.sess.glob.oc.getgob(id);
                if (g != null) g.delattr(GobPermanentHighlight.class);
            } catch (RuntimeException ignored) {
            }
        }
        lit.clear();
    }

    private String dangerLabel() {
        boolean on = gui.botAreaManager != null && gui.botAreaManager.dangerMActive();
        return on ? "Mouse = animal: ON (click to stop)"
                  : "Mouse = animal: OFF (click to arm)";
    }

    private void toggleDanger() {
        if (gui.botAreaManager == null) {
            status("Area manager isn't up yet");
            return;
        }
        gui.botAreaManager.toggleDangerM();
        dangerBtn.change(dangerLabel());
        status(gui.botAreaManager.dangerMActive()
               ? "Armed — the ground under your cursor is now a dangerous animal"
               : "Disarmed");
    }

    private void refresh() {
        chopLbl.settext("Chop:      " + describe(chopArea));
        dropLbl.settext("Delivery:  " + describe(dropArea));
        if (needsLbl != null) {
            // Says where to go and set them, because the commonest way to meet
            // this line is a run that stopped for a drink it could not get.
            needsLbl.settext("Bot Needs:  water " + describe(Needs.water)
                             + ",  food " + describe(Needs.food));
        }
        if (progLbl != null) {
            TreeChopper b = bot;
            progLbl.settext((b == null || chopArea == null) ? "" : b.progressText());
        }
    }

    private String describe(Anchor a) {
        if (a == null) return "(not marked)";
        return a.size.x + "×" + a.size.y + " tiles"
            + (a.tiles(gui) == null ? " (elsewhere)" : " (here)");
    }

    private void start() {
        if (chopArea == null || dropArea == null) {
            status("Mark both areas first");
            return;
        }
        if (thread != null && thread.isAlive()) {
            status("Already running");
            return;
        }
        bot = new TreeChopper(gui, chopArea, dropArea);
        bot.statusSink = this::status;
        bot.useMap(job());
        thread = new Thread(bot, "TreeChopper");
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
     * Run one step off the UI thread.
     *
     * Every one of them blocks — on a walk, on a click being answered, on a hit
     * test coming back from the render loop — and blocking the UI thread would
     * freeze the client while waiting for the client to draw. Its own thread
     * each time, and a fresh bot if none is running, so a step can be taken with
     * nothing else going on.
     */
    private interface Step { void run(TreeChopper b) throws InterruptedException; }

    private void step(String label, Step what) {
        if (thread != null && thread.isAlive()) {
            status("Stop the run first");
            return;
        }
        if (bot == null) bot = new TreeChopper(gui, chopArea, dropArea);
        bot.statusSink = this::status;
        bot.useMap(job());
        final TreeChopper b = bot;
        Thread t = new Thread(() -> {
            try {
                what.run(b);
            } catch (InterruptedException e) {
                status("Step interrupted");
            } catch (Throwable e) {
                gui.error("Step '" + label + "': " + e);
                e.printStackTrace();
            }
        }, "TreeChopper-" + label);
        t.setDaemon(true);
        t.start();
    }

    private void status(String s) {
        if (statusLbl != null) statusLbl.settext(s);
    }

    // ── The bot's own file ───────────────────────────────────────────────────

    private void save() {
        try (PrintWriter w = new PrintWriter(Anchor.dataFile(STORE))) {
            if (chopArea != null) w.println("chop " + chopArea.store());
            if (dropArea != null) w.println("drop " + dropArea.store());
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
                if (line.startsWith("chop ")) chopArea = a;
                else if (line.startsWith("drop ")) dropArea = a;
            }
        } catch (Exception ignored) {
        }
    }

    public void close() {
        stop();
        undraw();
        reqdestroy();
    }

    public void destroy() {
        undraw();
        super.destroy();
    }

    public boolean show(boolean show) {
        if (!show) { stop(); undraw(); }
        return super.show(show);
    }
}
