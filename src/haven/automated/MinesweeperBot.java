package haven.automated;

import haven.*;
import haven.automated.bot.Mining;
import haven.automated.bots.Miner;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static haven.MCache.tilesz;

/**
 * The window for the mining bot.
 *
 * The job itself is {@link Miner} and the cave-in safety model is
 * {@link Mining}; this is only the panel that sets a goal, starts it, and
 * shows what it can see. It used to be all three at once — a private copy of
 * the safety model, its own walker, and the UI — which is how the safety model
 * came to be tuned by whatever made the walking work that day.
 *
 * The tile overlay drawn by {@code MapView.minesweeperBotDraw} reads
 * {@link #tileStates}, which is the live map out of the running bot.
 */
public class MinesweeperBot extends Window implements Runnable {

    /** Set by "Click on Map"; cleared by MapView/MiniMap after the pick. */
    public static volatile boolean awaitingGoalPick = false;
    /** Set by "Mark clear tiles"; each world click marks one known-clear wall. */
    public static volatile boolean awaitingClearMark = false;

    /** Kept for the overlay: the same numbers Mining uses. */
    public static final int SAFE_WALL = Mining.SAFE;
    public static final int MINE_WALL = Mining.MINE;
    public static final int CONSTRAINED = 4;   // no longer produced; the overlay still knows it

    private final GameUI gui;
    private volatile boolean stop = false;
    public volatile boolean active = false;

    /** Whatever the running bot knows, or an empty map when it is not running. */
    public volatile Map<Coord, Integer> tileStates = new ConcurrentHashMap<>();

    private volatile Miner miner = null;
    private volatile Thread minerThread = null;

    private Coord goalTile = null;
    private Label statusLabel, goalLabel, seenLabel, seedLabel;
    private Button startBtn, pickBtn, markBtn;

    /**
     * Walls the operator has vouched for, kept here rather than in the bot so
     * that marking can be done before the first start and survives a stop.
     */
    public final haven.automated.bot.CaveMemory seeds = haven.automated.bot.CaveMemory.get();
    private TextEntry goalXEntry, goalYEntry;

    private haven.widgets.Lay lay;

    public MinesweeperBot(GameUI gui) {
        // Draggable, like the map. Everything below is laid out by content
        // rather than at counted-out coordinates, so widening it is meaningful.
        super(UI.scale(430, 260), "Minesweeper Miner", false,
              new Window.DefaultDeco().dragsize(true));
        this.gui = gui;

        goalXEntry = new TextEntry(UI.scale(70), "") {
            public void activate(String v) { parseGoal(); }
        };
        goalYEntry = new TextEntry(UI.scale(70), "") {
            public void activate(String v) { parseGoal(); }
        };
        pickBtn = new Button(UI.scale(150), "Click on Map") {
            public void click() {
                awaitingClearMark = false;
                awaitingGoalPick = !awaitingGoalPick;
                change(awaitingGoalPick ? "Waiting... (ESC)" : "Click on Map");
            }
        };
        Button hereBtn = new Button(UI.scale(150), "Set Goal Here") {
            public void click() {
                awaitingGoalPick = false;
                if (pickBtn != null) pickBtn.change("Click on Map");
                Gob player = gui.map.player();
                if (player != null) fillGoalFields(player.rc.floor(tilesz));
            }
        };
        markBtn = new Button(UI.scale(150), "Mark clear tiles") {
            public void click() {
                awaitingGoalPick = false;
                if (pickBtn != null) pickBtn.change("Click on Map");
                awaitingClearMark = !awaitingClearMark;
                change(awaitingClearMark ? "Marking... (click again)" : "Mark clear tiles");
            }
        };
        markBtn.tooltip = RichText.render(
            "Click walls you know are clear. The bot opens one of these first and works " +
            "outward from what the dust then tells it." +
            "\n" +
            "\n$col[185,185,185]{It will never dig a wall it has not proven clear, so with nothing " +
            "marked and no mine support in range it has no safe first move and will say so " +
            "rather than gamble.}", UI.scale(320));
        Button forgetMarks = new Button(UI.scale(150), "Forget marks") {
            public void click() {
                seeds.clear(haven.automated.bot.CaveMemory.MARK);
                Miner m = miner;
                if (m != null) m.cave.seeds.clear();
                setStatus("Forgot every mark.");
            }
        };
        Button forgetLearned = new Button(UI.scale(150), "Forget learned") {
            public void click() {
                seeds.clearLearned();
                Miner m = miner;
                if (m != null) m.cave.forget();
                setStatus("Forgot every zero, bomb and dust reading. Marks kept.");
            }
        };
        startBtn = new Button(UI.scale(150), "Start") {
            public void click() {
                parseGoal();
                if (goalTile == null) { setStatus("Set a valid goal first!"); return; }
                if (active) { stopMiner(); return; }
                startMiner();
            }
        };
        goalLabel = new Label("Goal: not set");
        seedLabel = new Label("Marked clear: 0");
        statusLabel = new Label("Status: idle");
        seenLabel = new Label("");

        lay = new haven.widgets.Lay(this);
        lay.row(new Label("Goal tile   X:"), goalXEntry, new Label("Y:"), goalYEntry);
        lay.even(hereBtn, pickBtn);
        lay.space();
        lay.even(markBtn, forgetMarks);
        lay.even(forgetLearned, startBtn);
        lay.space();
        lay.wide(goalLabel);
        lay.wide(seedLabel);
        lay.wide(statusLabel);
        lay.wide(seenLabel);
        resize(lay.pack().max(UI.scale(430, 0)));
    }

    /**
     * Re-lay everything for the new width.
     *
     * The whole reason the layout keeps its rows rather than placing them once:
     * without this there is nothing to recompute and the window cannot usefully
     * be dragged at all.
     */
    @Override
    public void resize(Coord sz) {
        if (lay == null) { super.resize(sz); return; }
        Coord want = sz.max(new Coord(lay.minWidth(), UI.scale(120)));
        int h = lay.reflow(want.x - (2 * lay.pad));
        super.resize(new Coord(want.x, Math.max(want.y, h)));
    }

    // ── running the job ───────────────────────────────────────────────────────

    private void startMiner() {
        Miner m = new Miner(gui, goalTile);
        m.statusSink = this::setStatus;
        miner = m;
        tileStates = m.cave.state;
        active = true;
        startBtn.change("Stop");
        Thread t = new Thread(m, "Miner");
        t.setDaemon(true);
        minerThread = t;
        t.start();
    }

    private void stopMiner() {
        Miner m = miner;
        if (m != null) m.halt();
        Thread t = minerThread;
        if (t != null) t.interrupt();
        miner = null;
        minerThread = null;
        active = false;
        if (startBtn != null) startBtn.change("Start");
    }

    /** Watches the worker so the button goes back to "Start" when it finishes on its own. */
    @Override
    public void run() {
        try {
            while (!stop) {
                Thread t = minerThread;
                if (active && (t == null || !t.isAlive())) {
                    active = false;
                    miner = null;
                    minerThread = null;
                    if (startBtn != null) startBtn.change("Start");
                }
                Thread.sleep(200);
            }
        } catch (InterruptedException ignored) {}
    }

    @Override
    public void tick(double dt) {
        super.tick(dt);
        if (seedLabel != null) seedLabel.settext("Marked clear: " + seeds.count(haven.automated.bot.CaveMemory.MARK));
        if (markBtn != null && !awaitingClearMark)
            markBtn.change("Mark clear tiles");
        Miner m = miner;
        if (m != null && seenLabel != null) {
            Map<Coord, Integer> st = m.cave.state;
            long safe = st.values().stream().filter(v -> v == Mining.SAFE).count();
            long mines = st.values().stream().filter(v -> v == Mining.MINE).count();
            seenLabel.settext(safe + " safe, " + mines + " dangerous, "
                + m.cave.dust.size() + " dust readings ("
                + seeds.count(haven.automated.bot.CaveMemory.DUST) + " on disc), "
                + m.cave.scanned + " tiles read");
        }
    }

    public void stop() {
        stop = true;
        stopMiner();
        awaitingGoalPick = false;
        awaitingClearMark = false;
        if (gui.minesweeperBotThread != null) {
            gui.minesweeperBotThread.interrupt();
            gui.minesweeperBotThread = null;
        }
        gui.minesweeperBot = null;
    }

    void setStatus(String text) {
        if (statusLabel != null) statusLabel.settext("Status: " + text);
    }

    // ── goal picking ──────────────────────────────────────────────────────────

    /** A world click while marking: vouch for that wall tile. */
    public void receiveClearMark(Coord2d worldCoord) {
        Coord tc = worldCoord.floor(tilesz);
        if (seeds.has(gui, haven.automated.bot.CaveMemory.MARK, tc)) {     // clicking a marked tile takes the mark back
            seeds.forget(gui, haven.automated.bot.CaveMemory.MARK, tc); seeds.flush();
            Miner m = miner;
            if (m != null) m.cave.unseed(tc);
            setStatus("Unmarked " + tc.x + "," + tc.y);
            return;
        }
        if (!seeds.put(gui, haven.automated.bot.CaveMemory.MARK, tc)) {
            setStatus("That grid is not loaded -- cannot mark there.");
            return;
        }
        Miner m = miner;
        if (m != null) m.cave.seed(tc);
        setStatus("Marked " + tc.x + "," + tc.y + " clear (" + seeds.count(haven.automated.bot.CaveMemory.MARK) + " total, saved)");
    }

    public void receiveGoalCoord(Coord2d worldCoord) {
        awaitingGoalPick = false;
        if (pickBtn != null) pickBtn.change("Click on Map");
        fillGoalFields(worldCoord.floor(tilesz));
    }

    /** loc.tc from the minimap is already an absolute world tile. */
    public void receiveGoalTile(Coord tile) {
        awaitingGoalPick = false;
        if (pickBtn != null) pickBtn.change("Click on Map");
        fillGoalFields(tile);
    }

    private void fillGoalFields(Coord tile) {
        goalXEntry.settext(String.valueOf(tile.x));
        goalYEntry.settext(String.valueOf(tile.y));
        parseGoal();
    }

    private void parseGoal() {
        try {
            int x = Integer.parseInt(goalXEntry.buf.line().trim());
            int y = Integer.parseInt(goalYEntry.buf.line().trim());
            goalTile = new Coord(x, y);
            goalLabel.settext("Goal: " + x + ", " + y);
            Miner m = miner;
            if (m != null) m.goal(goalTile);
        } catch (NumberFormatException e) {
            goalTile = null;
            goalLabel.settext("Goal: invalid");
        }
    }

    // ── widget lifecycle ──────────────────────────────────────────────────────

    @Override
    public void wdgmsg(Widget sender, String msg, Object... args) {
        if (sender == this && Objects.equals(msg, "close")) {
            stop(); reqdestroy();
        } else {
            super.wdgmsg(sender, msg, args);
        }
    }

    @Override
    public void reqdestroy() {
        awaitingGoalPick = false;
        awaitingClearMark = false;
        Utils.setprefc("wndc-minesweeperBotWindow", this.c);
        super.reqdestroy();
    }
}
