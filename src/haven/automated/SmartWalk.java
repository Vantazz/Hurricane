package haven.automated;

import haven.Coord2d;
import haven.GameUI;
import haven.Utils;

import java.awt.Color;

/**
 * Smart Walk: uses {@link BotWalker}'s long-distance meta-pathfinding for
 * ordinary player movement.
 *
 * A normal left-click on the ground only walks as far as the local
 * ctrl+shift+click A* grid reaches (~40 tiles) and gives up on anything that
 * needs to round a lake or a cliff line. With Smart Walk enabled, that same
 * click instead sets a single invisible destination and BotWalker chains local
 * pf legs toward it, so clicking far across the map (or on the minimap) walks
 * the whole way.
 *
 * Deliberately NOT part of the bot-areas framework: the destination is a plain
 * in-memory coordinate, never a MarkedArea — nothing is drawn, listed, or saved
 * to disk. Only one destination exists at a time; clicking elsewhere replaces
 * it and the walk immediately retargets.
 *
 * Escape behaviour is disabled ({@link BotWalker#allowEscape} = false): routes
 * are planned around dangerous animals and keep their distance, but the player
 * is never kited, run through a cave, or hearthed home by surprise.
 */
public class SmartWalk {
    private static final String PREF = "smartWalkEnabled";

    /** Guards destination + thread together so a rapid click burst can't
     *  interleave a stop with a start and leave two walkers running. */
    private static final Object lock = new Object();
    private static Thread thread = null;
    private static Coord2d dest = null;
    /** Incremented on every new destination; a walker whose id is stale exits
     *  quietly instead of reporting a result for a click already superseded. */
    private static int generation = 0;

    private SmartWalk() {}

    public static boolean enabled() {
        return Utils.getprefb(PREF, false);
    }

    public static void setEnabled(boolean val) {
        Utils.setprefb(PREF, val);
        if (!val) stop();
    }

    /** Current destination, or null when idle (used by the toggle's tooltip). */
    public static Coord2d destination() {
        synchronized (lock) { return dest; }
    }

    /**
     * Walk to a world coordinate, replacing any destination already set. Returns
     * immediately; the walk runs on its own thread.
     */
    public static void go(GameUI gui, Coord2d wc) {
        if (gui == null || wc == null) return;
        final int myGen;
        synchronized (lock) {
            // Replace the previous destination: interrupt the old walker and
            // let it die on its own time — we never join, so a click is never
            // blocked behind a walker that's mid-sleep.
            if (thread != null && thread.isAlive())
                thread.interrupt();
            dest = wc;
            myGen = ++generation;
            thread = new Thread(() -> run(gui, wc, myGen), "SmartWalk");
            thread.setDaemon(true);
            thread.start();
        }
    }

    /** Cancel the current walk, if any. */
    public static void stop() {
        synchronized (lock) {
            if (thread != null && thread.isAlive())
                thread.interrupt();
            thread = null;
            dest = null;
            generation++;
        }
    }

    private static void run(GameUI gui, Coord2d wc, int myGen) {
        BotWalker walker = new BotWalker(gui);
        // Route around animals, but never take over the player's character:
        // no kiting, no cave escapes, no hearth-home.
        walker.allowEscape = false;
        try {
            // Plain coordinate, not a MarkedArea: nothing to re-anchor, and with
            // allowEscape=false no portal transit can occur, so walkTo never
            // returns REROUTED here.
            BotWalker.Result r = walker.walkTo(wc);
            if (!current(myGen)) return; // superseded by a newer click
            switch (r) {
                case ARRIVED:
                    break; // silent: arriving where you clicked needs no message
                case BLOCKED:
                    break; // walker already explained why it stopped
                case STUCK:
                    gui.msg("Smart Walk: couldn't find a way there", Color.YELLOW);
                    break;
                case NO_PLAYER:
                    break; // logging out / dead — nothing useful to say
                default:
                    gui.msg("Smart Walk: " + r, Color.YELLOW);
                    break;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // superseded or toggled off
        } catch (Exception e) {
            if (current(myGen))
                gui.error("Smart Walk failed: " + e);
        } finally {
            synchronized (lock) {
                if (myGen == generation) {
                    thread = null;
                    dest = null;
                }
            }
        }
    }

    private static boolean current(int myGen) {
        synchronized (lock) { return myGen == generation; }
    }
}
