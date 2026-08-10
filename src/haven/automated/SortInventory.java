package haven.automated;

import haven.*;
import java.util.*;
import static haven.Inventory.sqsz;

public class SortInventory implements Runnable {
    private final GameUI gui;
    private final Inventory inventory;

    private static final Set<String> METAL_CATS = new HashSet<>(Arrays.asList(
        "bar of any metal", "nugget of any metal", "ore"
    ));
    private static final Set<String> FOOD_CATS = new HashSet<>(Arrays.asList(
        "food", "ingredients"
    ));
    private static final Set<String> TEXTILE_CATS = new HashSet<>(Arrays.asList(
        "cloth", "feather", "fine feather", "finer plant fibre",
        "fishline", "string", "weavable grass", "wool"
    ));

    public SortInventory(GameUI gui, Inventory inventory) {
        this.gui = gui;
        this.inventory = inventory;
    }

    @Override
    public void run() {
        try {
            sortContainers(gui, Collections.singletonList(inventory));
        } catch (InterruptedException e) {
            gui.error("Sort interrupted");
        }
    }

    public static void sortAllContainers(GameUI gui) {
        new Thread(() -> {
            try {
                List<Inventory> containers = new ArrayList<>();
                int windowsSeen = 0, windowsSkippedNotVisibleOrType = 0;
                for (Widget w = gui.child; w != null; w = w.next) {
                    if (w instanceof Window) windowsSeen++;
                    if (!(w instanceof Window) || !w.visible) continue;
                    // Skip the player's own equipment/belt windows
                    if (w instanceof GItem.ContentsWindow && ((GItem.ContentsWindow) w).myOwnEquipory) continue;
                    if ("Table".equals(((Window) w).cap)) {
                        // For Table windows, only sort the main food grid (largest inventory).
                        // The special tableware/tablecloth slots are always smaller.
                        Inventory largest = null;
                        for (Widget c = w.child; c != null; c = c.next) {
                            Inventory inv = Inventory.fromWidget(c);
                            if (inv != null && inv != gui.maininv) {
                                if (largest == null || inv.isz.x * inv.isz.y > largest.isz.x * largest.isz.y)
                                    largest = inv;
                            }
                        }
                        if (largest != null) containers.add(largest);
                    } else {
                        for (Widget c = w.child; c != null; c = c.next) {
                            Inventory inv = Inventory.fromWidget(c);
                            if (inv != null && inv != gui.maininv)
                                containers.add(inv);
                        }
                    }
                }
                if (gui.syslog != null)
                    gui.syslog.append("[SortDebug] Window widgets seen: " + windowsSeen + ", containers found: " + containers.size(), java.awt.Color.CYAN);
                if (!containers.isEmpty())
                    sortContainers(gui, containers);
            } catch (InterruptedException e) {
                gui.error("Sort interrupted");
            } catch (Throwable t) {
                if (gui.syslog != null)
                    gui.syslog.append("[SortDebug] Error: " + t, java.awt.Color.RED);
                t.printStackTrace();
            }
        }).start();
    }

    // ─────────────────────────────────────────────────────────────────────────

    private static void sortContainers(GameUI gui, List<Inventory> containers) throws InterruptedException {
        if (gui.vhand != null) {
            gui.error("Can't sort with occupied cursor!");
            return;
        }

        int N = containers.size();
        Inventory mainInv = gui.maininv;
        // We can temporarily park large items in maininv only when it's not
        // one of the inventories being sorted.
        boolean canPark = mainInv != null && !containers.contains(mainInv);

        // ── Phase 1: Snapshot ─────────────────────────────────────────────────
        List<String>  iName   = new ArrayList<>();
        List<Integer> iInvIdx = new ArrayList<>();
        List<Coord>   iPos    = new ArrayList<>();
        List<Coord>   iSize   = new ArrayList<>();

        for (int ci = 0; ci < N; ci++) {
            for (WItem wi : containers.get(ci).getAllItems()) {
                iName.add(stripStack(wi.item.getname().toLowerCase()));
                iInvIdx.add(ci);
                iPos.add(getPos(wi));
                iSize.add(getGridSize(wi));
            }
        }

        int total = iName.size();
        if (gui.syslog != null) gui.syslog.append("Sorting " + total + " items...", java.awt.Color.YELLOW);
        if (total < 2) return;

        // ── Phase 2: Global sort order ────────────────────────────────────────
        // Pack large items first so they always get contiguous space; within the
        // same size tier, keep alphabetical (category → name) ordering.
        Integer[] order = new Integer[total];
        for (int i = 0; i < total; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> {
            int areaA = iSize.get(a).x * iSize.get(a).y;
            int areaB = iSize.get(b).x * iSize.get(b).y;
            // Primary: multi-cell items before 1×1 (keeps large items from fragmenting
            // space that 1×1 items could otherwise claim first)
            boolean multiA = areaA > 1, multiB = areaB > 1;
            if (multiA != multiB) return multiA ? -1 : 1;
            // Secondary: category (groups related items together, e.g. all hides)
            String ca = getSortCategory(iName.get(a));
            String cb = getSortCategory(iName.get(b));
            if (ca != null && cb != null) {
                int c = ca.compareTo(cb);
                if (c != 0) return c;
            } else if (ca != null) return -1;
            else if (cb != null) return 1;
            // Tertiary: name
            int c = sortKey(iName.get(a)).compareTo(sortKey(iName.get(b)));
            if (c != 0) return c;
            // Quaternary: larger first within same name group
            return Integer.compare(areaB, areaA);
        });

        // ── Phase 3: Assign targets via bin-packing ───────────────────────────
        Map<Inventory, boolean[][]> tGrids = new LinkedHashMap<>();
        for (Inventory inv : containers) {
            boolean[][] g = new boolean[inv.isz.x][inv.isz.y];
            if (inv.sqmask != null)
                for (int y = 0; y < inv.isz.y; y++)
                    for (int x = 0; x < inv.isz.x; x++)
                        if (inv.sqmask[y * inv.isz.x + x]) g[x][y] = true;
            tGrids.put(inv, g);
        }

        int[]   tgtCi   = new int[total];
        Coord[] tgtPos  = new Coord[total];
        String[] tgtName = new String[total];
        Coord[]  tgtSz   = new Coord[total];

        for (int rank = 0; rank < total; rank++) {
            int i = order[rank];
            Coord sz = iSize.get(i);
            boolean placed = false;
            for (int ci = 0; ci < N; ci++) {
                Inventory inv = containers.get(ci);
                boolean[][] g = tGrids.get(inv);
                Coord t = binPackFind(g, sz, inv.isz.x, inv.isz.y);
                if (t != null) {
                    markGrid(g, t, sz, true);
                    tgtCi[i] = ci; tgtPos[i] = t;
                    placed = true; break;
                }
            }
            if (!placed) { tgtCi[i] = iInvIdx.get(i); tgtPos[i] = iPos.get(i); }
            tgtName[i] = iName.get(i);
            tgtSz[i]   = iSize.get(i);
        }

        // Count free cells currently in containers so we know if parking is needed
        int freeCells;
        {
            int totalCapacity = 0;
            for (Inventory inv : containers) {
                int cap = inv.isz.x * inv.isz.y;
                if (inv.sqmask != null) for (boolean b : inv.sqmask) if (b) cap--;
                totalCapacity += cap;
            }
            int totalOccupied = 0;
            for (int i = 0; i < total; i++) totalOccupied += iSize.get(i).x * iSize.get(i).y;
            freeCells = totalCapacity - totalOccupied;
        }
        // Only park multi-cell items when the containers are completely full (0 free cells).
        // With even 1 free cell the cycle-breaker in Phase 4 can handle everything directly.
        boolean needParking = canPark && (freeCells == 0);

        // ── Phase 3b: Re-assign same-name items to minimise swaps ─────────────
        {
            Map<String, List<Integer>> byName = new LinkedHashMap<>();
            for (int i = 0; i < total; i++)
                byName.computeIfAbsent(iName.get(i), k -> new ArrayList<>()).add(i);

            for (List<Integer> group : byName.values()) {
                if (group.size() < 2) continue;
                int gsz = group.size();
                int[]   gci  = new int[gsz];
                Coord[] gpos = new Coord[gsz];
                for (int k = 0; k < gsz; k++) { gci[k] = tgtCi[group.get(k)]; gpos[k] = tgtPos[group.get(k)]; }
                boolean[] tUsed = new boolean[gsz];
                boolean[] iFixed = new boolean[gsz];
                for (int gi = 0; gi < gsz; gi++) {
                    int i = group.get(gi);
                    for (int ti = 0; ti < gsz; ti++) {
                        if (tUsed[ti]) continue;
                        if (iInvIdx.get(i) == gci[ti] && iPos.get(i).equals(gpos[ti])) {
                            tgtCi[i] = gci[ti]; tgtPos[i] = gpos[ti];
                            tUsed[ti] = true; iFixed[gi] = true; break;
                        }
                    }
                }
                int nxt = 0;
                for (int gi = 0; gi < gsz; gi++) {
                    if (iFixed[gi]) continue;
                    while (tUsed[nxt]) nxt++;
                    tgtCi[group.get(gi)] = gci[nxt]; tgtPos[group.get(gi)] = gpos[nxt];
                    tUsed[nxt++] = true;
                }
            }
        }

        // ── Phase 3c: Park multi-cell items in maininv to free swap space ─────
        // Moving a 2×3 item out of a container frees 6 cells — plenty of room
        // for 1×1 rearrangement.  Items are returned to their sorted targets in
        // Phase 5 after the 1×1 sort finishes.
        boolean[] parked = new boolean[total]; // true → this item was moved to maininv

        if (needParking) {
            // Build a cell map so we can look up WItems by their snapshot positions.
            Map<String, WItem> snapCell = new HashMap<>();
            for (int ci = 0; ci < N; ci++) {
                for (WItem wi : containers.get(ci).getAllItems()) {
                    Coord p = getPos(wi);
                    Coord s = getGridSize(wi);
                    for (int dy = 0; dy < s.y; dy++)
                        for (int dx = 0; dx < s.x; dx++)
                            snapCell.put(ci + ":" + (p.x+dx) + ":" + (p.y+dy), wi);
                }
            }

            // Build the current maininv occupancy grid.
            boolean[][] mainGrid = new boolean[mainInv.isz.x][mainInv.isz.y];
            if (mainInv.sqmask != null)
                for (int y = 0; y < mainInv.isz.y; y++)
                    for (int x = 0; x < mainInv.isz.x; x++)
                        if (mainInv.sqmask[y * mainInv.isz.x + x]) mainGrid[x][y] = true;
            for (WItem wi : mainInv.getAllItems()) {
                Coord p = getPos(wi); Coord s = getGridSize(wi);
                markGrid(mainGrid, p, s, true);
            }

            boolean anyParked = false;
            for (int i = 0; i < total; i++) {
                Coord sz = iSize.get(i);
                if (sz.x * sz.y <= 1) continue; // only multi-cell items
                WItem wi = snapCell.get(iInvIdx.get(i) + ":" + iPos.get(i).x + ":" + iPos.get(i).y);
                if (wi == null) continue;
                Coord spot = binPackFind(mainGrid, sz, mainInv.isz.x, mainInv.isz.y);
                if (spot == null) continue; // maininv has no room — leave in container
                markGrid(mainGrid, spot, sz, true);
                parked[i] = true;
                anyParked = true;
                wi.item.wdgmsg("take", Coord.z);
                Thread.sleep(10);
                mainInv.wdgmsg("drop", spot);
                Thread.sleep(15);
            }
            if (anyParked) Thread.sleep(100); // let server settle before sorting
        }

        // ── Phase 4: Execute — sort 1×1 items (parked slots skipped) ─────────
        // Read server state ONCE, then trust the local maps for every subsequent
        // iteration.  Re-reading after every move caused back-and-forth: after a
        // cycle-break (take+8ms+drop+12ms = 20ms) the server hasn't confirmed the
        // drop yet (~33ms tick), so the item appears still at its old position and
        // the cycle-break fires again on the same item.

        Map<String, WItem>  cellItem = new HashMap<>();
        Map<WItem, Integer> wiCi     = new HashMap<>();
        Map<WItem, Coord>   wiPos    = new HashMap<>();

        for (int ci = 0; ci < N; ci++) {
            for (WItem wi : containers.get(ci).getAllItems()) {
                Coord p = getPos(wi);
                Coord s = getGridSize(wi);
                wiCi.put(wi, ci);
                wiPos.put(wi, p);
                for (int dy = 0; dy < s.y; dy++)
                    for (int dx = 0; dx < s.x; dx++)
                        cellItem.put(ci + ":" + (p.x+dx) + ":" + (p.y+dy), wi);
            }
        }

        // Worst case: N items in N/2 independent 2-cycles → N/2 cycle-breaks + N moves.
        int maxIter = total * 3 + 10;

        for (int iter = 0; iter < maxIter; iter++) {

            // Which slots already have the right item?
            // Parked slots are treated as done for this phase — they'll be placed in phase 5.
            boolean[] slotDone = new boolean[total];
            Set<String> doneKeys = new HashSet<>();
            for (int t = 0; t < total; t++) {
                if (parked[t]) { slotDone[t] = true; continue; }
                WItem wi = cellItem.get(tgtCi[t] + ":" + tgtPos[t].x + ":" + tgtPos[t].y);
                if (wi != null && stripStack(wi.item.getname().toLowerCase()).equals(tgtName[t])) {
                    slotDone[t] = true;
                    doneKeys.add(wiCi.get(wi) + ":" + wiPos.get(wi).x + ":" + wiPos.get(wi).y);
                }
            }

            boolean allDone = true;
            for (boolean d : slotDone) if (!d) { allDone = false; break; }
            if (allDone) break;

            // Inner loop: drain all direct moves (target area is clear → item goes straight
            // there) before re-syncing with the server.  This avoids a full getAllItems()
            // re-read for every single move, which was the main bottleneck.
            boolean madeMove;
            do {
                madeMove = false;
                for (int t = 0; t < total; t++) {
                    if (slotDone[t]) continue;

                    // Check ALL cells of the target area are clear
                    boolean targetClear = true;
                    Coord tSz = tgtSz[t];
                    outer2:
                    for (int dy2 = 0; dy2 < tSz.y; dy2++)
                        for (int dx2 = 0; dx2 < tSz.x; dx2++)
                            if (cellItem.containsKey(tgtCi[t] + ":" + (tgtPos[t].x+dx2) + ":" + (tgtPos[t].y+dy2)))
                                { targetClear = false; break outer2; }
                    if (!targetClear) continue;

                    // Find an item of the right name not already in a done slot
                    WItem toMove = null;
                    for (Map.Entry<WItem, Coord> e : wiPos.entrySet()) {
                        WItem wi = e.getKey();
                        String wKey = wiCi.get(wi) + ":" + e.getValue().x + ":" + e.getValue().y;
                        if (doneKeys.contains(wKey)) continue;
                        if (stripStack(wi.item.getname().toLowerCase()).equals(tgtName[t])) {
                            toMove = wi; break;
                        }
                    }
                    if (toMove == null) continue;

                    int srcCi   = wiCi.get(toMove);
                    Coord srcPt = wiPos.get(toMove);
                    Coord sz    = getGridSize(toMove);

                    for (int dy = 0; dy < sz.y; dy++)
                        for (int dx = 0; dx < sz.x; dx++)
                            cellItem.remove(srcCi + ":" + (srcPt.x+dx) + ":" + (srcPt.y+dy));
                    wiPos.put(toMove, tgtPos[t]);
                    wiCi.put(toMove, tgtCi[t]);
                    for (int dy = 0; dy < sz.y; dy++)
                        for (int dx = 0; dx < sz.x; dx++)
                            cellItem.put(tgtCi[t] + ":" + (tgtPos[t].x+dx) + ":" + (tgtPos[t].y+dy), toMove);

                    slotDone[t] = true;
                    doneKeys.add(tgtCi[t] + ":" + tgtPos[t].x + ":" + tgtPos[t].y);

                    WItem actualToMove = itemAt(containers.get(srcCi), srcPt);
                    if (actualToMove == null) continue;
                    actualToMove.item.wdgmsg("take", Coord.z);
                    Thread.sleep(8);
                    containers.get(tgtCi[t]).wdgmsg("drop", tgtPos[t]);
                    Thread.sleep(12);

                    madeMove = true;
                }
            } while (madeMove);

            // Re-check done state after inner loop
            allDone = true;
            for (boolean d : slotDone) if (!d) { allDone = false; break; }
            if (allDone) break;

            // ── Cycle break ────────────────────────────────────────────────────
            Set<String> reserved = new HashSet<>();
            for (int t = 0; t < total; t++) {
                if (slotDone[t]) continue;
                Coord tsz = tgtSz[t];
                for (int dy = 0; dy < tsz.y; dy++)
                    for (int dx = 0; dx < tsz.x; dx++)
                        reserved.add(tgtCi[t] + ":" + (tgtPos[t].x+dx) + ":" + (tgtPos[t].y+dy));
            }

            WItem blocker  = null;
            Coord bSz      = null;
            Coord tempPos  = null;
            int   tempCi   = -1;

            int bestArea = Integer.MAX_VALUE;
            for (int t = 0; t < total; t++) {
                if (slotDone[t]) continue;
                Coord tSz = tgtSz[t];
                Set<WItem> blockersForSlot = new HashSet<>();
                for (int dy2 = 0; dy2 < tSz.y; dy2++)
                    for (int dx2 = 0; dx2 < tSz.x; dx2++) {
                        WItem bl = cellItem.get(tgtCi[t] + ":" + (tgtPos[t].x+dx2) + ":" + (tgtPos[t].y+dy2));
                        if (bl != null) blockersForSlot.add(bl);
                    }
                for (WItem bl : blockersForSlot) {
                    Coord blSz = getGridSize(bl);
                    int area = blSz.x * blSz.y;
                    if (area >= bestArea) continue;
                    Coord tp = findFreeSpot(containers, cellItem, blSz, N, reserved);
                    if (tp == null) tp = findFreeSpot(containers, cellItem, blSz, N, Collections.emptySet());
                    if (tp != null) {
                        blocker = bl; bSz = blSz;
                        tempCi = tp.x >> 16; tempPos = new Coord(tp.x & 0xFFFF, tp.y);
                        bestArea = area;
                    }
                }
            }
            if (blocker == null) {
                // Deadlock: try moving any 1×1 item to a neutral free spot
                boolean unstuck = false;
                for (Map.Entry<WItem, Coord> e : wiPos.entrySet()) {
                    WItem wi = e.getKey();
                    Coord wSz = getGridSize(wi);
                    if (wSz.x != 1 || wSz.y != 1) continue;
                    Coord tp = findFreeSpot(containers, cellItem, wSz, N, reserved);
                    if (tp == null) continue;
                    int uCi = tp.x >> 16; Coord uPos = new Coord(tp.x & 0xFFFF, tp.y);
                    int wCi = wiCi.get(wi); Coord wPos = e.getValue();
                    WItem actualUnstuck = itemAt(containers.get(wCi), wPos);
                    if (actualUnstuck == null) continue;
                    cellItem.remove(wCi + ":" + wPos.x + ":" + wPos.y);
                    wiPos.put(wi, uPos); wiCi.put(wi, uCi);
                    cellItem.put(uCi + ":" + uPos.x + ":" + uPos.y, wi);
                    actualUnstuck.item.wdgmsg("take", Coord.z);
                    Thread.sleep(8);
                    containers.get(uCi).wdgmsg("drop", uPos);
                    Thread.sleep(50); // let this move settle before next iteration
                    unstuck = true; break;
                }
                if (!unstuck) break;
                continue;
            }

            int bSrcCi   = wiCi.get(blocker);
            Coord bSrcPos = wiPos.get(blocker);
            for (int dy = 0; dy < bSz.y; dy++)
                for (int dx = 0; dx < bSz.x; dx++)
                    cellItem.remove(bSrcCi + ":" + (bSrcPos.x+dx) + ":" + (bSrcPos.y+dy));
            wiPos.put(blocker, tempPos); wiCi.put(blocker, tempCi);
            for (int dy = 0; dy < bSz.y; dy++)
                for (int dx = 0; dx < bSz.x; dx++)
                    cellItem.put(tempCi + ":" + (tempPos.x+dx) + ":" + (tempPos.y+dy), blocker);

            WItem actualBlocker = itemAt(containers.get(bSrcCi), bSrcPos);
            if (actualBlocker == null) continue;
            actualBlocker.item.wdgmsg("take", Coord.z);
            Thread.sleep(8);
            containers.get(tempCi).wdgmsg("drop", tempPos);
            Thread.sleep(50); // let this move settle before next iteration
        }

        // ── Phase 5: Return parked items to their sorted targets ──────────────
        if (needParking) {
            for (int i = 0; i < total; i++) {
                if (!parked[i]) continue;
                // Find the item in maininv by name + size
                WItem found = null;
                for (WItem wi : mainInv.getAllItems()) {
                    if (getGridSize(wi).equals(tgtSz[i]) &&
                            stripStack(wi.item.getname().toLowerCase()).equals(tgtName[i])) {
                        found = wi; break;
                    }
                }
                if (found == null) continue;
                found.item.wdgmsg("take", Coord.z);
                Thread.sleep(10);
                containers.get(tgtCi[i]).wdgmsg("drop", tgtPos[i]);
                Thread.sleep(15);
            }
        }

        // Safety: drop anything left on cursor
        if (gui.vhand != null) {
            outer:
            for (Inventory inv : containers) {
                for (int y = 0; y < inv.isz.y; y++) {
                    for (int x = 0; x < inv.isz.x; x++) {
                        if (inv.sqmask != null && inv.sqmask[y * inv.isz.x + x]) continue;
                        if (itemAt(inv, new Coord(x, y)) == null) {
                            inv.wdgmsg("drop", new Coord(x, y));
                            break outer;
                        }
                    }
                }
            }
        }
    }

    // ── Make-room ─────────────────────────────────────────────────────────────

    /**
     * Compact the given inventory so the currently-held cursor item can fit.
     * Items are packed toward the top-left in row-major order, consolidating
     * free space at the bottom.  The held item is then dropped automatically.
     *
     * Execution is safe without cycle-breaking because compaction only moves
     * items "left/up" in row-major order: when we process target T (row-major),
     * T is guaranteed empty — either it was free originally, or its previous
     * occupant already moved to an earlier target.
     */
    public static void makeRoom(GameUI gui, Inventory inv) {
        new Thread(() -> {
            try {
                doMakeRoom(gui, inv);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "makeRoom").start();
    }

    private static void doMakeRoom(GameUI gui, Inventory inv) throws InterruptedException {
        WItem held = gui.vhand;
        if (held == null) return;

        Coord needed = getGridSize(held);
        if (gui.syslog != null)
            gui.syslog.append("Making room for " + needed.x + "\u00d7" + needed.y + "...", java.awt.Color.YELLOW);

        List<WItem> items = new ArrayList<>(inv.getAllItems());

        // Build current occupancy grid
        boolean[][] grid = buildMaskGrid(inv);
        for (WItem wi : items) markGrid(grid, getPos(wi), getGridSize(wi), true);

        // Already has a free slot of the right size — just drop there
        Coord dropSpot = binPackFind(grid, needed, inv.isz.x, inv.isz.y);
        if (dropSpot != null) {
            inv.wdgmsg("drop", dropSpot);
            return;
        }

        // Sort items by current position (row-major) — this is the compaction order
        items.sort((a, b) -> {
            Coord pa = getPos(a), pb = getPos(b);
            return pa.y != pb.y ? Integer.compare(pa.y, pb.y) : Integer.compare(pa.x, pb.x);
        });

        // Bin-pack items in that order to compute compacted targets
        boolean[][] tgtGrid = buildMaskGrid(inv);
        Coord[] targets = new Coord[items.size()];
        for (int i = 0; i < items.size(); i++) {
            Coord sz = getGridSize(items.get(i));
            Coord t = binPackFind(tgtGrid, sz, inv.isz.x, inv.isz.y);
            if (t == null) continue;
            markGrid(tgtGrid, t, sz, true);
            targets[i] = t;
        }

        // Verify the compacted layout has room for the held item
        dropSpot = binPackFind(tgtGrid, needed, inv.isz.x, inv.isz.y);
        if (dropSpot == null) return; // not enough total space even when fully compacted

        // Sort indices by target position (row-major) for safe execution order
        Integer[] order = new Integer[items.size()];
        for (int i = 0; i < items.size(); i++) order[i] = i;
        Arrays.sort(order, (a, b) -> {
            Coord ta = targets[a], tb = targets[b];
            if (ta == null && tb == null) return 0;
            if (ta == null) return 1;
            if (tb == null) return -1;
            return ta.y != tb.y ? Integer.compare(ta.y, tb.y) : Integer.compare(ta.x, tb.x);
        });

        // Execute — target is always empty when processed (compaction invariant)
        for (int idx : order) {
            Coord target = targets[idx];
            if (target == null) continue;
            WItem wi = items.get(idx);
            if (getPos(wi).equals(target)) continue; // already in place
            wi.item.wdgmsg("take", Coord.z);
            Thread.sleep(8);
            inv.wdgmsg("drop", target);
            Thread.sleep(12);
        }

        // Drop the held item into the freed area
        Thread.sleep(50);
        if (gui.vhand != null)
            inv.wdgmsg("drop", dropSpot);
    }

    /** Grid pre-filled with only the inventory's masked (blocked) cells. */
    private static boolean[][] buildMaskGrid(Inventory inv) {
        boolean[][] g = new boolean[inv.isz.x][inv.isz.y];
        if (inv.sqmask != null)
            for (int y = 0; y < inv.isz.y; y++)
                for (int x = 0; x < inv.isz.x; x++)
                    if (inv.sqmask[y * inv.isz.x + x]) g[x][y] = true;
        return g;
    }

    /**
     * Find a free spot for an item of size sz across all containers.
     * Returns a Coord with ci packed into the high 16 bits of x, or null.
     */
    private static Coord findFreeSpot(List<Inventory> containers,
                                       Map<String, WItem> cellItem,
                                       Coord sz, int N,
                                       Set<String> avoid) {
        for (int ci = 0; ci < N; ci++) {
            Inventory inv = containers.get(ci);
            for (int y = 0; y <= inv.isz.y - sz.y; y++) {
                outer:
                for (int x = 0; x <= inv.isz.x - sz.x; x++) {
                    for (int dy = 0; dy < sz.y; dy++) {
                        for (int dx = 0; dx < sz.x; dx++) {
                            String k = ci + ":" + (x+dx) + ":" + (y+dy);
                            if (cellItem.containsKey(k)) continue outer;
                            if (inv.sqmask != null && inv.sqmask[(y+dy)*inv.isz.x+(x+dx)]) continue outer;
                            if (avoid.contains(k)) continue outer;
                        }
                    }
                    return new Coord((ci << 16) | x, y);
                }
            }
        }
        return null;
    }

    // ── Item lookup ───────────────────────────────────────────────────────────

    private static WItem itemAt(Inventory inv, Coord pos) {
        for (WItem wi : inv.getAllItems())
            if (getPos(wi).equals(pos)) return wi;
        return null;
    }

    // ── Sort key helpers ──────────────────────────────────────────────────────

    private static String getSortCategory(String n) {
        boolean isMetal = false, isFood = false, isTextile = false;
        for (Map.Entry<String, Set<String>> e : ItemGenerics.GENERICS.entrySet()) {
            if (!e.getValue().contains(n)) continue;
            String cat = e.getKey();
            if (METAL_CATS.contains(cat))        isMetal   = true;
            else if (FOOD_CATS.contains(cat))    isFood    = true;
            else if (TEXTILE_CATS.contains(cat)) isTextile = true;
        }
        if (isMetal)   return "metal";
        if (isFood)    return "food";
        if (isTextile) return "textile";
        return ItemGenerics.getCategoryForSort(n);
    }

    private static Coord binPackFind(boolean[][] grid, Coord sz, int W, int H) {
        for (int y = 0; y <= H - sz.y; y++) {
            for (int x = 0; x <= W - sz.x; x++) {
                boolean fits = true;
                outer:
                for (int dy = 0; dy < sz.y; dy++)
                    for (int dx = 0; dx < sz.x; dx++)
                        if (grid[x+dx][y+dy]) { fits = false; break outer; }
                if (fits) return new Coord(x, y);
            }
        }
        return null;
    }

    private static void markGrid(boolean[][] grid, Coord pos, Coord sz, boolean val) {
        for (int dy = 0; dy < sz.y; dy++)
            for (int dx = 0; dx < sz.x; dx++)
                grid[pos.x+dx][pos.y+dy] = val;
    }

    private static Coord getPos(WItem wi) {
        return new Coord(wi.c.x / sqsz.x, wi.c.y / sqsz.y);
    }

    private static Coord getGridSize(WItem wi) {
        return new Coord(Math.max(1, wi.sz.x / sqsz.x), Math.max(1, wi.sz.y / sqsz.y));
    }

    private static String stripStack(String name) {
        return name.endsWith(ItemGenerics.STACK_SUFFIX)
            ? name.substring(0, name.length() - ItemGenerics.STACK_SUFFIX.length())
            : name;
    }

    private static String sortKey(String lower) {
        if (lower.startsWith("seeds of ")) return lower.substring(9);
        return lower;
    }
}
