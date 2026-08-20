package haven.automated.bot;

import haven.Gob;
import haven.Inventory;
import haven.WItem;
import haven.automated.world.Anchor;

import java.util.ArrayList;
import java.util.List;

/**
 * Water and food: the two errands every long-running bot has to do for itself.
 *
 * Both are the same shape, and it is the shape everything in this tree keeps
 * getting wrong: <b>walk to the object, not to the area, and not to the
 * object's middle.</b> A marked area is a statement about which barrels or
 * cupboards may be used; the middle of it is very often inside one of them, and
 * routing there asks for a path into solid furniture. So the area only ever
 * says which objects are ours, and each object is then approached in its own
 * right, with a clear straight run at it — because a click is a straight run,
 * and standing merely near something means bumping into its neighbours.
 */
public class Supplies {
    /**
     * Things that hold water.
     *
     * Waterskins are the mid-game answer and were the only one handled, which
     * left the whole facility useless before and after that window. Matched on
     * partial names, in the order a character is likely to want them filled.
     */
    public static final String[] VESSELS = {
        "Waterskin", "Bucket", "Birchbark Kuksa", "Waterflask",
    };

    /** How long to let a level's objects stream in before believing a room is
     *  empty. Generous, because the cost of being wrong is a whole errand. */
    private static final int STREAM_MS = 5_000;

    /** What a marked water area is expected to contain. */
    public static final String BARREL = "gfx/terobjs/barrel";
    /**
     * Kept for callers that still name it, but the food and restock errands no
     * longer ask for this specifically — they ask {@link Containers#isStore},
     * which covers crates, chests and everything else the client knows about.
     * A larder is whatever the player keeps things in.
     */
    public static final String CUPBOARD = "gfx/terobjs/cupboard";

    // ── Water ────────────────────────────────────────────────────────────────

    /**
     * Fill everything that holds water from a barrel in the marked area.
     *
     * @return true if at least one vessel was filled, or nothing needed filling.
     */
    public static boolean refill(Bot bot, Anchor water) throws InterruptedException {
        if (water == null) {
            bot.warn("no water marked — use the Bot Needs window.");
            return false;
        }
        bot.note = "refilling water";

        // Open the belt first: a closed belt hides its own vessels, so an
        // un-opened one reads as "nothing needs filling".
        bot.upkeep.openEquippedContainers();

        List<Gob> barrels = Gobs.near(bot.gui, water, BARREL);
        if (barrels.isEmpty()) {
            // Only for a genuine level change.
            //
            // goTo aims at the MIDDLE of the mark, and the middle of a 1x1 mark
            // with a barrel on it is inside the barrel. There is no route to
            // it, so the walker spends its whole budget re-aiming at a point it
            // can never stand on — "Not getting through there" over and over,
            // with the character not moving at all.
            //
            // If the mark resolves on this level then the barrel is here to be
            // walked to directly, and walkBeside below does that properly. The
            // traveller is only needed when the water is somewhere this level
            // cannot reach.
            boolean elsewhere = (water.tiles(bot.gui) == null);
            if (elsewhere) {
                bot.goTo(water);
            } else if (!bot.at(water)) {
                bot.trace("water is on this level — going to the barrel, not to "
                          + "the middle of the mark");
            }
            // Objects arrive AFTER the ground does.
            //
            // Coming through a cave mouth puts the character on the new level
            // before its contents have been sent, so a look taken the instant
            // the walk stops sees an empty room and concludes there is nothing
            // there. The barrel is present, marked and correct — it simply has
            // not been streamed yet, and the check was a fraction too early.
            //
            // This is the same trap GrubStocker already guards its cupboards
            // against, and it is worst exactly where the walk was longest and
            // crossed a level: which is a marked water spot down a cave.
            final List<Gob>[] found = new List[]{Gobs.near(bot.gui, water, BARREL)};
            bot.waits().until(() -> !(found[0] = Gobs.near(bot.gui, water, BARREL)).isEmpty(),
                              STREAM_MS);
            barrels = found[0];
        }
        if (barrels.isEmpty()) {
            // With what IS there.
            //
            // This only knows how to fill from gfx/terobjs/barrel, and says so
            // by naming what it found instead. A marked water spot that holds
            // anything else — a well, a cave pool, whatever the water is down
            // there — fails here every time, and "no barrels" alone gives
            // nobody the name of the thing it should have been looking for.
            StringBuilder saw = new StringBuilder();
            java.util.Set<String> kinds = new java.util.LinkedHashSet<>();
            for (Gob g : Gobs.within(bot.gui, water, "", Gobs.FIND_MARGIN))
                kinds.add(Gobs.shortName(Gobs.name(g)));
            for (String k : kinds) {
                if (saw.length() > 0) saw.append(", ");
                saw.append(k);
                if (saw.length() > 140) { saw.append(", ..."); break; }
            }
            bot.fail("no barrels in the marked water area " + name(water)
                     + " — I can only fill from a barrel. What is actually there: "
                     + ((saw.length() == 0) ? "nothing I can see" : saw.toString()));
            return false;
        }
        Gobs.byDistance(barrels, bot.here());

        for (Gob barrel : barrels) {
            bot.check();
            List<WItem> want = vessels(bot);
            if (want.isEmpty()) { bot.tell("nothing needs water."); return true; }

            // Up to this barrel with a clear run at it — not to the middle of
            // the area, and not into the barrel.
            if (!bot.walkBeside(barrel)) {
                bot.warn("couldn't get a clear run at that barrel — trying another.");
                continue;
            }

            // The filling itself is the client's existing refill script.
            //
            // It already works once the character is standing at a barrel, and
            // what was missing was only ever getting there and knowing about
            // more kinds of vessel. Writing a replacement produced exactly the
            // failure that machinery exists to avoid: a skin taken to the cursor
            // and applied to a barrel EMPTIES it, so the "refill" poured the
            // water away one skin at a time.
            haven.automated.bots.WaterRefill refill =
                new haven.automated.bots.WaterRefill(bot.gui, bot.steer);
            refill.statusSink = bot::status;
            haven.automated.bots.WaterRefill.Result r =
                refill.run(Needs.asArea(bot.gui, water, haven.automated.areas.MarkedArea.Type.WATER));
            bot.tell("refill: " + r);
            if (r.ok) return true;
        }
        bot.fail("couldn't fill anything at the marked water.");
        return false;
    }

    /** Everything carried that holds water, belt included. */
    public static List<WItem> vessels(Bot bot) {
        List<WItem> out = new ArrayList<>();
        for (String n : VESSELS) {
            for (WItem w : bot.inv.items(n)) if (!out.contains(w)) out.add(w);
            // And what is WORN.
            //
            // A bucket lives in a hand slot — that is where it is carried and
            // where it is used from. This looked in the pack and in open
            // containers and nowhere else, so an equipped bucket, empty, was
            // simply not seen: "nothing needs water" with the thing hanging off
            // the character. Inv.equipped walks every slot for exactly this
            // reason, and it is the same hole that made the standalone refill
            // script miss buckets too.
            for (WItem w : bot.inv.equipped()) {
                String nm = Inv.nameOf(w);
                if (nm != null && nm.contains(n) && !out.contains(w)) out.add(w);
            }
            // Anything sitting in an open container counts too — the belt is
            // where waterskins and flasks actually live.
            for (Inventory inv : bot.boxes.openWith(null)) {
                try {
                    for (WItem w : inv.getItemsPartial(n)) if (!out.contains(w)) out.add(w);
                } catch (RuntimeException e) {
                }
            }
        }
        return out;
    }

    // ── Food ─────────────────────────────────────────────────────────────────

    /**
     * Fetch food from the marked cupboards and eat up to a level.
     *
     * The grub stocking round in reverse, and deliberately built from the same
     * parts: find the cupboards the mark authorises, walk up to each with a
     * clear run, open it, take what is there, eat.
     *
     * @param upTo energy to reach, as the meter reads it (1.0 is 10000%).
     */
    public static boolean eatFrom(Bot bot, Anchor store, String food, double upTo)
            throws InterruptedException {
        if (store == null) {
            bot.warn("no food marked — use the Bot Needs window.");
            return false;
        }
        bot.note = "fetching food";

        // Any container the mark covers, not the cupboard alone.
        //
        // Kept in step with the deposit side deliberately: a framework that can
        // put food into a crate and cannot take it back out is one that works
        // until somebody reorganises the larder, and then fails by walking to a
        // room full of food and reporting there is none.
        List<Gob> cups = Containers.storesNear(bot.gui, store);
        if (cups.isEmpty()) {
            if (!bot.at(store)) bot.goTo(store);
            bot.wait.until(() -> !Containers.storesNear(bot.gui, store).isEmpty(), 3_000);
            cups = Containers.storesNear(bot.gui, store);
        }
        if (cups.isEmpty()) {
            bot.fail("no containers in the marked food area " + name(store) + ".");
            return false;
        }
        Gobs.byDistance(cups, bot.here());

        for (Gob cup : cups) {
            bot.check();
            if (bot.vitals.energy() >= upTo) return true;

            if (!bot.walkBeside(cup)) continue;
            int open = bot.boxes.openCount("Cupboard");
            bot.act.rightClick(cup);
            if (!bot.wait.until(() -> bot.boxes.openCount("Cupboard") > open)) continue;

            // Eat it where it sits.
            //
            // Moving it into the pack first is a step that buys nothing and
            // costs a pack slot, a transfer to confirm, and leftovers to put
            // back. An item in an open cupboard raises the same flower menu as
            // one in the inventory, so eating out of the cupboard is the whole
            // errand.
            // One out, eaten, then the next.
            //
            // Eating it where it sits does not work: iact on an item inside a
            // container is a transfer, not an interaction, so no flower menu
            // ever appears — which is why the first version "took food out of
            // the cupboard" and this one opened the cupboard and did nothing.
            // Both were the same message being sent.
            //
            // So it does have to come out. What it does not have to do is come
            // out in bulk: take one, eat it, take the next. Nothing accumulates
            // in the pack, and a full stomach leaves the cupboard as it was.
            boolean ate = false;
            while (bot.vitals.energy() < upTo && !bot.stopping()) {
                bot.check();
                WItem inCup = null;
                for (Inventory inv : bot.inv.foreign()) {
                    try {
                        List<WItem> here = inv.getItemsPartial(food);
                        if (!here.isEmpty()) { inCup = here.get(0); break; }
                    } catch (RuntimeException e) {
                    }
                }
                if (inCup == null) break;                  // cupboard is out

                int had = bot.inv.count(food);
                inCup.item.wdgmsg("transfer", haven.Coord.z);
                if (!bot.wait.until(() -> bot.inv.count(food) > had, 2_000)) break;

                WItem mine = bot.inv.first(food);
                if (mine == null) break;
                double was = bot.vitals.energy();
                bot.wait.idle(bot.gui);
                if (!bot.act.pick(mine, bot.eatOption)) break;
                if (!bot.wait.until(() -> bot.vitals.energy() > was, 5_000)) break;
                ate = true;
                bot.status(String.format("Eating — energy %.0f%%.",
                                         bot.vitals.energy() * 10000));
            }
            if (!ate) continue;
            if (bot.vitals.energy() >= upTo) return true;
        }
        bot.warn("couldn't get energy up from the marked cupboards.");
        return false;
    }

    // ── Restocking ───────────────────────────────────────────────────────────

    /**
     * Take a shopping list out of the marked cupboards.
     *
     * The mirror of a deposit round, and it exists here rather than in a bot
     * because every long-running job eventually runs out of a consumable and
     * has to go and fetch more of it. What differs between jobs is the list,
     * which is the argument.
     *
     * <b>A mark is permission.</b> Only cupboards the mark authorises are
     * opened — the exact test, not the forgiving one used for finding
     * something to walk to. A container a tile outside the rectangle is a
     * container that was not marked, and taking from it is the bot deciding for
     * itself whose stores it may help itself to. It also fails in the direction
     * nobody notices: the neighbour's cupboard is quietly emptied and the first
     * anyone knows of it is that something is missing.
     *
     * @param want item name to how many are wanted in total, counted across
     *             everything the character carries — pack, creels, belt. The
     *             total is what matters; a bot that counts only its pack goes
     *             back for hooks it already has in a satchel.
     * @return how many items were actually taken.
     */
    public static int restock(Bot bot, Anchor store, java.util.Map<String, Integer> want)
            throws InterruptedException {
        if (store == null) {
            bot.warn("no restock area marked.");
            return 0;
        }
        if (want == null || want.isEmpty()) return 0;
        bot.note = "restocking";

        // Exact, because a mark is permission — see the note above. Widened to
        // every kind of container, for the same reason as eatFrom.
        List<Gob> cups = Containers.storesIn(bot.gui, store);
        if (cups.isEmpty()) {
            if (!bot.at(store)) bot.goTo(store);
            bot.wait.until(() -> !Containers.storesIn(bot.gui, store).isEmpty(), 3_000);
            cups = Containers.storesIn(bot.gui, store);
        }
        if (cups.isEmpty()) {
            bot.fail("no cupboards inside the marked area " + name(store)
                     + " — a cupboard just outside it is one that was not marked.");
            return 0;
        }
        Gobs.byDistance(cups, bot.here());

        int took = 0;
        for (Gob cup : cups) {
            bot.check();
            if (short_(bot, want).isEmpty()) break;
            if (!bot.walkBeside(cup)) {
                bot.warn("couldn't get a clear run at a marked cupboard — trying the next.");
                continue;
            }
            int open = bot.boxes.openCount("Cupboard");
            bot.act.rightClick(cup);
            if (!bot.wait.until(() -> bot.boxes.openCount("Cupboard") > open)) continue;

            for (java.util.Map.Entry<String, Integer> e : short_(bot, want).entrySet()) {
                bot.check();
                took += takeSome(bot, e.getKey(), e.getValue());
            }
        }

        java.util.Map<String, Integer> left = short_(bot, want);
        if (!left.isEmpty())
            bot.warn("still short " + left + " after the marked cupboards.");
        return took;
    }

    /** What is still needed, name to shortfall. */
    private static java.util.Map<String, Integer> short_(Bot bot,
                                                         java.util.Map<String, Integer> want) {
        java.util.Map<String, Integer> out = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, Integer> e : want.entrySet()) {
            int have = bot.inv.countEverywhere(e.getKey());
            int gap = e.getValue() - have;
            if (gap > 0) out.put(e.getKey(), gap);
        }
        return out;
    }

    /**
     * Move up to {@code want} of a named item out of any open container.
     *
     * One at a time, each confirmed, for the reason every transfer in this tree
     * is: sending N messages and checking the total once cannot tell "the
     * second is still in flight" from "the second never happened", so a partial
     * result reads as a complete one and the trip home starts three hooks short.
     */
    private static int takeSome(Bot bot, String itemName, int want)
            throws InterruptedException {
        int moved = 0;
        for (int i = 0; i < want; i++) {
            bot.check();
            WItem there = null;
            // Only from containers that are not ours. Taking "out of" our own
            // creel would move an item from the character to the character,
            // confirm nothing, and count as a take that never happened.
            for (Inventory inv : bot.inv.foreign()) {
                try {
                    List<WItem> here = inv.getItemsPartial(itemName);
                    if (!here.isEmpty()) { there = here.get(0); break; }
                } catch (RuntimeException e) {
                }
            }
            if (there == null) break;                  // none left in what is open
            int had = bot.inv.countEverywhere(itemName);
            there.item.wdgmsg("transfer", haven.Coord.z);
            if (!bot.wait.until(() -> bot.inv.countEverywhere(itemName) > had, 2_000)) break;
            moved += bot.inv.countEverywhere(itemName) - had;
        }
        return moved;
    }

    private static String name(Anchor a) {
        return (a == null) ? "-" : a.name;
    }
}
