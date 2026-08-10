package haven.automated;

import haven.*;
import haven.res.gfx.fx.cavewarn.Cavein;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static haven.MCache.tilesz;


/**
 * Minesweeper Mining Bot
 *
 * Mines a safe path toward a goal tile that may be thousands of tiles away.
 * Never mines a tile that has not been proven safe by one of two methods:
 *
 *   1. Mine-support coverage — any wall whose centre is within the radius of a
 *      ladder, minesupport, column, or minebeam is structurally supported and
 *      therefore safe to mine.  This is how the bot gets its first moves.
 *
 *   2. Minesweeper constraint solving — numbered cave-dust (Cavein) gobs give
 *      constraints of the form "among these unknown 8-neighbours, exactly N are
 *      mine-walls".  Rules 1/2/3 are applied until no further deductions can be
 *      made.
 *
 * IMPORTANT: the absence of a cave-dust gob tells us NOTHING — dust only
 * spawns on tiles adjacent to at least one mine-wall, and it despawns after a
 * configurable duration.  Only trust positive numbered gobs.
 *
 * Goal is set either by typing tile X/Y coordinates or by clicking the
 * "Click on Map" button and then left-clicking anywhere on the game world.
 * Walking uses gui.map.pfLeftClick, which routes around game-world objects.
 */
public class MinesweeperBot extends Window implements Runnable {

    // ── goal-pick intercept (read by MapView.mousedown) ───────────────────────
    /** Set to true by the "Click on Map" button; cleared by MapView after pick. */
    public static volatile boolean awaitingGoalPick = false;

    // ── fields ────────────────────────────────────────────────────────────────
    private final GameUI gui;
    private volatile boolean stop   = false;
    public volatile boolean active = false;

    private Coord  goalTile    = null;
    private Label     statusLabel;
    private Label     goalLabel;
    private Button    startBtn;
    private Button    pickBtn;
    private CheckBox  adjacentSafeChk;
    private TextEntry goalXEntry;
    private TextEntry goalYEntry;

    /** When checked: only the 8 tiles directly around the player are safe to mine.
     *  When unchecked: uses mine-support radius to determine safe walls. */
    private volatile boolean adjacentSafeOnly = true;

    // ── tile state constants ──────────────────────────────────────────────────
    public static final int UNKNOWN     = 0;   // wall, danger unknown
    public static final int OPEN        = 1;   // walkable cave floor
    public static final int SAFE_WALL   = 2;   // wall proven safe
    public static final int MINE_WALL   = 3;   // wall proven dangerous
    public static final int CONSTRAINED = 4;   // wall adjacent to a Cavein number, unresolved

    // ── knowledge base ────────────────────────────────────────────────────────
    /** Single source of truth for all tile states — ConcurrentHashMap so render thread reads safely. */
    public final Map<Coord, Integer> tileStates = new ConcurrentHashMap<>();

    /** Tiles that recently failed to mine — skipped by frontier selection until the timestamp expires. */
    private final Map<Coord, Long> mineFailCooldown = new ConcurrentHashMap<>();

    static final class Constraint {
        final Set<Coord> tiles;
        int mineCount;
        Constraint(Set<Coord> tiles, int mineCount) {
            this.tiles = new HashSet<>(tiles); this.mineCount = mineCount;
        }
        @Override public boolean equals(Object o) {
            if (!(o instanceof Constraint)) return false;
            Constraint c = (Constraint) o;
            return mineCount == c.mineCount && tiles.equals(c.tiles);
        }
        @Override public int hashCode() { return Objects.hash(tiles, mineCount); }
    }

    private final List<Constraint> kb = new ArrayList<>();

    // ── constructor ───────────────────────────────────────────────────────────
    public MinesweeperBot(GameUI gui) {
        super(UI.scale(500, 260), "Minesweeper Miner");
        this.gui = gui;

        // ── goal coordinate entry ──────────────────────────────────────────
        add(new Label("Goal tile  X:"), UI.scale(10, 15));
        goalXEntry = add(new TextEntry(UI.scale(70), "") {
            public void activate(String v) { parseGoal(); }
        }, UI.scale(90, 13));
        add(new Label("Y:"), UI.scale(170, 15));
        goalYEntry = add(new TextEntry(UI.scale(70), "") {
            public void activate(String v) { parseGoal(); }
        }, UI.scale(183, 13));

        // ── buttons row ────────────────────────────────────────────────────
        Widget prev = add(new Button(UI.scale(150), "Set Goal Here") {
            public void click() {
                awaitingGoalPick = false;
                if (pickBtn != null) pickBtn.change("Click on Map");
                Gob player = gui.map.player();
                if (player != null) fillGoalFields(player.rc.floor(tilesz));
            }
        }, UI.scale(10, 38));

        pickBtn = add(new Button(UI.scale(150), "Click on Map") {
            public void click() {
                awaitingGoalPick = !awaitingGoalPick;
                change(awaitingGoalPick ? "Waiting... (ESC)" : "Click on Map");
            }
        }, prev.pos("ur").adds(5, 0));

        adjacentSafeChk = add(new CheckBox("Adjacent-safe mode") {
            public void set(boolean val) {
                super.set(val);
                adjacentSafeOnly = val;
            }
        }, UI.scale(10, 62));
        adjacentSafeChk.set(adjacentSafeOnly);

        goalLabel   = add(new Label("Goal: not set"), UI.scale(10, 82));

        startBtn = add(new Button(UI.scale(80), "Start") {
            public void click() {
                parseGoal();
                if (goalTile == null) { setStatus("Set a valid goal first!"); return; }
                active = !active;
                change(active ? "Stop" : "Start");
                if (active) {
                    tileStates.clear();
                    kb.clear();
                    mineFailCooldown.clear();
                    if (adjacentSafeOnly) {
                        Gob p = gui.map.player();
                        if (p != null) {
                            MCache mc = gui.ui.sess.glob.map;
                            Coord pt = p.rc.floor(tilesz);
                            for (int dx = -1; dx <= 1; dx++)
                                for (int dy = -1; dy <= 1; dy++)
                                    if (dx != 0 || dy != 0) {
                                        Coord tc = pt.add(dx, dy);
                                        try {
                                            int id = mc.gettile(tc);
                                            Resource res = mc.tilesetr(id);
                                            if (id != 0 && res != null && res.name.startsWith("gfx/tiles/rocks/"))
                                                tileStates.put(tc, SAFE_WALL);
                                        } catch (Loading ignored) {}
                                    }
                        }
                    }
                    setStatus("Running...");
                } else {
                    setStatus("Stopped");
                }
            }
        }, UI.scale(10, 100));

        statusLabel = add(new Label("Status: idle"), UI.scale(10, 128));

        pack();
    }

    // ── called by MapView when the user clicks the game world during goal-pick mode ──
    public void receiveGoalCoord(Coord2d worldCoord) {
        awaitingGoalPick = false;
        if (pickBtn != null) pickBtn.change("Click on Map");
        fillGoalFields(worldCoord.floor(tilesz));
    }

    // ── called by minimap / map window clickloc handlers ──────────────────────
    // loc.tc from MiniMap is already the absolute world tile coord — no conversion needed.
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
        } catch (NumberFormatException e) {
            goalTile = null;
            goalLabel.settext("Goal: invalid");
        }
    }

    // ── public API ────────────────────────────────────────────────────────────
    public void stop() {
        stop            = true;
        active          = false;
        awaitingGoalPick = false;
        if (gui.minesweeperBotThread != null) {
            gui.minesweeperBotThread.interrupt();
            gui.minesweeperBotThread = null;
        }
        gui.minesweeperBot = null;
    }

    void setStatus(String text) {
        if (statusLabel != null) statusLabel.settext("Status: " + text);
    }

    // ── main loop ─────────────────────────────────────────────────────────────
    @Override
    public void run() {
        try {
            while (!stop) {
                if (!active || goalTile == null) { Thread.sleep(200); continue; }
                try {
                    runCycle();
                } catch (InterruptedException e) {
                    return;
                } catch (Exception e) {
                    setStatus("Error: " + e.getMessage());
                    active = false;
                    if (startBtn != null) startBtn.change("Start");
                }
                Thread.sleep(20);
            }
        } catch (InterruptedException ignored) {}
    }

    private void runCycle() throws InterruptedException {
        Gob player = gui.map.player();
        if (player == null) return;

        Coord playerTile = player.rc.floor(tilesz);

        if (playerTile.equals(goalTile)) {
            setStatus("Goal reached!");
            active = false;
            if (startBtn != null) startBtn.change("Start");
            return;
        }

        // If goal tile is proven dangerous (MINE_WALL) or constrained-unsolvable (CONSTRAINED),
        // there is no safe path — this is an impossible state, stop immediately.
        int goalState = getTileState(goalTile);
        if (goalState == MINE_WALL || goalState == CONSTRAINED) {
            setStatus("Goal blocked (orange/red) — impossible state, stopping");
            active = false;
            if (startBtn != null) startBtn.change("Start");
            return;
        }

        // 1. Scan MCache tiles + mark initial safe walls
        setStatus("Scanning...");
        scanTiles(player);

        // 2. Constraint inference until stable
        boolean changed;
        do { changed = runInference(); } while (changed);

        // 3. Compute all tiles the player can reach by walking right now
        Set<Coord> walkable = reachableOpen(playerTile);
        setStatus("Reachable: " + walkable.size() + " tiles, safe walls: " +
            tileStates.values().stream().filter(v -> v == SAFE_WALL).count());

        // 4. If goal is directly walkable, go there now.
        if (walkable.contains(goalTile)) {
            setStatus("Walking → goal " + goalTile.x + "," + goalTile.y);
            walkToTile(goalTile, 120000);
            return;
        }

        // 5. Mine the frontier SAFE_WALL most toward goal
        Coord frontier = findBestFrontierTile(playerTile, walkable);
        if (frontier != null) {
            int dist = (int) heuristic(frontier, goalTile);
            setStatus("Mining frontier @ " + frontier.x + "," + frontier.y + " dist=" + dist);
            mineWall(player, frontier, walkable);
            return;
        }

        setStatus("No provably safe frontier - halting");
        active = false;
        if (startBtn != null) startBtn.change("Start");
    }

    // ── world scanning ────────────────────────────────────────────────────────

    private void scanTiles(Gob player) {
        // CONSTRAINED is transient — re-derived each cycle. SAFE_WALL is sticky.
        tileStates.replaceAll((k, v) -> v == CONSTRAINED ? UNKNOWN : v);

        MCache mcache     = gui.ui.sess.glob.map;
        Coord  playerTile = player.rc.floor(tilesz);
        int    radius     = 20;

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                Coord tc = playerTile.add(dx, dy);
                try {
                    int      id  = mcache.gettile(tc);
                    Resource res = mcache.tilesetr(id);
                    if (res == null) continue;

                    if (res.name.startsWith("gfx/tiles/rocks/")) {
                        // Rock wall — preserve SAFE_WALL/MINE_WALL, set UNKNOWN for new tiles.
                        int existing = getTileState(tc);
                        if (existing != SAFE_WALL && existing != MINE_WALL)
                            tileStates.put(tc, UNKNOWN);
                    } else if (res.name.equals("gfx/tiles/cave")) {
                        // Cave tiles are not yet-revealed rock — track as UNKNOWN so they can
                        // later be reclassified once scanned as actual gfx/tiles/rocks/*.
                        int existing = getTileState(tc);
                        if (existing != SAFE_WALL && existing != MINE_WALL)
                            tileStates.put(tc, UNKNOWN);
                    } else {
                        // Mined floor tile — mark OPEN, but never remove SAFE_WALL (green is permanent).
                        int existing = getTileState(tc);
                        if (id != 0 && existing != SAFE_WALL && existing != MINE_WALL)
                            tileStates.put(tc, OPEN);
                    }
                } catch (Loading ignored) {}
            }
        }

        // ── Scan Cavein gobs, build KB, mark CONSTRAINED ─────────────────────
        kb.clear();
        OCache oc = gui.ui.sess.glob.oc;
        synchronized (oc) {
            for (Gob gob : oc) {
                try {
                    List<Gob.Overlay> snapshot;
                    synchronized (gob.ols) { snapshot = new ArrayList<>(gob.ols); }

                    for (Gob.Overlay ol : snapshot) {
                        if (!(ol.spr instanceof Cavein)) continue;

                        Cavein cavein  = (Cavein) ol.spr;
                        Coord  gobTile = gob.rc.floor(tilesz);
                        int    number  = cavein.number;

                        tileStates.put(gobTile, OPEN);

                        Set<Coord> unknownNb = new HashSet<>();
                        int        known     = 0;
                        for (Coord n : neighbors8(gobTile)) {
                            int s = getTileState(n);
                            if (s == MINE_WALL) {
                                known++;
                            } else if (s == UNKNOWN || s == CONSTRAINED) {
                                unknownNb.add(n);
                                tileStates.put(n, CONSTRAINED);
                            }
                            // SAFE_WALL: proven safe ≠ mine — skip
                        }
                        int remaining = number - known;
                        if (!unknownNb.isEmpty() && remaining >= 0) {
                            Constraint c = new Constraint(unknownNb, remaining);
                            if (!kb.contains(c)) kb.add(c);
                        }
                    }
                } catch (Exception ignored) {}
            }
        }

        // ── Loose rocks — mark 7x7 area around each as MINE_WALL ────────────────
        // gfx/terobjs/looserock spawns enemies if mined nearby; never mine within 3 tiles.
        synchronized (oc) {
            for (Gob gob : oc) {
                try {
                    Resource res = gob.getres();
                    if (res == null || !res.name.equals("gfx/terobjs/looserock")) continue;
                    Coord center = gob.rc.floor(tilesz);
                    for (int dx = -3; dx <= 3; dx++)
                        for (int dy = -3; dy <= 3; dy++) {
                            Coord tc = center.add(dx, dy);
                            if (getTileState(tc) != OPEN)
                                tileStates.put(tc, MINE_WALL);
                        }
                } catch (Loading ignored) {}
            }
        }

        // Support-covered tiles (non-adjacent-safe mode)
        if (!adjacentSafeOnly) {
            ArrayList<Gob> supports = AUtils.getAllSupports(gui);
            for (Map.Entry<Coord, Integer> e : tileStates.entrySet()) {
                if (e.getValue() == UNKNOWN && isSupportCovered(e.getKey(), supports))
                    e.setValue(SAFE_WALL);
            }
        }
    }

    /**
     * Returns true if the centre of wall tile {@code tc} falls within the
     * coverage radius of any mine-support gob.
     */
    private static boolean isSupportCovered(Coord tc, ArrayList<Gob> supports) {
        Coord2d wallCenter = new Coord2d(tc.x * 11.0 + 5.5, tc.y * 11.0 + 5.5);
        for (Gob s : supports) {
            try {
                String name = s.getres().name;
                double threshold;
                if (name.equals("gfx/terobjs/ladder") || name.equals("gfx/terobjs/minesupport"))
                    threshold = 100;
                else if (name.equals("gfx/terobjs/column"))
                    threshold = 125;
                else if (name.equals("gfx/terobjs/minebeam"))
                    threshold = 150;
                else continue;
                if (s.rc.dist(wallCenter) <= threshold) return true;
            } catch (Loading ignored) {}
        }
        return false;
    }

    // ── constraint inference ──────────────────────────────────────────────────

    private boolean runInference() {
        boolean changed = false;

        // Remove resolved tiles from each constraint.
        // MINE_WALL tiles are accounted-for mines: decrement mineCount and remove.
        // SAFE_WALL/OPEN tiles are non-mines: just remove them.
        // Keep UNKNOWN and CONSTRAINED (still unresolved candidates).
        for (Constraint c : kb) {
            Iterator<Coord> it = c.tiles.iterator();
            while (it.hasNext()) {
                int s = getTileState(it.next());
                if (s == MINE_WALL) { it.remove(); c.mineCount--; }
                else if (s != UNKNOWN && s != CONSTRAINED) { it.remove(); }
            }
        }

        Map<Coord, Integer> updates  = new HashMap<>();
        List<Constraint>    resolved = new ArrayList<>();

        for (Constraint c : kb) {
            if (c.tiles.isEmpty() || c.mineCount < 0 || c.mineCount > c.tiles.size()) {
                resolved.add(c); continue;
            }
            if (c.tiles.size() == c.mineCount) {   // Rule 1: every remaining tile is a mine
                for (Coord t : c.tiles) updates.put(t, MINE_WALL);
                resolved.add(c); changed = true;
            }
            // Rule 2 (mineCount==0 → all safe) is intentionally omitted:
            // constraint counts are unreliable enough that deducing SAFE from them
            // causes the bot to mine dangerous tiles. Safe tiles come only from
            // start bootstrap and no-dust expansion.
        }

        kb.removeAll(resolved);
        for (Map.Entry<Coord, Integer> e : updates.entrySet())
            tileStates.put(e.getKey(), e.getValue());

        // Rule 3: subset inference — mine-identification only
        Set<Constraint> derived = new HashSet<>();
        for (int i = 0; i < kb.size(); i++) {
            for (int j = 0; j < kb.size(); j++) {
                if (i == j) continue;
                Constraint c1 = kb.get(i), c2 = kb.get(j);
                if (c1.tiles.isEmpty() || c2.tiles.isEmpty()) continue;
                if (!c2.tiles.containsAll(c1.tiles))           continue;
                if (c1.tiles.size() >= c2.tiles.size())        continue;
                Set<Coord> diff      = new HashSet<>(c2.tiles);
                diff.removeAll(c1.tiles);
                int        diffMines = c2.mineCount - c1.mineCount;
                if (diffMines < 0 || diffMines > diff.size())  continue;
                if (diffMines == diff.size()) {
                    for (Coord t : diff) { int s = getTileState(t); if (s == UNKNOWN || s == CONSTRAINED) { tileStates.put(t, MINE_WALL); changed = true; } }
                } else if (diffMines > 0) {
                    derived.add(new Constraint(diff, diffMines));
                }
                // diffMines==0 branch removed: same reasoning as Rule 2 above
            }
        }
        for (Constraint nc : derived) if (!kb.contains(nc)) kb.add(nc);

        return changed;
    }

    // ── frontier search ───────────────────────────────────────────────────────

    /**
     * BFS over OPEN tiles only from start.
     * Returns all OPEN tiles reachable by walking (no wall traversal).
     */
    private Set<Coord> reachableOpen(Coord start) {
        Set<Coord>   visited = new HashSet<>();
        Queue<Coord> q       = new ArrayDeque<>();
        if (!isTileWalkable(start)) return visited;
        q.add(start); visited.add(start);
        while (!q.isEmpty()) {
            Coord cur = q.poll();
            // Don't BFS beyond a sane radius — prevents traversing the entire
            // mine/surface system when checking for frontier tiles.
            if (Math.abs(cur.x - start.x) > 200 || Math.abs(cur.y - start.y) > 200) continue;
            for (Coord nb : neighbors4(cur)) {
                if (visited.contains(nb) || !isTileWalkable(nb)) continue;
                visited.add(nb); q.add(nb);
            }
        }
        return visited;
    }

    /**
     * Finds the best SAFE_WALL tile to mine next.
     *
     * BFS from the goal through rock space (all non-walkable tiles: UNKNOWN, CONSTRAINED,
     * MINE_WALL, SAFE_WALL). This gives true mining distance — it passes through orange/red
     * tiles because they may have green tiles hidden behind them. The first SAFE_WALL tile
     * with a walkable 4-neighbor reached is the closest mineable tile toward the goal.
     *
     * Falls back to straight-line if goalTile itself is not in rock space (not yet scanned).
     */
    private Coord findBestFrontierTile(Coord playerTile, Set<Coord> walkable) {
        // BFS from goal outward through all non-walkable tiles (rock space).
        // This gives true mining distance — passes through UNKNOWN/CONSTRAINED/MINE_WALL
        // because any of those could have SAFE_WALL tiles behind them.
        // Only runs if goal is adjacent to or inside known rock space.
        // BFS through non-walkable (rock) space to find mining distance to goal.
        // Start from a proxy point 60 tiles ahead of the player toward the goal —
        // BFSing from the actual goal is too slow when it's thousands of tiles away.
        double dx = goalTile.x - playerTile.x, dy = goalTile.y - playerTile.y;
        double len = Math.sqrt(dx * dx + dy * dy);
        Coord bfsSeed;
        if (len < 1) {
            bfsSeed = goalTile;
        } else {
            double scale = Math.min(60.0 / len, 1.0); // clamp if goal is closer than 60 tiles
            bfsSeed = playerTile.add((int) Math.round(dx * scale), (int) Math.round(dy * scale));
        }

        Map<Coord, Integer> rockDist = new HashMap<>();
        Queue<Coord> bfsQ = new ArrayDeque<>();
        if (!walkable.contains(bfsSeed)) {
            rockDist.put(bfsSeed, 0);
            bfsQ.add(bfsSeed);
        } else {
            for (Coord nb : neighbors4(bfsSeed)) {
                if (!walkable.contains(nb)) {
                    rockDist.put(nb, 1);
                    bfsQ.add(nb);
                }
            }
        }
        while (!bfsQ.isEmpty()) {
            Coord cur = bfsQ.poll();
            int d = rockDist.get(cur);
            if (d > 300) continue;
            for (Coord nb : neighbors4(cur)) {
                if (rockDist.containsKey(nb) || walkable.contains(nb)) continue;
                rockDist.put(nb, d + 1);
                bfsQ.add(nb);
            }
        }

        Coord best = null;
        double bestScore = Double.MAX_VALUE;
        long now = System.currentTimeMillis();

        for (Map.Entry<Coord, Integer> e : tileStates.entrySet()) {
            if (e.getValue() != SAFE_WALL) continue;
            Coord candidate = e.getKey();
            if (walkable.contains(candidate)) continue;
            Long cd = mineFailCooldown.get(candidate);
            if (cd != null && now < cd) continue;

            boolean standable = false;
            for (Coord adj : neighbors4(candidate))
                if (walkable.contains(adj)) { standable = true; break; }
            if (!standable) continue;

            Integer rd = rockDist.get(candidate);
            // Fall back to straight-line if this candidate wasn't reached by BFS
            // (goal area not yet scanned, or candidate is in a disconnected rock pocket).
            double primaryDist = rd != null ? rd : heuristic(candidate, goalTile);

            boolean hasMineNeighbor = false;
            for (Coord n : neighbors8(candidate))
                if (getTileState(n) == MINE_WALL) { hasMineNeighbor = true; break; }

            double score = primaryDist * 10000
                         + (hasMineNeighbor ? 1000 : 0)
                         + heuristic(candidate, playerTile);
            if (score < bestScore) { bestScore = score; best = candidate; }
        }
        return best;
    }

    // ── action helpers ────────────────────────────────────────────────────────

    /** Finds the Mine pagina by display name. Returns null if not found. */
    private MenuGrid.Pagina findMinePagina() {
        try {
            for (MenuGrid.Pagina p : gui.menu.paginae) {
                try {
                    Resource r = p.res();
                    if (r == null) continue;
                    Resource.AButton act = r.flayer(Resource.action);
                    if (act != null && "Mine".equals(act.name)) return p;
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return null;
    }

    /** Right-clicks and chips any bumling boulder sitting on the given tile. */
    private Gob findBoulderAt(Coord tile) {
        OCache oc = gui.ui.sess.glob.oc;
        // Snapshot gobs immediately and release lock — never hold OCache lock across sleeps.
        List<Gob> snapshot = new ArrayList<>();
        synchronized (oc) { for (Gob g : oc) snapshot.add(g); }
        for (Gob gob : snapshot) {
            try {
                Resource res = gob.getres();
                if (res != null && res.name.startsWith("gfx/terobjs/bumlings/")
                        && gob.rc.floor(tilesz).equals(tile))
                    return gob;
            } catch (Loading ignored) {}
        }
        return null;
    }

    private void clearBoulderAt(Coord tile) throws InterruptedException {
        Gob boulder = findBoulderAt(tile);
        if (boulder == null) return;
        setStatus("Chipping boulder at " + tile.x + "," + tile.y);

        // Walk adjacent to boulder first so the right-click registers.
        walkToTile(tile, 8000);
        if (stop) return;

        // Right-click the boulder gob.
        gui.map.wdgmsg("click", Coord.z, boulder.rc.floor(OCache.posres), 3, 0, 0, (int) boulder.id, boulder.rc.floor(OCache.posres), 0, -1);

        // Wait for the FlowerMenu to appear, then choose first option.
        long fmDeadline = System.currentTimeMillis() + 3000;
        FlowerMenu fm = null;
        while (System.currentTimeMillis() < fmDeadline && !stop) {
            Thread.sleep(50);
            for (Widget w = gui.ui.root.child; w != null; w = w.next) {
                if (w instanceof FlowerMenu) { fm = (FlowerMenu) w; break; }
            }
            if (fm != null) break;
        }
        if (fm != null && fm.opts != null && fm.opts.length > 0) {
            fm.choose(fm.opts[0]);
        }

        // Wait up to 10s for the boulder to disappear.
        long deadline = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < deadline && !stop) {
            Thread.sleep(200);
            if (findBoulderAt(tile) == null) break;
        }
    }

    /** Returns the walkable tile adjacent (4-dir) to wallTile that is closest to the goal, or null. */
    private Coord findAdjacentFloor(Coord wallTile, Set<Coord> walkable) {
        Coord best = null;
        double bestDist = Double.MAX_VALUE;
        for (Coord nb : neighbors4(wallTile)) {
            if (!walkable.contains(nb)) continue;
            double d = heuristic(nb, goalTile);
            if (d < bestDist) { bestDist = d; best = nb; }
        }
        return best;
    }

    private void mineWall(Gob player, Coord wallTile, Set<Coord> walkable) throws InterruptedException {
        // Step 0: cancel any lingering mine cursor before walking.
        AUtils.rightClick(gui);
        Thread.sleep(80);

        // Step 1: find mine pagina
        MenuGrid.Pagina minePag = findMinePagina();
        if (minePag == null) {
            setStatus("Mine action not found");
            return;
        }

        // Step 2: find a floor tile adjacent to the wall to stand on
        Coord standTile = findAdjacentFloor(wallTile, walkable);
        if (standTile == null) {
            setStatus("No adjacent floor for " + wallTile.x + "," + wallTile.y);
            mineFailCooldown.put(wallTile, System.currentTimeMillis() + 5000);
            return;
        }

        // Step 3: chip any boulders blocking the stand tile or wallTile area, then walk.
        clearBoulderAt(standTile);
        clearBoulderAt(wallTile);

        setStatus("Walking to " + standTile.x + "," + standTile.y);
        walkToTile(standTile, 8000);
        if (stop) return;

        // Verify the player is adjacent to wallTile and can actually mine it.
        // We don't require the exact standTile — boulders may have redirected the path.
        Gob playerCheck = gui.map.player();
        if (playerCheck != null) {
            Coord arrived = playerCheck.rc.floor(tilesz);
            if (!neighbors4(wallTile).contains(arrived)) {
                // One more boulder-clearing attempt after failed walk, then retry.
                clearBoulderAt(standTile);
                clearBoulderAt(wallTile);
                walkToTile(standTile, 8000);
                if (stop) return;
                Gob recheck = gui.map.player();
                if (recheck == null || !neighbors4(wallTile).contains(recheck.rc.floor(tilesz))) {
                    setStatus("Not adjacent to wall, skipping");
                    mineFailCooldown.put(wallTile, System.currentTimeMillis() + 5000);
                    return;
                }
            }
        }

        // Step 4: activate mine mode — this causes the server to send uimsg("sel", true)
        // which creates the Selector in MapView, AND changes the cursor to mine.
        setStatus("Activating mine");
        minePag.button().use(new MenuGrid.Interaction());
        if (stop) return;

        // Step 5: wait for the Selector to be created (server entered selection mode),
        // then simulate mouse-down+up on the wall tile to fire the sel message properly.
        setStatus("Mining " + wallTile.x + "," + wallTile.y);
        boolean sent = gui.map.botMineSelectTile(wallTile, 3000);
        if (!sent) {
            setStatus("Mine selection timed out at " + wallTile.x + "," + wallTile.y);
            AUtils.rightClick(gui);
            mineFailCooldown.put(wallTile, System.currentTimeMillis() + 5000);
            return;
        }

        // Step 6: wait for pickan pose
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline && !stop) {
            Gob p = gui.map.player();
            if (p != null && p.getPoses().contains("pickan")) break;
            Thread.sleep(100);
        }

        Gob p2 = gui.map.player();
        if (p2 == null || !p2.getPoses().contains("pickan")) {
            setStatus("Mine failed at " + wallTile.x + "," + wallTile.y);
            AUtils.rightClick(gui);
            mineFailCooldown.put(wallTile, System.currentTimeMillis() + 5000);
            return;
        }

        setStatus("Mining in progress " + wallTile.x + "," + wallTile.y);
        // Wait for the progress bar to appear before waiting for it to finish.
        // Pickan pose starts before the server sends the progress bar, so waitProgBar
        // would return immediately if called right away.
        long barAppearDeadline = System.currentTimeMillis() + 5000;
        while (gui.prog == null && System.currentTimeMillis() < barAppearDeadline && !stop) {
            Thread.sleep(40);
        }
        AUtils.waitProgBar(gui);
        tileStates.put(wallTile, OPEN);

        // Dust appears within ~100ms if present; poll up to 300ms.
        long dustDeadline = System.currentTimeMillis() + 300;
        boolean dustFound = false;
        while (System.currentTimeMillis() < dustDeadline && !stop) {
            if (hasCaveinAt(wallTile)) { dustFound = true; break; }
            Thread.sleep(30);
        }

        if (!dustFound) {
            for (Coord n : neighbors8(wallTile)) {
                int existing = getTileState(n);
                if (existing == OPEN || existing == MINE_WALL) continue;
                tileStates.put(n, SAFE_WALL);
            }
        }

        // Deactivate mine mode.
        AUtils.rightClick(gui);
        long rcDeadline = System.currentTimeMillis() + 800;
        while (System.currentTimeMillis() < rcDeadline && !stop) {
            if (!gui.ui.checkCursorImage("gfx/hud/curs/mine")) break;
            Thread.sleep(30);
        }
    }

    /**
     * Walks to the centre of {@code tile} and waits until the pathfinder finishes.
     */
    private void walkToTile(Coord tile, long timeoutMs) throws InterruptedException {
        gui.map.pfLeftClick(tileCenterCoord(tile), null);
        Thread.sleep(200);
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline && !stop) {
            Thread pfthread = gui.map.pfthread;
            if (pfthread == null || !pfthread.isAlive()) break;
            Thread.sleep(100);
        }
    }

    // ── coordinate helpers ────────────────────────────────────────────────────

    private int getTileState(Coord tile) {
        return tileStates.getOrDefault(tile, UNKNOWN);
    }

    private boolean hasCaveinAt(Coord tile) {
        OCache oc = gui.ui.sess.glob.oc;
        synchronized (oc) {
            for (Gob gob : oc) {
                try {
                    if (!gob.rc.floor(tilesz).equals(tile)) continue;
                    List<Gob.Overlay> snapshot;
                    synchronized (gob.ols) { snapshot = new ArrayList<>(gob.ols); }
                    for (Gob.Overlay ol : snapshot)
                        if (ol.spr instanceof Cavein) return true;
                } catch (Exception ignored) {}
            }
        }
        return false;
    }

/** Ground-truth walkability — matches the pathfinder's own blocked-tile logic exactly. */
    private boolean isTileWalkable(Coord tc) {
        try {
            MCache mcache = gui.ui.sess.glob.map;
            int id = mcache.gettile(tc);
            if (id == 0) return false;
            Resource res = mcache.tilesetr(id);
            if (res == null) return false;
            String n = res.name;
            return !n.equals("gfx/tiles/deep")
                && !n.equals("gfx/tiles/nil")
                && !n.equals("gfx/tiles/cave")
                && !n.startsWith("gfx/tiles/rocks/");
        } catch (Loading e) {
            return false;
        }
    }

    private static Coord tileCenterCoord(Coord tc) {
        return new Coord(tc.x * 11 + 5, tc.y * 11 + 5);
    }

    private static double heuristic(Coord a, Coord b) {
        int dx = a.x - b.x, dy = a.y - b.y;
        return Math.sqrt(dx * dx + dy * dy);
    }

    private static List<Coord> neighbors4(Coord c) {
        return Arrays.asList(c.add(1,0), c.add(-1,0), c.add(0,1), c.add(0,-1));
    }

    private static List<Coord> neighbors8(Coord c) {
        List<Coord> list = new ArrayList<>(8);
        for (int dx = -1; dx <= 1; dx++)
            for (int dy = -1; dy <= 1; dy++)
                if (dx != 0 || dy != 0) list.add(c.add(dx, dy));
        return list;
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
        Utils.setprefc("wndc-minesweeperBotWindow", this.c);
        super.reqdestroy();
    }
}
