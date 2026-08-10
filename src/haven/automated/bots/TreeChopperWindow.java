package haven.automated.bots;

import haven.Button;
import haven.Coord;
import haven.GOut;
import haven.GameUI;
import haven.Label;
import haven.OldListBox;
import haven.TextEntry;
import haven.UI;
import haven.Widget;
import haven.Window;
import haven.automated.areas.BotAreaManager;
import haven.automated.areas.MarkedArea;

import java.awt.Color;
import java.util.Objects;

/**
 * Control panel for {@link TreeChopper}.
 *
 * The job is defined entirely by picking two marked areas, which is the point of
 * the framework: nothing here knows a coordinate. Toggle with :chopper
 */
public class TreeChopperWindow extends Window {
    private final GameUI gui;
    private final BotAreaManager mgr;
    private final AreaList list;
    private final Label chopLbl, dropLbl, statusLbl;
    private final TextEntry optionEntry;
    private final Button startBtn;

    private MarkedArea chopArea, dropArea;
    private TreeChopper bot;
    private Thread thread;

    public TreeChopperWindow(GameUI gui, BotAreaManager mgr) {
        super(Coord.z, "Tree Chopper", true);
        this.gui = gui;
        this.mgr = mgr;

        int y = 0;
        add(new Label("Pick an area below, then assign it a role:"), new Coord(0, y));
        y += UI.scale(16);

        int listW = UI.scale(300);
        list = add(new AreaList(listW, 8), new Coord(0, y));

        int rx = listW + UI.scale(10);
        int ry = y;
        add(new Button(UI.scale(150), "Set as CHOP area", () -> {
            if (list.sel == null) { status("Select an area first"); return; }
            chopArea = list.sel;
            refresh();
            status("Chop area: " + chopArea.name);
        }), new Coord(rx, ry));
        ry += UI.scale(26);
        add(new Button(UI.scale(150), "Set as DROP-OFF", () -> {
            if (list.sel == null) { status("Select an area first"); return; }
            dropArea = list.sel;
            refresh();
            status("Drop-off: " + dropArea.name);
        }), new Coord(rx, ry));
        ry += UI.scale(32);
        startBtn = add(new Button(UI.scale(150), "Start", this::toggle), new Coord(rx, ry));

        y += list.sz.y + UI.scale(8);
        chopLbl = add(new Label(" "), new Coord(0, y));
        y += UI.scale(16);
        dropLbl = add(new Label(" "), new Coord(0, y));
        y += UI.scale(20);

        add(new Label("Chop menu option:"), new Coord(0, y));
        // Exposed because a wrong name makes the flower menu close silently
        // rather than fail loudly — far easier to retype than to rebuild.
        optionEntry = add(new TextEntry(UI.scale(120), "Chop"), new Coord(UI.scale(110), y - UI.scale(2)));
        y += UI.scale(24);

        statusLbl = add(new Label("Idle."), new Coord(0, y));
        refresh();
        pack();
    }

    private void status(String s) {
        statusLbl.settext(s);
    }

    private void refresh() {
        chopLbl.settext("Chop area:  " + (chopArea == null ? "(none)" : chopArea.displayName()));
        dropLbl.settext("Drop-off:   " + (dropArea == null ? "(none)" : dropArea.displayName()));
    }

    private void toggle() {
        if (running()) {
            stop();
            return;
        }
        if (chopArea == null || dropArea == null) {
            status("Set both a chop area and a drop-off first");
            return;
        }
        if (chopArea == dropArea) {
            status("Chop area and drop-off must be different");
            return;
        }
        bot = new TreeChopper(gui, chopArea, dropArea);
        bot.statusSink = this::status;
        String opt = optionEntry.text().trim();
        if (!opt.isEmpty()) bot.chopOption = opt;
        thread = new Thread(bot, "TreeChopper");
        thread.start();
        // tick() flips the caption once the thread is actually alive.
    }

    private boolean running() {
        return thread != null && thread.isAlive();
    }

    private void stop() {
        if (bot != null) bot.halt();
        if (thread != null) thread.interrupt();
        status("Stopping...");
    }

    /** Mirrors the button's caption; Button doesn't expose its own text. */
    private boolean showingStop = false;

    @Override
    public void tick(double dt) {
        super.tick(dt);
        boolean run = running();
        if (run != showingStop) {
            showingStop = run;
            startBtn.change(run ? "Stop" : "Start");
        }
    }

    private class AreaList extends OldListBox<MarkedArea> {
        AreaList(int w, int rows) {
            super(w, rows, UI.scale(20));
        }

        protected MarkedArea listitem(int i) {
            return mgr.getAreas().get(i);
        }

        protected int listitems() {
            return mgr.getAreas().size();
        }

        protected void drawitem(GOut g, MarkedArea a, int i) {
            Color c = a.type.color;
            g.chcolor(c.getRed(), c.getGreen(), c.getBlue(), 255);
            g.frect(new Coord(UI.scale(2), UI.scale(4)), UI.scale(new Coord(12, 12)));
            g.chcolor();
            String role = (a == chopArea) ? "  [CHOP]" : (a == dropArea) ? "  [DROP]" : "";
            g.text(a.tag() + " " + a.name + "  (" + a.type.label + ")" + role,
                   new Coord(UI.scale(18), UI.scale(2)));
        }

        public void change(MarkedArea item) {
            sel = item;
        }
    }

    @Override
    public void wdgmsg(Widget sender, String msg, Object... args) {
        if (sender == this && Objects.equals(msg, "close")) {
            hide();
        } else {
            super.wdgmsg(sender, msg, args);
        }
    }
}
