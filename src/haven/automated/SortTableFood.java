package haven.automated;

import haven.*;
import haven.resutil.FoodInfo;

import java.awt.Color;
import java.util.*;
import java.util.regex.*;

import static haven.Inventory.sqsz;

/**
 * Sorts food on the open Table into the optimal eating order.
 *
 * STRATEGY — two-phase cycle scheduler:
 *
 *   Phase 1 (safe items): among foods whose individual FEP ≤ remaining bar
 *   capacity, pick the highest-FEP non-conflicting items until the bar fills.
 *   These items are placed first in the cycle in FEP-descending order.
 *
 *   Phase 2 (completion): if Phase 1 couldn't quite reach cap, add the ONE
 *   smallest item whose FEP covers the remaining gap.  It goes LAST in the
 *   cycle — so the user eats safe fillers first, and the bar fills on the
 *   final item of the cycle.
 *
 *   "Big" items (individual FEP > neededFEP for the current cycle) are
 *   naturally deferred to later cycles where the bar is fresh, so they
 *   won't unexpectedly overshoot a partially-filled bar.
 *
 *   FEP overflow from one cycle carries into the next (matches the game).
 */
public class SortTableFood implements Runnable {
    private final GameUI gui;

    public SortTableFood(GameUI gui) {
        this.gui = gui;
    }

    @Override
    public void run() {
        try {
            sort();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ── Entry point ───────────────────────────────────────────────────────────

    private void sort() throws InterruptedException {
        if (gui.vhand != null) {
            if (gui.syslog != null) gui.syslog.append("Can't sort with occupied cursor!", Color.RED);
            return;
        }

        Inventory inv = findTableInventory();
        if (inv == null) {
            if (gui.syslog != null) gui.syslog.append("No Table window open.", Color.YELLOW);
            return;
        }

        List<WItem> items = inv.getAllItems();
        if (items.size() < 2) return;

        // ── Score all items, retrying Loading up to 4 s ───────────────────────
        double[]   scores    = new double[items.size()];
        FoodInfo[] foodInfos = new FoodInfo[items.size()];
        boolean[]  loaded    = new boolean[items.size()];
        Arrays.fill(scores, Double.MAX_VALUE);

        for (int attempt = 0; attempt < 20; attempt++) {
            boolean anyPending = false;
            for (int i = 0; i < items.size(); i++) {
                if (loaded[i]) continue;
                try {
                    List<ItemInfo> info = items.get(i).item.info();
                    FoodInfo fi = ItemInfo.find(FoodInfo.class, info);
                    foodInfos[i] = fi;
                    scores[i]    = computeEffectiveFep(items.get(i), fi);
                    loaded[i]    = true;
                } catch (Loading l) {
                    anyPending = true;
                }
            }
            if (!anyPending) break;
            Thread.sleep(200);
        }

        int foodCount = 0;
        for (double s : scores) if (s < Double.MAX_VALUE) foodCount++;
        if (gui.syslog != null)
            gui.syslog.append("Sorting " + items.size() + " items (" + foodCount + " food scored)...", Color.YELLOW);

        // ── Separate food from non-food ───────────────────────────────────────
        List<Integer> foodIdxs   = new ArrayList<>();
        List<Integer> noFoodIdxs = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            if (scores[i] < Double.MAX_VALUE) foodIdxs.add(i);
            else noFoodIdxs.add(i);
        }

        // ── Read current FEP bar state ────────────────────────────────────────
        double cap     = 100.0;
        double barFill = 0.0;
        BAttrWnd battr = (gui.chrwdg != null) ? gui.chrwdg.battr : null;
        if (battr != null && battr.feps != null) {
            cap = battr.feps.cap;
            for (BAttrWnd.FoodMeter.El el : battr.feps.els)
                barFill += el.a;
        }

        // ── Two-phase cycle scheduler ─────────────────────────────────────────
        foodIdxs.sort((a, b) -> Double.compare(scores[b], scores[a])); // FEP desc

        List<List<Integer>> rounds = new ArrayList<>();
        List<Integer> remaining = new ArrayList<>(foodIdxs);

        double neededFEP = (cap - barFill > 0) ? (cap - barFill) : cap;

        while (!remaining.isEmpty()) {
            List<Integer> phase1  = new ArrayList<>();
            int           p2idx   = -1;
            Set<Integer>  usedTypes = new HashSet<>();
            Set<Integer>  used    = new HashSet<>();
            double        accum   = 0;

            // Phase 1: safe items (individual FEP ≤ neededFEP), biggest first.
            for (int idx : remaining) {
                if (accum >= neededFEP) break;
                if (scores[idx] > neededFEP) continue;             // too big → defer
                Set<Integer> types = typesOf(foodInfos[idx]);
                if (hasConflict(types, usedTypes)) continue;
                phase1.add(idx);
                used.add(idx);
                usedTypes.addAll(types);
                accum += scores[idx];
            }

            // Phase 2: if still short, find the smallest non-conflicting item
            // that covers the remaining gap — placed last to fill bar on final bite.
            if (accum < neededFEP) {
                double gap = neededFEP - accum;
                double bestFep = Double.MAX_VALUE;
                for (int idx : remaining) {
                    if (used.contains(idx)) continue;
                    if (scores[idx] < gap) continue;
                    Set<Integer> types = typesOf(foodInfos[idx]);
                    if (hasConflict(types, usedTypes)) continue;
                    if (scores[idx] < bestFep) { bestFep = scores[idx]; p2idx = idx; }
                }
                if (p2idx >= 0) {
                    used.add(p2idx);
                    usedTypes.addAll(typesOf(foodInfos[p2idx]));
                    accum += scores[p2idx];
                }
            }

            if (phase1.isEmpty() && p2idx < 0) break;

            // Round order: Phase 1 items (FEP desc, already in order) then Phase 2 last.
            List<Integer> round = new ArrayList<>(phase1);
            if (p2idx >= 0) round.add(p2idx);
            rounds.add(round);
            remaining.removeAll(used);

            double overflow = Math.max(0, accum - neededFEP);
            neededFEP = (cap - overflow > 0) ? (cap - overflow) : cap;
        }

        // Flatten → final eating order
        List<Integer> sortedOrder = new ArrayList<>();
        for (List<Integer> round : rounds) sortedOrder.addAll(round);
        sortedOrder.addAll(noFoodIdxs);

        // ── Syslog cycle breakdown ────────────────────────────────────────────
        if (gui.syslog != null && !rounds.isEmpty()) {
            double logNeed = (cap - barFill > 0) ? (cap - barFill) : cap;
            for (int r = 0; r < rounds.size(); r++) {
                List<Integer> rnd = rounds.get(r);
                double accum = rnd.stream().mapToDouble(i -> scores[i]).sum();
                StringBuilder sb = new StringBuilder();
                sb.append("Cycle ").append(r + 1).append(" (").append(rnd.size())
                  .append(" items, ").append(String.format("%.1f/%.1f", accum, logNeed)).append("): ");
                for (int i = 0; i < Math.min(rnd.size(), 5); i++) {
                    int idx = rnd.get(i);
                    String name = "?";
                    try { name = items.get(idx).item.getname(); } catch (Exception ignored) {}
                    sb.append(name).append("(").append(String.format("%.1f", scores[idx])).append(") ");
                }
                if (rnd.size() > 5) sb.append("...");
                gui.syslog.append(sb.toString(), Color.CYAN);
                double ov = Math.max(0, accum - logNeed);
                logNeed = (cap - ov > 0) ? (cap - ov) : cap;
            }
        }

        // ── Assign row-major grid targets ─────────────────────────────────────
        Coord[] targets = new Coord[items.size()];
        boolean[][] grid = buildMaskGrid(inv);
        for (int rank = 0; rank < sortedOrder.size(); rank++) {
            int i = sortedOrder.get(rank);
            Coord sz = getGridSize(items.get(i));
            Coord t  = binPackFind(grid, sz, inv.isz.x, inv.isz.y);
            if (t != null) {
                markGrid(grid, t, sz, true);
                targets[i] = t;
            } else {
                targets[i] = getPos(items.get(i));
            }
        }

        executeMoves(inv, items, targets);

        if (gui.syslog != null) gui.syslog.append("Table food sorted.", Color.GREEN);
    }

    // ── Find table inventory ──────────────────────────────────────────────────

    private Inventory findTableInventory() {
        for (Window wnd : gui.getAllWindows()) {
            if (!"Table".equals(wnd.cap)) continue;
            Inventory largest = null;
            for (Widget c = wnd.child; c != null; c = c.next) {
                if (!(c instanceof Inventory) || c == gui.maininv) continue;
                Inventory inv = (Inventory) c;
                if (largest == null || inv.isz.x * inv.isz.y > largest.isz.x * largest.isz.y)
                    largest = inv;
            }
            if (largest != null) return largest;
        }
        return null;
    }

    // ── Satiation type helpers ────────────────────────────────────────────────

    private static Set<Integer> typesOf(FoodInfo fi) {
        Set<Integer> s = new HashSet<>();
        if (fi != null && fi.types != null)
            for (int t : fi.types) s.add(t);
        return s;
    }

    private static boolean hasConflict(Set<Integer> itemTypes, Set<Integer> usedTypes) {
        for (int t : itemTypes) if (usedTypes.contains(t)) return true;
        return false;
    }

    // ── FEP scoring ───────────────────────────────────────────────────────────

    /**
     * Effective FEP using the exact same formula as FoodInfo.tipimg:
     * raw × satiation(all types) × saltSatiation(if salted) × glut.gmod
     *                            × accountBonus × tableFoodEventBonus
     * Returns MAX_VALUE for non-food.
     */
    private double computeEffectiveFep(WItem wi, FoodInfo fi) {
        if (fi == null || fi.evs == null || fi.evs.length == 0) return Double.MAX_VALUE;
        double raw = 0;
        for (FoodInfo.Event ev : fi.evs) raw += ev.a;
        if (raw == 0) return Double.MAX_VALUE;

        double eff = 100.0;

        BAttrWnd battr = (gui.chrwdg != null) ? gui.chrwdg.battr : null;
        if (battr != null && battr.cons != null) {
            List<BAttrWnd.Constipations.El> els = battr.cons.els;
            for (int i = 0; i < els.size(); i++) {
                for (int type : fi.types) {
                    if (type == i) { eff *= (1.0 - els.get(i).a); break; }
                }
            }
            try {
                if (wi.item instanceof GItem && ((GItem) wi.item).isSalted()) {
                    for (BAttrWnd.Constipations.El el : els) {
                        try {
                            if (el.t.res.get().basename().equals("salt")) {
                                eff *= (1.0 - el.a); break;
                            }
                        } catch (Loading ignored) {}
                    }
                }
            } catch (Exception ignored) {}
        }

        if (battr != null && battr.glut != null) eff *= battr.glut.gmod;

        if (GameUI.subscribedAccount && GameUI.verifiedAccount) eff *= 1.5;
        else if (GameUI.subscribedAccount) eff *= 1.3;
        else if (GameUI.verifiedAccount)   eff *= 1.2;

        eff *= tableFoodEventBonus();
        return raw * (eff / 100.0);
    }

    private double tableFoodEventBonus() {
        for (Window wnd : gui.getAllWindows()) {
            if (!"Table".equals(wnd.cap)) continue;
            for (Widget wdg : wnd.children()) {
                if (wdg instanceof Label) {
                    String s = ((Label) wdg).texts;
                    if (s != null && s.startsWith("Food event bonus")) {
                        double n = extractNumber(s);
                        return n > 0.0 ? 1.0 + (n / 100.0) : 1.0;
                    }
                }
            }
        }
        return 1.0;
    }

    private static double extractNumber(String str) {
        Matcher m = Pattern.compile("\\d+(\\.\\d+)?").matcher(str);
        return m.find() ? Double.parseDouble(m.group()) : 0.0;
    }

    // ── Physical rearrangement ────────────────────────────────────────────────

    private void executeMoves(Inventory inv, List<WItem> items, Coord[] targets)
            throws InterruptedException {
        int total = items.size();

        Map<String, WItem> cellItem = new HashMap<>();
        Map<WItem, Coord>  wiPos    = new HashMap<>();
        for (WItem wi : items) {
            Coord p = getPos(wi);
            Coord s = getGridSize(wi);
            wiPos.put(wi, p);
            for (int dy = 0; dy < s.y; dy++)
                for (int dx = 0; dx < s.x; dx++)
                    cellItem.put(key(p.x + dx, p.y + dy), wi);
        }

        // Park one item in maininv when table is full (cycle-breaker needs a free cell)
        WItem parked   = null;
        Coord parkSpot = null;
        Coord parkTgt  = null;

        if (gui.maininv != null && !hasFreeCells(inv, cellItem)) {
            Inventory mainInv = gui.maininv;
            boolean[][] mainGrid = buildMaskGrid(mainInv);
            for (WItem wi : mainInv.getAllItems()) {
                Coord p = getPos(wi); Coord s = getGridSize(wi);
                markGrid(mainGrid, p, s, true);
            }
            for (int t = 0; t < total; t++) {
                if (targets[t] == null) continue;
                WItem wi = items.get(t);
                if (wiPos.get(wi).equals(targets[t])) continue;
                Coord sz   = getGridSize(wi);
                Coord spot = binPackFind(mainGrid, sz, mainInv.isz.x, mainInv.isz.y);
                if (spot == null) continue;
                markGrid(mainGrid, spot, sz, true);
                Coord src = wiPos.get(wi);
                for (int dy = 0; dy < sz.y; dy++)
                    for (int dx = 0; dx < sz.x; dx++)
                        cellItem.remove(key(src.x + dx, src.y + dy));
                wiPos.remove(wi);
                parked = wi; parkSpot = spot; parkTgt = targets[t];
                targets[t] = null;
                WItem actual = itemAt(inv, src);
                if (actual != null) {
                    actual.item.wdgmsg("take", Coord.z);
                    Thread.sleep(10);
                    mainInv.wdgmsg("drop", parkSpot);
                    Thread.sleep(150);
                }
                break;
            }
        }

        int maxIter = total * 3 + 10;
        for (int iter = 0; iter < maxIter; iter++) {

            boolean[] done = new boolean[total];
            Set<String> doneKeys = new HashSet<>();
            for (int t = 0; t < total; t++) {
                if (targets[t] == null) { done[t] = true; continue; }
                WItem wi = cellItem.get(key(targets[t].x, targets[t].y));
                if (wi != null && wi == items.get(t)) {
                    done[t] = true;
                    Coord pos = wiPos.get(wi);
                    if (pos != null) doneKeys.add(key(pos.x, pos.y));
                }
            }
            boolean allDone = true;
            for (boolean d : done) if (!d) { allDone = false; break; }
            if (allDone) break;

            boolean moved;
            do {
                moved = false;
                for (int t = 0; t < total; t++) {
                    if (done[t]) continue;
                    Coord tgt = targets[t];
                    Coord tsz = getGridSize(items.get(t));
                    boolean clear = true;
                    outer:
                    for (int dy = 0; dy < tsz.y; dy++)
                        for (int dx = 0; dx < tsz.x; dx++)
                            if (cellItem.containsKey(key(tgt.x + dx, tgt.y + dy)))
                            { clear = false; break outer; }
                    if (!clear) continue;

                    WItem toMove = items.get(t);
                    Coord src = wiPos.get(toMove);
                    if (src == null || doneKeys.contains(key(src.x, src.y))) continue;
                    Coord sz = getGridSize(toMove);
                    for (int dy = 0; dy < sz.y; dy++)
                        for (int dx = 0; dx < sz.x; dx++)
                            cellItem.remove(key(src.x + dx, src.y + dy));
                    wiPos.put(toMove, tgt);
                    for (int dy = 0; dy < sz.y; dy++)
                        for (int dx = 0; dx < sz.x; dx++)
                            cellItem.put(key(tgt.x + dx, tgt.y + dy), toMove);
                    done[t] = true;
                    doneKeys.add(key(tgt.x, tgt.y));
                    WItem actual = itemAt(inv, src);
                    if (actual == null) continue;
                    actual.item.wdgmsg("take", Coord.z);
                    Thread.sleep(8);
                    inv.wdgmsg("drop", tgt);
                    Thread.sleep(12);
                    moved = true;
                }
            } while (moved);

            allDone = true;
            for (boolean d : done) if (!d) { allDone = false; break; }
            if (allDone) break;

            Set<String> reserved = new HashSet<>();
            for (int t = 0; t < total; t++) {
                if (done[t] || targets[t] == null) continue;
                Coord tsz = getGridSize(items.get(t));
                for (int dy = 0; dy < tsz.y; dy++)
                    for (int dx = 0; dx < tsz.x; dx++)
                        reserved.add(key(targets[t].x + dx, targets[t].y + dy));
            }
            boolean cycleBreak = false;
            for (int t = 0; t < total && !cycleBreak; t++) {
                if (done[t] || targets[t] == null) continue;
                Coord tgt = targets[t];
                Coord tsz = getGridSize(items.get(t));
                Set<WItem> blockers = new HashSet<>();
                for (int dy = 0; dy < tsz.y; dy++)
                    for (int dx = 0; dx < tsz.x; dx++) {
                        WItem bl = cellItem.get(key(tgt.x + dx, tgt.y + dy));
                        if (bl != null) blockers.add(bl);
                    }
                for (WItem bl : blockers) {
                    Coord blSz  = getGridSize(bl);
                    Coord blSrc = wiPos.get(bl);
                    if (blSrc == null) continue;
                    Coord tmp = findFreeSpot(inv, cellItem, blSz, reserved);
                    if (tmp == null) tmp = findFreeSpot(inv, cellItem, blSz, Collections.emptySet());
                    if (tmp == null) continue;
                    for (int dy = 0; dy < blSz.y; dy++)
                        for (int dx = 0; dx < blSz.x; dx++)
                            cellItem.remove(key(blSrc.x + dx, blSrc.y + dy));
                    wiPos.put(bl, tmp);
                    for (int dy = 0; dy < blSz.y; dy++)
                        for (int dx = 0; dx < blSz.x; dx++)
                            cellItem.put(key(tmp.x + dx, tmp.y + dy), bl);
                    WItem actual = itemAt(inv, blSrc);
                    if (actual == null) continue;
                    actual.item.wdgmsg("take", Coord.z);
                    Thread.sleep(8);
                    inv.wdgmsg("drop", tmp);
                    Thread.sleep(50);
                    cycleBreak = true;
                    break;
                }
            }
            if (!cycleBreak) break;
        }

        if (parked != null && parkTgt != null && gui.maininv != null) {
            Thread.sleep(50);
            WItem found = itemAt(gui.maininv, parkSpot);
            if (found != null) {
                found.item.wdgmsg("take", Coord.z);
                Thread.sleep(10);
                inv.wdgmsg("drop", parkTgt);
                Thread.sleep(50);
            }
        }

        if (gui.vhand != null) {
            for (int y = 0; y < inv.isz.y; y++)
                for (int x = 0; x < inv.isz.x; x++) {
                    if (inv.sqmask != null && inv.sqmask[y * inv.isz.x + x]) continue;
                    if (itemAt(inv, new Coord(x, y)) == null) {
                        inv.wdgmsg("drop", new Coord(x, y));
                        return;
                    }
                }
        }
    }

    // ── Grid / inventory helpers ──────────────────────────────────────────────

    private static boolean hasFreeCells(Inventory inv, Map<String, WItem> cellItem) {
        for (int y = 0; y < inv.isz.y; y++)
            for (int x = 0; x < inv.isz.x; x++) {
                if (inv.sqmask != null && inv.sqmask[y * inv.isz.x + x]) continue;
                if (!cellItem.containsKey(key(x, y))) return true;
            }
        return false;
    }

    private static boolean[][] buildMaskGrid(Inventory inv) {
        boolean[][] g = new boolean[inv.isz.x][inv.isz.y];
        if (inv.sqmask != null)
            for (int y = 0; y < inv.isz.y; y++)
                for (int x = 0; x < inv.isz.x; x++)
                    if (inv.sqmask[y * inv.isz.x + x]) g[x][y] = true;
        return g;
    }

    private static Coord binPackFind(boolean[][] grid, Coord sz, int W, int H) {
        for (int y = 0; y <= H - sz.y; y++)
            for (int x = 0; x <= W - sz.x; x++) {
                boolean fits = true;
                outer:
                for (int dy = 0; dy < sz.y; dy++)
                    for (int dx = 0; dx < sz.x; dx++)
                        if (grid[x + dx][y + dy]) { fits = false; break outer; }
                if (fits) return new Coord(x, y);
            }
        return null;
    }

    private static void markGrid(boolean[][] grid, Coord pos, Coord sz, boolean val) {
        for (int dy = 0; dy < sz.y; dy++)
            for (int dx = 0; dx < sz.x; dx++)
                grid[pos.x + dx][pos.y + dy] = val;
    }

    private static Coord findFreeSpot(Inventory inv, Map<String, WItem> cellItem,
                                       Coord sz, Set<String> avoid) {
        for (int y = 0; y <= inv.isz.y - sz.y; y++) {
            outer:
            for (int x = 0; x <= inv.isz.x - sz.x; x++) {
                for (int dy = 0; dy < sz.y; dy++)
                    for (int dx = 0; dx < sz.x; dx++) {
                        String k = key(x + dx, y + dy);
                        if (cellItem.containsKey(k)) continue outer;
                        if (inv.sqmask != null && inv.sqmask[(y + dy) * inv.isz.x + (x + dx)]) continue outer;
                        if (avoid.contains(k)) continue outer;
                    }
                return new Coord(x, y);
            }
        }
        return null;
    }

    private static WItem itemAt(Inventory inv, Coord pos) {
        for (WItem wi : inv.getAllItems())
            if (getPos(wi).equals(pos)) return wi;
        return null;
    }

    private static Coord getPos(WItem wi) {
        return new Coord(wi.c.x / sqsz.x, wi.c.y / sqsz.y);
    }

    private static Coord getGridSize(WItem wi) {
        return new Coord(Math.max(1, wi.sz.x / sqsz.x), Math.max(1, wi.sz.y / sqsz.y));
    }

    private static String key(int x, int y) { return x + ":" + y; }
}
