package haven.automated.bot;

import haven.GameUI;
import haven.Gob;
import haven.ISBox;
import haven.Inventory;
import haven.WItem;
import haven.Window;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Things that hold other things: chests, cupboards, stockpiles.
 *
 * <h2>How full something is cannot be seen from outside it</h2>
 *
 * The server sends a container's contents only once it is opened, and the
 * object's state byte says nothing useful about them — a shelf of cupboards
 * came back 14 and 6 with no relation to what was in them. So free space is a
 * question about open windows, never about gobs.
 *
 * <h2>A stockpile's count lives in its window, and used to go stale</h2>
 *
 * Piles are opened into an {@link ISBox}, whose label is the count. That widget
 * had a bug: {@code uimsg("chnum")} — which arrives every time the pile changes
 * — updated the drawn label but not the fields behind it, so anything reading
 * them saw the count the pile had when it was first opened. Fixed at source; the
 * accessors here are live.
 *
 * <h2>Clicking an open pile closes it</h2>
 *
 * Which turns a second take into a dead end: the first opened the window, the
 * retry clicked the same pile, the window shut, and there was nothing left to
 * take from. Windows opened here are remembered and reused while they remain on
 * screen.
 */
public class Containers {

    // ── What counts as somewhere to put things ───────────────────────────────

    /**
     * Containers that are a general place to keep items.
     *
     * Read from {@link haven.Config#containersResPaths} rather than written out
     * again here. That list is maintained as the game adds containers — it is
     * what the client's own fullness highlighting is driven from — and a second
     * copy in the framework is a copy that goes stale silently, which for a
     * deposit round means a bot standing in a room full of crates reporting no
     * cupboards. One fact, one reading; see FRAMEWORK.md trap 24.
     *
     * Mutable, so a job with a reason to be fussier can narrow it. Live: the
     * next question asked uses whatever is in it.
     */
    public static final Set<String> STORES =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * In {@code containersResPaths}, but not somewhere to put a grub.
     *
     * The client's list answers "is this a container", which is a wider question
     * than "can I keep things in it". A barrel holds one commodity and is what
     * the water errand fills; offering it to a deposit round means a bot patiently
     * trying to stuff cooked food into the drinking water. The map containers are
     * dungeon loot, not storage, and are not ours to fill.
     *
     * Stated as exceptions rather than by hand-picking the inclusions, so a
     * container added to the client tomorrow is available to bots without anyone
     * remembering to come back here.
     */
    public static final Set<String> NOT_STORES =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    static {
        // A barrel holds one commodity and is what the water errand fills, so
        // offering it to a deposit round is a bot trying to stuff cooked food
        // into the drinking water. That is a reason.
        NOT_STORES.add("gfx/terobjs/barrel");
        // A stone kist and a jotun clam were excluded too, on the reasoning
        // that gfx/terobjs/map/* meant dungeon loot rather than storage. That
        // was a guess about the game dressed up as a rule about the code, and
        // it was wrong: a stone kist is somewhere people keep things, and
        // excluding it meant a bot standing in a room full of them reporting
        // no containers.
        //
        // The path prefix says nothing about what an object is FOR. Only the
        // barrel earns its place here, and it earns it on what it does rather
        // than on where it is filed.
        for (String res : haven.Config.containersResPaths) {
            if (res != null && !NOT_STORES.contains(res)) STORES.add(res);
        }
    }

    /** Is this resource somewhere a bot may keep things? */
    public static boolean isStore(String resName) {
        return resName != null && STORES.contains(resName);
    }

    public static boolean isStore(Gob g) { return isStore(Gobs.name(g)); }

    /**
     * Every store standing on the mark. <b>Exact</b> — this is a permission
     * question.
     *
     * A container a tile outside the rectangle is a container that was not
     * marked, and opening it is the bot deciding for itself whose stores it may
     * help itself to. That also fails in the direction nobody notices: the
     * neighbour's chest is quietly emptied and the first anyone knows is that
     * something has gone. Use {@link #storesNear} only for deciding what to walk
     * towards, never for deciding what to open.
     */
    public static List<Gob> storesIn(GameUI gui, haven.automated.world.Anchor a) {
        return filter(Gobs.within(gui, a, "", 0));
    }

    /** The same, forgiving, for finding something to approach. */
    public static List<Gob> storesNear(GameUI gui, haven.automated.world.Anchor a) {
        return filter(Gobs.within(gui, a, "", Gobs.FIND_MARGIN));
    }

    private static List<Gob> filter(List<Gob> in) {
        List<Gob> out = new ArrayList<>();
        for (Gob g : in) if (isStore(g)) out.add(g);
        return out;
    }

    /** For a panel or a failure message: "3 cupboards, 2 crates". */
    public static String describe(List<Gob> stores) {
        Map<String, Integer> byKind = new java.util.LinkedHashMap<>();
        for (Gob g : stores) {
            String n = Gobs.shortName(Gobs.name(g));
            byKind.merge(n, 1, Integer::sum);
        }
        if (byKind.isEmpty()) return "none";
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Integer> e : byKind.entrySet()) {
            if (b.length() > 0) b.append(", ");
            b.append(e.getValue()).append(' ').append(e.getKey());
            if (e.getValue() > 1) b.append('s');
        }
        return b.toString();
    }

    private final GameUI gui;
    private final Wait wait;
    private final Inv inv;

    /** Stockpile windows this bot opened, so they are not clicked shut again. */
    private final Map<String, ISBox> opened = new HashMap<>();

    public Containers(GameUI gui, Wait wait, Inv inv) {
        this.gui = gui; this.wait = wait; this.inv = inv;
    }

    // ── Open windows ─────────────────────────────────────────────────────────

    /** Every open inventory that belongs to a window whose title starts with
     *  this — "Cupboard", "Chest", "Basket". */
    public List<Inventory> openWith(String captionPrefix) {
        List<Inventory> out = new ArrayList<>();
        try {
            for (Inventory i : gui.ui.root.children(Inventory.class)) {
                if (i == gui.maininv) continue;
                Window w = i.getparent(Window.class);
                if (w == null || w.cap == null) continue;
                if (captionPrefix == null || w.cap.startsWith(captionPrefix)) out.add(i);
            }
        } catch (RuntimeException e) {
        }
        return out;
    }

    public int openCount(String captionPrefix) { return openWith(captionPrefix).size(); }

    /**
     * Open container windows, without caring what they are called.
     *
     * The counterpart to {@link #openWith}, and the one to reach for once a job
     * accepts more than one kind of container. A caption prefix is a fine test
     * while "the cupboard" is the only thing being opened and becomes a trap the
     * moment it is not: a bot that waits for a window whose title starts with
     * "Cupboard" opens a crate perfectly successfully and then reports that the
     * crate did not open, because it is watching for the wrong word.
     *
     * Ownership is the real question and it is readable — {@link Inv#foreign}
     * separates a container in the world from the creel on our own belt, which
     * is a distinction no caption can make.
     */
    public List<Inventory> openStores() { return inv.foreign(); }

    public int openStoreCount() { return openStores().size(); }

    /** Free slots across every open container in the world. */
    public int storeSpace() {
        int n = 0;
        for (Inventory i : openStores()) {
            try { n += i.getFreeSpace(); } catch (RuntimeException e) {}
        }
        return n;
    }

    /** Free slots across every open container of a kind. */
    public int freeIn(String captionPrefix) {
        int n = 0;
        for (Inventory i : openWith(captionPrefix)) {
            try { n += i.getFreeSpace(); } catch (RuntimeException e) {}
        }
        return n;
    }

    /** Total slots across every open container of a kind. */
    public int slotsIn(String captionPrefix) {
        int n = 0;
        for (Inventory i : openWith(captionPrefix)) {
            try { n += i.isz.x * i.isz.y; } catch (RuntimeException e) {}
        }
        return n;
    }

    /**
     * Open a container and wait for its window, not for a length of time.
     *
     * @return true if a new window of this kind appeared.
     */
    public boolean open(Gob g, String captionPrefix, Act act) throws InterruptedException {
        int before = openCount(captionPrefix);
        act.rightClick(g);
        return wait.until(() -> openCount(captionPrefix) > before);
    }

    /**
     * Move everything of a name into an open container, one item at a time.
     *
     * @return how many went in. Zero means full, which is a different problem
     *         from unreachable and must not read the same.
     */
    public int deposit(String itemName, int limit) throws InterruptedException {
        int moved = 0;
        for (WItem w : new ArrayList<>(inv.items(itemName))) {
            if (moved >= limit) break;
            int had = inv.count(itemName);
            w.item.wdgmsg("transfer", haven.Coord.z);
            if (!wait.until(() -> inv.count(itemName) < had, 2_000)) break;
            moved += had - inv.count(itemName);
        }
        return moved;
    }

    // ── Stockpiles ───────────────────────────────────────────────────────────

    /** Every stockpile window on screen. */
    public Set<ISBox> boxes() {
        try {
            return gui.ui.root.children(ISBox.class);
        } catch (RuntimeException e) {
            return Collections.emptySet();
        }
    }

    /**
     * Open a stockpile, reusing the window if it is already up.
     *
     * The window is identified by being <em>new after the click</em>, not by
     * matching names: a pile is named for the item it holds, not for the pile,
     * so matching those two is a guess about a naming convention. Which window
     * opened when we clicked is not a guess.
     */
    public ISBox openPile(Gob pile, String pileRes, Act act) throws InterruptedException {
        ISBox box = opened.get(pileRes);
        if (box != null && box.parent == null) { opened.remove(pileRes); box = null; }
        if (box != null) return box;

        Set<ISBox> before = Collections.newSetFromMap(new IdentityHashMap<>());
        before.addAll(boxes());
        act.rightClick(pile);
        ISBox[] found = new ISBox[1];
        wait.until(() -> {
            for (ISBox b : boxes()) {
                if (!before.contains(b)) { found[0] = b; return true; }
            }
            return false;
        });
        box = found[0];
        if (box == null) {
            // Already open from a previous pass is the ordinary reason nothing
            // new appeared, and is only unambiguous when there is one of them.
            Set<ISBox> now = boxes();
            if (now.size() == 1) box = now.iterator().next();
        }
        if (box != null) opened.put(pileRes, box);
        return box;
    }

    /**
     * Pull items out of an open pile, one at a time, each confirmed.
     *
     * @return how many arrived. Compare against what was asked for: a short
     *         result is a short result, and treating it as success is what left
     *         a bot holding one stick and reporting a completed errand.
     */
    public int takeFrom(ISBox box, String itemName, int want) throws InterruptedException {
        int start = inv.count(itemName);
        for (int i = 0; i < want; i++) {
            int had = inv.count(itemName);
            box.transfer(-1, 1);                    // -1 is out of the pile
            if (!wait.until(() -> inv.count(itemName) > had, 3_000)) break;
        }
        return inv.count(itemName) - start;
    }

    /** What the open piles hold, for a debug panel. */
    public String pileCensus() {
        StringBuilder b = new StringBuilder();
        for (ISBox box : boxes()) {
            if (b.length() > 0) b.append("  ");
            b.append(Gobs.shortName(box.stackName())).append(' ')
             .append(box.count()).append('/').append(box.capacity());
        }
        return (b.length() == 0) ? "none open" : b.toString();
    }

    /**
     * Empty every matching item into a stockpile ON THE GROUND, in one gesture.
     *
     * The pile is a gob, not a window, and this is the bulk form of applying a
     * held item to it: take one of the things to the cursor, then
     * {@code itemact} on the pile with shift held, and the server moves every
     * eligible item the character is carrying. Doing it one at a time works and
     * costs a round trip per fish, which on a full catch is the difference
     * between a moment and a minute.
     *
     * Confirmed by counting, not by pausing — a pile that is full takes some
     * and refuses the rest, and the count is the only thing that distinguishes
     * that from having emptied out.
     *
     * @return how many actually left the character.
     */
    public int dumpInto(Gob pile, String itemName, Act act) throws InterruptedException {
        int before = inv.countEverywhere(itemName);
        if (before <= 0) return 0;
        // Counted everywhere, so taken from everywhere. Asking one question of
        // the creels and the next of the pack alone is how a bot comes to act on
        // a count it cannot then find anything behind.
        WItem one = inv.firstEverywhere(itemName);
        if (one == null) return 0;
        if (!inv.toHand(one)) return 0;
        act.useOn(pile, Act.SHIFT);
        // The cursor emptying is the first sign it was accepted at all; the
        // count is the answer to how much.
        wait.until(() -> gui.vhand == null, 4_000);
        wait.until(() -> inv.countEverywhere(itemName) < before, 4_000);
        int after = inv.countEverywhere(itemName);
        if (gui.vhand != null) {
            // Refused, or the pile filled up mid-way. Put it back rather than
            // walking off with a fish stuck to the cursor, which swallows every
            // click after it.
            inv.clearHand();
        }
        return before - after;
    }

    /** What an open pile of this kind holds, or -1 if none is open. */
    public int held(String itemWord) {
        for (ISBox box : boxes()) {
            String n = box.stackName();
            if (n != null && n.contains(itemWord)) return box.count();
        }
        return -1;
    }
}
