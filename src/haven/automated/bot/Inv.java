package haven.automated.bot;

import haven.Coord;
import haven.GItem;
import haven.GameUI;
import haven.Inventory;
import haven.ItemInfo;
import haven.Loading;
import haven.WItem;

import java.util.ArrayList;
import java.util.List;

/**
 * What is being carried, and whether there is room for more.
 *
 * <h2>Count items, not slots</h2>
 *
 * {@code getItemsPartial(name).size()} counts <em>widgets</em>. A stack of five
 * branches is one widget, so a pack full of kindling reads as one stick — and a
 * step gated on "do I have two" then goes back for more forever, no matter how
 * many it already has. Every stackable item carries its own number and that is
 * what {@link #count} sums.
 *
 * <h2>Room is measured against the item, and before it is spent</h2>
 *
 * Two mistakes here, both of which produced bots that walked to a pile and came
 * back empty-handed:
 *
 * <ul>
 * <li>Asking "does a 2×2 block fit?" when fetching a 1×1 branch. Room must be
 *     measured against the thing being fetched.</li>
 * <li>Reserving space by testing whether the reserve still exists. Gathering
 *     that stops when {@code isRoom(2,2)} first fails stops at exactly the state
 *     where the fuel errand becomes impossible — the reserve has to be held back
 *     while it is still there, which is a free-slot count, not a fit test.</li>
 * </ul>
 *
 * <h2>Confirm each transfer</h2>
 *
 * Sending N messages and checking the total once cannot distinguish "the second
 * is still in flight" from "the second never happened", so a partial result
 * reads as a complete one. {@link #take} moves one at a time and confirms each.
 */
public class Inv {
    private final GameUI gui;
    private final Wait wait;

    public Inv(GameUI gui, Wait wait) { this.gui = gui; this.wait = wait; }

    public Inventory bag() { return gui.maininv; }

    // ── Counting ─────────────────────────────────────────────────────────────

    /** How many of a thing are carried — items, not slots. */
    public int count(String name) {
        int n = 0;
        try {
            for (WItem w : gui.maininv.getItemsPartial(name)) n += amount(w);
        } catch (RuntimeException e) {
            return 0;
        }
        return n;
    }

    /** How many separate stacks of a thing are carried. */
    public int stacks(String name) {
        try {
            return gui.maininv.getItemsPartial(name).size();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    public List<WItem> items(String name) {
        try {
            return gui.maininv.getItemsPartial(name);
        } catch (RuntimeException e) {
            return new ArrayList<>();
        }
    }

    public WItem first(String name) {
        List<WItem> got = items(name);
        return got.isEmpty() ? null : got.get(0);
    }

    /** The number on a stack, or 1 for a thing that does not stack. */
    public static int amount(WItem w) {
        try {
            for (ItemInfo info : w.info()) {
                if (info instanceof GItem.Amount)
                    return ((GItem.Amount) info).itemnum();
            }
        } catch (Loading l) {
        } catch (RuntimeException e) {
        }
        return 1;
    }

    // ── Room ─────────────────────────────────────────────────────────────────

    public int free() {
        try {
            return (gui.maininv == null) ? 0 : gui.maininv.getFreeSpace();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** How many items of this shape would fit right now. */
    public int fits(Coord size) {
        if (gui.maininv == null) return 0;
        try {
            if (gui.maininv.isRoom(size.x, size.y) == null) return 0;
            int each = Math.max(1, size.x * size.y);
            return free() / each;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    public boolean roomFor(Coord size, int want) {
        return fits(size) >= want;
    }

    /**
     * Is any of this already carried, so more of it may merge in?
     *
     * Deliberately "any", not "a stack of more than one": a lone branch has no
     * number on it yet and is exactly the case that has to work — a pack with
     * one branch and no free square must still be able to take a second. This
     * only ever lets an attempt proceed; whether the item arrives is confirmed
     * afterwards, so being wrong here costs a click and says so, rather than
     * refusing a trip that would have worked.
     */
    public boolean stacksHere(String name) {
        return !items(name).isEmpty();
    }

    // ── Moving ───────────────────────────────────────────────────────────────

    /**
     * Move items out of this inventory, one at a time, each one confirmed.
     *
     * @return how many actually left.
     */
    public int transferOut(String name, int want) throws InterruptedException {
        int start = count(name);
        for (int i = 0; i < want; i++) {
            WItem w = first(name);
            if (w == null) break;
            int had = count(name);
            w.item.wdgmsg("transfer", Coord.z);
            if (!wait.until(() -> count(name) < had, 2_000)) break;
        }
        return start - count(name);
    }

    /** Put an item on the cursor, and confirm it got there. */
    public boolean toHand(WItem w) throws InterruptedException {
        w.item.wdgmsg("take", Coord.z);
        return wait.until(() -> gui.vhand != null);
    }

    /** Drop whatever is on the cursor back into the pack. */
    public void clearHand() {
        if (gui.vhand != null && gui.maininv != null)
            gui.maininv.wdgmsg("drop", Coord.z);
    }

    // ── Worn, and carried elsewhere ──────────────────────────────────────────

    /**
     * Everything in an equipment slot.
     *
     * <b>Every</b> slot, not a chosen few. The refill script scanned two of
     * them — the ones waterskins usually hang in — and so could not see a
     * bucket in the character's hand or a flask on a belt loop, which read as
     * "nothing needs filling" rather than as "I did not look". There is no cost
     * to walking the whole array and there is a whole debugging session in not
     * doing it.
     */
    public List<WItem> equipped() {
        List<WItem> out = new ArrayList<>();
        try {
            haven.Equipory eq = gui.getequipory();
            if (eq == null) return out;
            for (int i = 0; i < eq.slots.length; i++) {
                WItem w = eq.slots[i];
                if (w != null && w.item != null) out.add(w);
            }
        } catch (RuntimeException e) {
        }
        return out;
    }

    /** A worn item whose name contains this, or null. */
    public WItem worn(String name) {
        for (WItem w : equipped()) {
            String n = nameOf(w);
            if (n != null && n.contains(name)) return w;
        }
        return null;
    }

    /** Which equipment slot an item is in, or -1. Needed because attaching one
     *  item to another addresses the target by slot. */
    public int slotOf(WItem item) {
        try {
            haven.Equipory eq = gui.getequipory();
            if (eq == null || item == null) return -1;
            for (int i = 0; i < eq.slots.length; i++)
                if (eq.slots[i] == item) return i;
        } catch (RuntimeException e) {
        }
        return -1;
    }

    /** An item's display name, or null while it is still loading. */
    public static String nameOf(WItem w) {
        try {
            return (w == null || w.item == null) ? null : w.item.getname();
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * An item's RESOURCE name, which is what it is rather than what it is
     * called.
     *
     * Display names are for reading and they lie for this purpose: "Filet of
     * Trout" and "Trout" both mention a trout, and neither substring test nor
     * exact match separates a catch from what you did with it afterwards. The
     * resource does — a fish is {@code gfx/invobjs/fish-<species>} whatever the
     * label says.
     */
    public static String resOf(WItem w) {
        try {
            if (w == null || w.item == null) return null;
            haven.Resource res = w.item.getres();
            return (res == null) ? null : res.name;
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Everything <b>the character is carrying</b>: pack, worn, and the
     * containers hanging off their own body — belt, creels, satchels.
     *
     * <h3>A cupboard you have opened is not something you are carrying</h3>
     *
     * This is the distinction that matters and getting it wrong is silent. An
     * earlier version walked <em>every</em> open inventory, so the moment a
     * cupboard's window was on screen its contents counted as carried — and a
     * restock that opens the cupboards to take things out of them then works
     * out that it already has everything it came for, closes them, and leaves
     * with an empty pack. It reports success. Every figure it printed was true.
     *
     * Ownership is readable: containers opened from our own equipment are
     * {@link GItem.ContentsWindow}s flagged {@code myOwnEquipory}. Everything
     * else on screen belongs to the world.
     *
     * A closed container is invisible from here, and that is not the same as
     * empty — see {@link haven.automated.bots.Upkeep#openEquippedContainers}.
     */
    public List<WItem> everywhere(String name) {
        List<WItem> out = new ArrayList<>();
        for (WItem w : allCarried()) {
            String n = nameOf(w);
            if (n != null && n.contains(name) && !out.contains(w)) out.add(w);
        }
        return out;
    }

    /**
     * Inventories that belong to the character rather than to the world.
     *
     * The main pack, and the contents of anything worn. Deliberately NOT every
     * open inventory: see {@link #everywhere}.
     */
    public List<Inventory> mine() {
        List<Inventory> out = new ArrayList<>();
        if (gui.maininv != null) out.add(gui.maininv);
        try {
            for (haven.Widget w = gui.lchild; w != null; w = w.prev) {
                if (!(w instanceof GItem.ContentsWindow)) continue;
                if (!((GItem.ContentsWindow) w).myOwnEquipory) continue;
                for (haven.Widget c = w.lchild; c != null; c = c.prev) {
                    Inventory i = Inventory.fromWidget(c);
                    if (i != null && !out.contains(i)) out.add(i);
                }
            }
        } catch (RuntimeException e) {
        }
        return out;
    }

    /**
     * One of a thing, from anywhere the character is carrying it.
     *
     * The counterpart to {@link #countEverywhere}, and the reason it exists is
     * that its absence is silent in a very particular way: {@link #first} looks
     * in the main pack alone, while every counting method here walks the creels
     * and the belt as well. So a fish in a creel is counted, reported, and acted
     * on — and then cannot be found. "No Asp in the pack to start a pile with"
     * is a true statement made by code that had just been told there were three.
     *
     * A question answered over one set of containers and acted on over a smaller
     * one is a bug in waiting every time. Pack first, since that is where a
     * thing is cheapest to reach.
     */
    public WItem firstEverywhere(String name) {
        List<WItem> got = everywhere(name);
        return got.isEmpty() ? null : got.get(0);
    }

    /** How many of a thing are carried anywhere — items, not slots. */
    public int countEverywhere(String name) {
        int n = 0;
        for (WItem w : everywhere(name)) n += amount(w);
        return n;
    }

    /**
     * Count many things at once, walking the containers once.
     *
     * {@link #countEverywhere} enumerates every window in the interface to
     * answer about one name. Asking it about forty names — every fish in the
     * game, every kind of bait — walks that list forty times, and a debug panel
     * doing it twice a second turns a cheap reading into a visible stutter.
     *
     * Same answer, one pass. Use this wherever the question is about a set.
     *
     * @return name to how many are carried; names with none are still present,
     *         with zero, so a caller can ask about anything without checking.
     */
    public java.util.Map<String, Integer> countAll(java.util.Collection<String> names) {
        java.util.Map<String, Integer> out = new java.util.LinkedHashMap<>();
        for (String n : names) out.put(n, 0);
        for (WItem w : allCarried()) {
            String have = nameOf(w);
            if (have == null) continue;
            int n = amount(w);
            for (String want : names) {
                // The same partial match Inventory.getItemsPartial uses, so a
                // bulk count and a single count cannot disagree about what
                // counts as one of a thing.
                if (have.contains(want)) out.merge(want, n, Integer::sum);
            }
        }
        return out;
    }

    /**
     * The same, but the name must match EXACTLY.
     *
     * {@link #countAll} matches on {@code contains}, which is right for asking
     * "have I got any branches" and wrong for asking "have I caught a Trout":
     * a Filet of Trout contains Trout, and so does Roast Trout. Counting those
     * as fish made a bot that had caught nothing decide its pack was full of
     * catch, take the filet ashore, and try to start a stockpile with it.
     *
     * Where the names are a closed set of specific things — species, tackle —
     * this is the one to ask.
     */
    public java.util.Map<String, Integer> countAllExact(java.util.Collection<String> names) {
        java.util.Map<String, Integer> out = new java.util.LinkedHashMap<>();
        for (String n : names) out.put(n, 0);
        for (WItem w : allCarried()) {
            String have = nameOf(w);
            if (have == null) continue;
            if (out.containsKey(have)) out.merge(have, amount(w), Integer::sum);
        }
        return out;
    }

    /** Everything the character is carrying, once. Theirs, not the world's. */
    public List<WItem> allCarried() {
        List<WItem> out = new ArrayList<>();
        for (Inventory i : mine()) {
            try {
                for (WItem w : i.getAllItems()) if (!out.contains(w)) out.add(w);
            } catch (RuntimeException e) {
            }
        }
        for (WItem w : equipped()) if (!out.contains(w)) out.add(w);
        return out;
    }

    /** What is in reach but not ours — the open cupboard, chest or pile. For
     *  a step that means to take FROM somewhere, which is a different question
     *  from what is carried and must never be confused with it. */
    public List<Inventory> foreign() {
        List<Inventory> out = new ArrayList<>();
        List<Inventory> ours = mine();
        try {
            for (Inventory i : gui.getAllInventories())
                if (!ours.contains(i)) out.add(i);
        } catch (RuntimeException e) {
        }
        return out;
    }

    /**
     * How many nested {@code Contents} an item carries.
     *
     * The one readable measure of how far a compound item has been assembled: a
     * bare rod reports none, one with a line reports one, with a hook two, and
     * with a bait or a lure three. Reading it means the rig's state never has
     * to be remembered across a restart, a relog, or a line snapping while
     * nobody was watching.
     */
    /**
     * Every item name mentioned anywhere inside an item, nested included.
     *
     * A compound item — a fishing rod with a line, a hook and a bait on it —
     * describes its parts as {@link ItemInfo.Contents}, and those nest: the
     * pole contains the line, the line contains the hook. So COUNTING the
     * Contents entries on the pole answers a different question from "what is
     * on it", and the two only agree by accident. Reading the names is exact
     * and needs no assumption about how deep the chain goes.
     *
     * @return names in the order met, outermost first. Empty when the item has
     *         not finished loading, which is not the same as "nothing on it" —
     *         see {@link #contents}.
     */
    public static List<String> partNames(WItem w) {
        List<String> out = new ArrayList<>();
        try {
            collectNames(w.item.info(), out, 0);
        } catch (Loading l) {
        } catch (RuntimeException e) {
        }
        return out;
    }

    private static void collectNames(List<ItemInfo> infos, List<String> out, int depth) {
        if (infos == null || depth > 8) return;
        for (ItemInfo info : infos) {
            if (info instanceof ItemInfo.Contents) {
                List<ItemInfo> sub = ((ItemInfo.Contents) info).sub;
                if (sub != null) {
                    for (ItemInfo si : sub) {
                        if (si instanceof ItemInfo.Name) {
                            String n = ((ItemInfo.Name) si).original;
                            if (n != null && !n.trim().isEmpty()) out.add(n.trim());
                        }
                    }
                    collectNames(sub, out, depth + 1);
                }
            }
        }
    }

    public static int contents(WItem w) {
        int n = 0;
        try {
            for (ItemInfo info : w.item.info())
                if (info instanceof ItemInfo.Contents) n++;
        } catch (Loading l) {
            return -1;
        } catch (RuntimeException e) {
            return -1;
        }
        return n;
    }
}
