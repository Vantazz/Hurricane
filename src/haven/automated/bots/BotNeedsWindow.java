package haven.automated.bots;

import haven.Button;
import haven.Coord;
import haven.GameUI;
import haven.Label;
import haven.MapView;
import haven.UI;
import haven.Window;
import haven.automated.bot.Needs;
import haven.automated.helpers.AreaSelectCallback;
import haven.automated.world.Anchor;

import java.awt.Color;

/**
 * The ground every bot needs, marked once.
 *
 * Water to drink and food to eat belong to the character, not to any one job —
 * every bot that runs unattended for hours needs both, and marking the same
 * well separately for each of them means keeping several copies in step and
 * getting it wrong.
 *
 * Deliberately its own window and its own file rather than the framework's area
 * list. That list is a debugging interface for the movement code: it holds
 * whatever was last being poked at and is free to be emptied between runs, so a
 * bot that reads it inherits a debugging session.
 */
public class BotNeedsWindow extends Window {
    private final GameUI gui;
    private final Label waterLbl, foodLbl, mineWaterLbl, mineFoodLbl, statusLbl;

    public BotNeedsWindow(GameUI gui) {
        super(UI.scale(new Coord(380, 210)), "Bot Needs");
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
        Needs.load(gui);

        int y = 0;
        add(new Label("Ground that every bot uses, marked once here:"), new Coord(0, y));
        y += UI.scale(20);

        waterLbl = add(new Label(""), new Coord(0, y));
        y += UI.scale(16);
        foodLbl = add(new Label(""), new Coord(0, y));
        y += UI.scale(16);
        mineWaterLbl = add(new Label(""), new Coord(0, y));
        y += UI.scale(16);
        mineFoodLbl = add(new Label(""), new Coord(0, y));
        y += UI.scale(22);

        add(new Button(UI.scale(170), "Mark water",
                       () -> mark("water", a -> { Needs.water = a; done(); })),
            new Coord(0, y));
        add(new Button(UI.scale(170), "Mark food",
                       () -> mark("food", a -> { Needs.food = a; done(); })),
            new Coord(UI.scale(180), y));
        y += UI.scale(28);

        add(new Button(UI.scale(170), "Clear water",
                       () -> { Needs.water = null; done(); }), new Coord(0, y));
        add(new Button(UI.scale(170), "Clear food",
                       () -> { Needs.food = null; done(); }),
            new Coord(UI.scale(180), y));
        y += UI.scale(30);

        add(new Label("Mining is levels down and a long tunnel away. Mark its own:"),
            new Coord(0, y));
        y += UI.scale(20);
        add(new Button(UI.scale(170), "Mark mine water",
                       () -> mark("mine water", a -> { Needs.mineWater = a; done(); })),
            new Coord(0, y));
        add(new Button(UI.scale(170), "Mark mine food",
                       () -> mark("mine food", a -> { Needs.mineFood = a; done(); })),
            new Coord(UI.scale(180), y));
        y += UI.scale(28);
        add(new Button(UI.scale(170), "Clear mine water",
                       () -> { Needs.mineWater = null; done(); }), new Coord(0, y));
        add(new Button(UI.scale(170), "Clear mine food",
                       () -> { Needs.mineFood = null; done(); }),
            new Coord(UI.scale(180), y));
        y += UI.scale(24);
        add(new Label("Left unmarked, the miner uses the ordinary water and food above."),
            new Coord(0, y));
        y += UI.scale(30);

        add(new Label("Water is where bots drink and refill containers."),
            new Coord(0, y));
        y += UI.scale(16);
        add(new Label("Food is where they fetch something to eat — any container."),
            new Coord(0, y));
        y += UI.scale(20);

        add(new Button(UI.scale(170), "Test refill",
                       () -> test("refill water", Runner::refillWater)),
            new Coord(0, y));
        // The hunger path the bots actually take, not a name-matched one.
        //
        // This used to fetch "Grub-Grub" specifically, which tested a route
        // nothing takes when it is hungry and reported failure for everyone
        // whose larder holds anything else. ensureEnergy identifies food by the
        // item's own FoodInfo and opens any container the framework knows, so
        // pressing this is a real check of the marked larder — crates, chests,
        // caskets and all.
        add(new Button(UI.scale(170), "Test eat",
                       () -> test("fetch food", Runner::eatTest)),
            new Coord(UI.scale(180), y));
        y += UI.scale(28);

        statusLbl = add(new Label(""), new Coord(0, y));
        refresh();
    }

    private void done() {
        Needs.save(gui);
        refresh();
    }

    private void refresh() {
        waterLbl.settext("water: " + where(Needs.water));
        foodLbl.settext("food:  " + where(Needs.food));
        mineWaterLbl.settext("mine water: " + where(Needs.mineWater)
            + ((Needs.mineWater == null) ? " (using the one above)" : ""));
        mineFoodLbl.settext("mine food:  " + where(Needs.mineFood)
            + ((Needs.mineFood == null) ? " (using the one above)" : ""));
    }

    /** Where a mark is, and whether it resolves on the level we are on. */
    private String where(Anchor a) {
        if (a == null) return "not marked";
        haven.Area t = a.tiles(gui);
        if (t == null) return "marked, but not on this level";
        return String.format("%d,%d  %d×%d tiles", t.ul.x, t.ul.y,
                             t.br.x - t.ul.x, t.br.y - t.ul.y);
    }

    private interface Step { void run(Runner b) throws InterruptedException; }

    private Thread thread;

    /**
     * Run one errand on its own, wherever the character is standing.
     *
     * A facility every bot depends on needs to be testable without starting a
     * bot — otherwise the only way to exercise it is to wait for a character to
     * get thirsty in the middle of a job.
     */
    private void test(String what, Step step) {
        if (thread != null && thread.isAlive()) { status("Already running " + what); return; }
        status("Testing " + what + "...");
        thread = new Thread(() -> {
            Runner r = new Runner(gui);
            r.statusSink = this::status;
            try {
                r.begin();
                step.run(r);
                status(what + ": done.");
            } catch (InterruptedException e) {
                status(what + ": stopped.");
            } catch (Throwable t) {
                status(what + ": " + t);
                t.printStackTrace();
            }
        }, "BotNeeds-" + what);
        thread.start();
    }

    /** A bare Bot, so the shared errands can be run without a job attached. */
    private static class Runner extends haven.automated.bot.Bot {
        Runner(GameUI gui) { super(gui, "Bot Needs"); }
        public void run() { }
        void begin() { rig(); }

        /**
         * Go and eat, exactly as a working bot does when its energy drops.
         *
         * Through Upkeep rather than through a named item, because that is the
         * path every long-running job takes and therefore the only one worth
         * testing. rig() has already pointed it at the shared Food mark.
         */
        void eatTest() throws InterruptedException {
            upkeep.foodArea = Needs.foodArea(gui);
            upkeep.ensureEnergy(0.99);
        }
    }

    private void status(String s) {
        if (statusLbl != null) statusLbl.settext(s);
    }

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
                gui.msg("Bot Needs: " + what + " marked (" + a.size.x + "×"
                        + a.size.y + " tiles)", Color.WHITE);
                status(what + " marked.");
            }
        });
        mv.areaSelect = true;
        status("Drag a rectangle on the ground for the " + what);
    }

    public void wdgmsg(haven.Widget sender, String msg, Object... args) {
        if (sender == this && msg.equals("close")) { hide(); return; }
        super.wdgmsg(sender, msg, args);
    }
}
