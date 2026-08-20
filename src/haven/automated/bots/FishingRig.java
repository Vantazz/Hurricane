package haven.automated.bots;

import haven.Coord;
import haven.WItem;
import haven.automated.bot.Bot;
import haven.automated.bot.Inv;
import haven.automated.helpers.FishingAtlas;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The tackle on the end of the rod, and putting it back when it breaks.
 *
 * A fishing rod is an assembly: a pole, then a line, then a hook, then
 * something on the hook — a lure for a casting-rod, a bait for a fishingpole.
 * Any of the three can be lost while fishing, and losing one is not announced;
 * the character simply stops catching anything. So the rig is <b>read, never
 * remembered</b>. What the pole is wearing is a fact about the pole, and a
 * count kept in the bot goes wrong the first time a line snaps during a pause,
 * or a run is resumed after a relog, and then never comes right.
 *
 * <h2>How the state is read</h2>
 *
 * Each attached part shows up as a nested {@link haven.ItemInfo.Contents} on
 * the pole, so the number of them is how far the assembly has got: none is a
 * bare pole, one has a line, two has a hook, three is ready to fish. That is a
 * property of the item as the server describes it, which is why it survives
 * everything a remembered count does not.
 *
 * <h2>How a part is attached</h2>
 *
 * Take the part to the cursor, then send {@code itemact} <em>to the pole's own
 * widget</em> — not to the map, and not to a gob. Applying a held item to
 * another item is a message addressed to the target item, and the pole is worn
 * rather than lying in the pack, so the target is an equipment slot. Confirmed
 * by the contents count going up: a part that will not fit produces no error at
 * all, and a bot that assumed the attach worked casts a bare line forever.
 */
public class FishingRig {
    /** Which pole this rig is built around. One of
     *  {@link FishingAtlas#fishingPoles}. */
    public String pole = FishingAtlas.fishingPoles.get(0);

    /** What the player is willing to use, by name. Empty means "anything of
     *  that kind" — which is the right default: a bot that refuses to fish
     *  because the player did not tick a box is a bot nobody starts twice. */
    public final Set<String> lines = new LinkedHashSet<>();
    public final Set<String> hooks = new LinkedHashSet<>();
    public final Set<String> baits = new LinkedHashSet<>();
    public final Set<String> lures = new LinkedHashSet<>();

    /** How far the assembly has got. */
    public enum State {
        /** The chosen pole is not equipped. Nothing can be done from here. */
        NO_POLE,
        /** Equipped, bare. */
        NEEDS_LINE,
        NEEDS_HOOK,
        /** Line and hook on; wants a lure or a bait depending on the pole. */
        NEEDS_TIP,
        /** Ready to fish. */
        READY,
        /** The pole is there but the server has not described it yet. */
        UNKNOWN,
    }

    /** A casting-rod takes lures; a fishingpole takes bait. */
    public boolean usesLures() {
        return pole != null && pole.toLowerCase().contains("casting");
    }

    /** The kind of thing that goes on the hook for this pole, in words. */
    public String tipKind() { return usesLures() ? "lure" : "bait"; }

    /** What may go on the hook, given the pole and what the player allowed. */
    public Set<String> tips() {
        Set<String> chosen = usesLures() ? lures : baits;
        if (!chosen.isEmpty()) return chosen;
        return usesLures() ? FishingAtlas.fishingLures : FishingAtlas.fishingBaits;
    }

    public Set<String> allowedLines() {
        return lines.isEmpty() ? FishingAtlas.fishingLines : lines;
    }

    public Set<String> allowedHooks() {
        return hooks.isEmpty() ? FishingAtlas.fishingHooks : hooks;
    }

    // ── Reading ──────────────────────────────────────────────────────────────

    /** The equipped pole, or null if it is not being worn. */
    public WItem rod(Bot bot) {
        for (WItem w : bot.inventory().equipped()) {
            String n = Inv.nameOf(w);
            if (n != null && n.equals(pole)) return w;
        }
        return null;
    }

    /**
     * What is on the pole, by NAME.
     *
     * Counting the {@code Contents} entries was the old reading and it is a
     * different question from the one being asked. The parts nest — the pole
     * contains the line, the line contains the hook — so the number of Contents
     * on the pole says how the client chose to describe it, not how far the
     * assembly has got. The two agreed often enough to look right and disagreed
     * exactly where it mattered: the rod read READY, mendRod attached nothing,
     * and the server answered every cast with "You need a fully equipped
     * fishing pole to fish."
     *
     * Names are exact, need no assumption about nesting depth, and are the same
     * strings the panel offers, so what the bot believes and what is ticked in
     * the window cannot drift apart.
     */
    public State state(Bot bot) {
        WItem rod = rod(bot);
        if (rod == null) return State.NO_POLE;
        java.util.List<String> parts = Inv.partNames(rod);
        if (parts.isEmpty()) {
            // Nothing readable. That is either a bare pole or an item whose
            // description has not arrived, and the two must not be confused:
            // acting on the second attaches a line to a rod that already has
            // one, or sends the bot home for tackle it is carrying.
            return (Inv.contents(rod) == -1) ? State.UNKNOWN : State.NEEDS_LINE;
        }
        boolean line = false, hook = false, tip = false;
        for (String n : parts) {
            if (FishingAtlas.fishingLines.contains(n)) line = true;
            else if (FishingAtlas.fishingHooks.contains(n)) hook = true;
            else if (FishingAtlas.fishingBaits.contains(n)
                     || FishingAtlas.fishingLures.contains(n)) tip = true;
        }
        if (!line) return State.NEEDS_LINE;
        if (!hook) return State.NEEDS_HOOK;
        if (!tip) return State.NEEDS_TIP;
        return State.READY;
    }

    /** What the pole is actually wearing, for a log. */
    public String parts(Bot bot) {
        WItem rod = rod(bot);
        if (rod == null) return "(no " + pole + " equipped)";
        java.util.List<String> parts = Inv.partNames(rod);
        return parts.isEmpty() ? "(nothing on it)" : parts.toString();
    }

    /** What the rig needs next, or null if it needs nothing. */
    public Set<String> wanted(Bot bot) {
        switch (state(bot)) {
            case NEEDS_LINE: return allowedLines();
            case NEEDS_HOOK: return allowedHooks();
            case NEEDS_TIP:  return tips();
            default:         return null;
        }
    }

    // ── Mending ──────────────────────────────────────────────────────────────

    /**
     * Put back whatever the rod is missing, one part per call.
     *
     * One part at a time on purpose. Each attach is a round trip that can fail
     * for its own reason — no line left, the wrong kind of hook, a full cursor
     * — and a loop that fires three of them and checks once at the end reports
     * "the rod is not ready" without saying which of the three it could not
     * do, which is the whole of the useful information.
     *
     * @return the state after trying. {@link State#READY} means fishable.
     */
    public State mend(Bot bot) throws InterruptedException {
        State st = state(bot);
        if (st == State.READY || st == State.NO_POLE) return st;
        if (st == State.UNKNOWN) {
            // The item description has not arrived. Waiting for it is right;
            // guessing at it and attaching a second line is not.
            bot.waits().until(() -> state(bot) != State.UNKNOWN, 3_000);
            st = state(bot);
            if (st == State.UNKNOWN || st == State.READY) return st;
        }

        Set<String> want = wanted(bot);
        if (want == null) return state(bot);

        WItem part = pick(bot, want);
        if (part == null) {
            bot.warn("out of " + partName(st) + " — carried none of " + want);
            return st;
        }
        WItem rod = rod(bot);
        if (rod == null) return State.NO_POLE;

        int had = Inv.contents(rod);
        bot.trace("FishingRig.mend: attaching " + Inv.nameOf(part)
                  + " (" + partName(st) + ") to " + pole);
        if (!bot.inventory().toHand(part)) {
            bot.warn("couldn't get " + Inv.nameOf(part) + " onto the cursor.");
            return st;
        }
        // Addressed to the pole's own widget: applying a held item to another
        // item is that item's message, not the map's.
        rod.item.wdgmsg("itemact", 0);
        boolean on = bot.waits().until(() -> {
            WItem now = rod(bot);
            return now != null && Inv.contents(now) > had;
        }, 4_000);
        if (!on) {
            bot.warn("the " + partName(st) + " did not go on — the pole still reads "
                     + had + " parts.");
            // Never walk away with something stuck to the cursor: it swallows
            // every click after it, and the failure then looks like whatever
            // the next step was.
            bot.inventory().clearHand();
        }
        return state(bot);
    }

    /** Mend repeatedly until the rod is ready or something is missing. */
    public State mendFully(Bot bot) throws InterruptedException {
        State st = state(bot);
        for (int i = 0; i < 4 && st != State.READY && st != State.NO_POLE; i++) {
            State was = st;
            st = mend(bot);
            if (st == was) break;               // no progress; the reason was said
        }
        return st;
    }

    private static String partName(State st) {
        switch (st) {
            case NEEDS_LINE: return "fishline";
            case NEEDS_HOOK: return "hook";
            case NEEDS_TIP:  return "bait or lure";
            default:         return "part";
        }
    }

    /**
     * Something from this set that the character is carrying, anywhere.
     *
     * Anywhere matters: tackle lives in creels and on belts far more often than
     * loose in the pack, and a search that only looks in the pack reports being
     * out of hooks while wearing fifty.
     */
    private WItem pick(Bot bot, Set<String> allowed) {
        for (String n : allowed) {
            for (WItem w : bot.inventory().everywhere(n)) {
                String actual = Inv.nameOf(w);
                if (actual != null && actual.equals(n)) return w;
            }
        }
        return null;
    }

    // ── Counting what is left ────────────────────────────────────────────────

    /**
     * How many usable parts of a kind are carried anywhere.
     *
     * One walk of the containers for the whole set. Asked name by name this was
     * up to thirty-three walks of every window in the interface for a single
     * reading, and the debug panel takes that reading twice a second.
     */
    public int stock(Bot bot, Set<String> allowed) {
        int n = 0;
        for (int v : bot.inventory().countAll(allowed).values()) n += v;
        return n;
    }

    public int linesLeft(Bot bot) { return stock(bot, allowedLines()); }
    public int hooksLeft(Bot bot) { return stock(bot, allowedHooks()); }
    public int tipsLeft(Bot bot)  { return stock(bot, tips()); }

    /** Enough of everything to keep going? */
    public boolean stocked(Bot bot, int keepLines, int keepHooks, int keepTips) {
        return linesLeft(bot) >= keepLines && hooksLeft(bot) >= keepHooks
            && tipsLeft(bot) >= keepTips;
    }

    /**
     * A shopping list in the ratio the player asked for.
     *
     * One line, one hook, and several of whatever goes on the hook, because
     * that is the rate they are actually consumed at — a line outlives many
     * baits. Expressed as totals rather than as "fetch this many more", so the
     * restock can count what is already in the creels and take the difference.
     */
    public java.util.Map<String, Integer> shoppingList(int sets, int tipsPerSet) {
        java.util.Map<String, Integer> want = new java.util.LinkedHashMap<>();
        String line = firstOf(allowedLines());
        String hook = firstOf(allowedHooks());
        String tip = firstOf(tips());
        if (line != null) want.put(line, sets);
        if (hook != null) want.put(hook, sets);
        if (tip != null) want.put(tip, sets * tipsPerSet);
        return want;
    }

    private static String firstOf(Set<String> s) {
        for (String x : s) return x;
        return null;
    }

    /** Room for tackle: free squares in the pack plus every open creel. */
    public static int tackleSpace(Bot bot, String creelCaption) {
        int n = bot.inventory().free();
        n += bot.containers().freeIn(creelCaption);
        return n;
    }

    /** Everything about the rig in one line, for a debug panel. */
    public String describe(Bot bot) {
        WItem rod = rod(bot);
        List<String> bits = new ArrayList<>();
        bits.add("pole " + pole + (rod == null ? " NOT WORN" : " worn"));
        bits.add("state " + state(bot)
                 + (rod == null ? "" : " (" + Inv.contents(rod) + " parts)"));
        bits.add("lines " + linesLeft(bot));
        bits.add("hooks " + hooksLeft(bot));
        bits.add(tipKind() + "s " + tipsLeft(bot));
        return String.join(", ", bits);
    }

    /** The size a rod takes in the pack, for room checks. Read off the widget
     *  rather than assumed, because a wrong shape is the single commonest
     *  reason a fetch comes back empty-handed. */
    public static Coord sizeOf(WItem w) {
        try {
            return (w == null) ? new Coord(1, 1) : w.sz.div(haven.Inventory.sqsz);
        } catch (RuntimeException e) {
            return new Coord(1, 1);
        }
    }
}
