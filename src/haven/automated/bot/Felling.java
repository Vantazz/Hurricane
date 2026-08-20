package haven.automated.bot;

import haven.Coord2d;
import haven.GameUI;
import haven.Gob;
import haven.MCache;
import haven.Utils;

import java.util.ArrayList;
import java.util.List;

/**
 * Trees, logs and stumps — and the one rule that makes felling survivable.
 *
 * <h2>Do not move while a tree is falling</h2>
 *
 * A felled tree kills whoever is standing where it lands, and where it lands is
 * away from the chopper. The spot the character is already in is therefore the
 * one spot known to be safe, and it stays safe only for as long as they stay in
 * it. Every alternative is a way of dying: walking to the log that has just
 * dropped, edging towards the next tree, even letting the previous walk coast to
 * its destination. So between the chop and the timber appearing, nothing here
 * issues movement of any kind, and the walker is told to stop in case a click
 * was still in flight.
 *
 * Waiting on the timber rather than on a fixed delay, because the fall takes as
 * long as it takes. The short pause afterwards is for the rest of it — the logs
 * do not all arrive in the same instant.
 *
 * The one thing that cuts the wait short is something that hunts. That is not an
 * ordinary interruption and it is coming whether we stand still or not.
 *
 * <p><b>Note:</b> {@code TreeChopper} carries its own copy of this. It works, it
 * predates the framework, and it is deliberately left alone — see FRAMEWORK.md.
 * Anything written since goes through here.
 */
public class Felling {
    private Felling() {}

    /** Trees, logs and stumps all live under this prefix. */
    public static final String TREES = "gfx/terobjs/trees/";
    /** The felled trunk a murkwood leaves. Not a log, and not chopped again. */
    public static final String OLD_TRUNK = "gfx/terobjs/trees/oldtrunk";

    /** How long a felled tree may take to turn into timber. */
    public static final long FALL_MS = 20_000;
    /** How far a falling tree can throw its timber. */
    public static final double SPREAD_TILES = 12;
    /** For the stragglers, once the first log has landed. Not a wait for
     *  anything in particular — an idle cadence, which is the one place a fixed
     *  pause is honest. */
    private static final long SETTLE_MS = 1_500;

    public static boolean isTree(String rn) {
        return rn != null && rn.startsWith(TREES)
            && !rn.endsWith("log") && !rn.endsWith("stump") && !rn.equals(OLD_TRUNK);
    }

    public static boolean isLog(String rn) {
        return rn != null && rn.startsWith(TREES) && rn.endsWith("log");
    }

    public static boolean isStump(String rn) {
        return rn != null && rn.startsWith(TREES) && rn.endsWith("stump");
    }

    /** Every log currently in sight. */
    public static List<Gob> logs(GameUI gui) {
        List<Gob> out = new ArrayList<>();
        for (Gob g : Utils.getAllGobs(gui)) {
            if (isLog(Gobs.name(g))) out.add(g);
        }
        return out;
    }

    /** The logs a tree that stood at {@code where} could have thrown. */
    public static List<Gob> logsFrom(GameUI gui, Coord2d where) {
        List<Gob> out = new ArrayList<>();
        if (where == null) return logs(gui);
        for (Gob g : logs(gui)) {
            if (g.rc == null) continue;
            if (g.rc.dist(where) <= SPREAD_TILES * MCache.tilesz.x) out.add(g);
        }
        return out;
    }

    /**
     * Stand absolutely still until the tree has finished coming down.
     *
     * @param where the tree stood here, so only its own timber is counted.
     * @return how many logs are lying near that spot afterwards.
     */
    public static int awaitTimber(Bot bot, Coord2d where) throws InterruptedException {
        return awaitTimber(bot, where, FALL_MS);
    }

    public static int awaitTimber(Bot bot, Coord2d where, long timeoutMs)
            throws InterruptedException {
        GameUI gui = bot.gui;
        bot.stopMoving();
        int seen = logsFrom(gui, where).size();
        long by = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < by) {
            bot.check();
            Safety safe = bot.safety();
            if (safe != null && safe.threatened()) break;
            if (logsFrom(gui, where).size() > seen) break;
            Thread.sleep(200);
        }
        Thread.sleep(SETTLE_MS);
        return logsFrom(gui, where).size();
    }
}
