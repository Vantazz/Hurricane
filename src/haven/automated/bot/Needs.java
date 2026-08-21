package haven.automated.bot;

import haven.GameUI;
import haven.automated.areas.MarkedArea;
import haven.automated.world.Anchor;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.PrintWriter;

/**
 * The ground every bot needs, regardless of what job it does.
 *
 * Water to drink and food to eat are not the tree chopper's business or the
 * grub stocker's business — they are the character's business, and every bot
 * that runs unattended for hours needs both. Marking them once per bot would
 * mean marking the same well four times and keeping four copies in step.
 *
 * These deliberately do NOT come from the area manager behind the framework's
 * test window. That window is a debugging interface: what it holds is whatever
 * was last being poked at, and a bot that reads its state inherits a debugging
 * session. Bots own their ground, and this is the ground they share.
 */
public class Needs {
    /** Where to drink, and where the food is kept. */
    public static Anchor water, food;

    /**
     * The same two, for mining.
     *
     * Mining happens levels down and hundreds of tiles along a tunnel, so the
     * well and larder the surface bots use are not somewhere a miner can
     * reasonably go for a drink -- the trip is longer than the work. These are
     * optional: unset, a miner falls back to the ordinary ground, so nothing
     * has to be marked twice for anyone who does not need it.
     */
    public static Anchor mineWater, mineFood;

    private static boolean loaded = false;

    public static synchronized void load(GameUI gui) {
        if (loaded) return;
        loaded = true;
        File f = file(gui);
        if (f == null || !f.exists()) return;
        try (BufferedReader in = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = in.readLine()) != null) {
                Anchor a = Anchor.parse(line.trim());
                if (a == null) continue;
                if ("water".equals(a.name)) water = a;
                else if ("food".equals(a.name)) food = a;
                else if ("mine water".equals(a.name)) mineWater = a;
                else if ("mine food".equals(a.name)) mineFood = a;
            }
        } catch (Exception e) {
            // A missing or malformed file is an unset mark, not a failure.
        }
    }

    public static synchronized void save(GameUI gui) {
        File f = file(gui);
        if (f == null) return;
        try (PrintWriter out = new PrintWriter(new FileWriter(f))) {
            if (water != null) out.println(water.store());
            if (food != null) out.println(food.store());
            if (mineWater != null) out.println(mineWater.store());
            if (mineFood != null) out.println(mineFood.store());
        } catch (Exception e) {
        }
    }

    private static File file(GameUI gui) {
        try {
            return haven.automated.areas.BotAreaManager.dataFile("botneeds.txt");
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The same ground as a {@link MarkedArea}, for the water and food code that
     * predates {@link Anchor} and speaks that type.
     *
     * They hold the same three things — a grid id, an offset into it and a size
     * — so this is a change of wrapper, not of meaning.
     */
    public static MarkedArea asArea(GameUI gui, Anchor a, MarkedArea.Type type) {
        if (a == null) return null;
        MarkedArea m = new MarkedArea(a.name, type, a.gridId, a.off, a.size);
        // Resolve it here, because nothing else will.
        //
        // A MarkedArea is inert until something works out where its grid is now
        // and fills in resolvedUl — normally the area manager, as it walks its
        // own list. One built outside that list never gets resolved, so every
        // question asked of it ("what tiles do you cover?") answers null and the
        // caller concludes the area is empty. Which is how a barrel that was
        // found by name, walked to, and stood next to was then reported as "no
        // barrels found in 'water'".
        m.resolvedUl = a.ul(gui);
        return m;
    }

    public static MarkedArea waterArea(GameUI gui) {
        return asArea(gui, water, MarkedArea.Type.WATER);
    }

    public static MarkedArea foodArea(GameUI gui) {
        return asArea(gui, food, MarkedArea.Type.FOOD);
    }

    /** Where a miner drinks: its own ground if marked, otherwise everyone else's. */
    public static MarkedArea mineWaterArea(GameUI gui) {
        return asArea(gui, (mineWater != null) ? mineWater : water, MarkedArea.Type.WATER);
    }

    /** Where a miner eats: its own ground if marked, otherwise everyone else's. */
    public static MarkedArea mineFoodArea(GameUI gui) {
        return asArea(gui, (mineFood != null) ? mineFood : food, MarkedArea.Type.FOOD);
    }

    /** For a debug panel: where these are, in a few words. */
    public static String census(GameUI gui) {
        return "water " + where(gui, water) + ", food " + where(gui, food);
    }

    private static String where(GameUI gui, Anchor a) {
        if (a == null) return "unmarked";
        haven.Area t = a.tiles(gui);
        if (t == null) return "elsewhere";
        return t.ul.x + "," + t.ul.y + " " + (t.br.x - t.ul.x) + "x" + (t.br.y - t.ul.y);
    }
}
