package haven.automated.areas;

import haven.*;
import haven.automated.helpers.AreaSelectCallback;

import java.awt.Color;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Owns all marked bot areas: persistence, grid resolution, world overlays,
 * and the mouse area-selection flow. One instance per GameUI.
 */
public class BotAreaManager {
    /** Prevent an accidental screen-spanning drag from invalidating thousands
     *  of map meshes and appearing to freeze the whole client. */
    private static final int MAX_AREA_TILES = 128;
    private final GameUI gui;
    private final List<MarkedArea> areas = new ArrayList<>();
    public boolean overlaysVisible = true;
    private double resolveTimer = 0;

    /** Set while a mouse selection is pending: the area type/name to create. */
    private MarkedArea.Type pendingType = null;
    private String pendingName = null;
    private Consumer<MarkedArea> pendingDone = null;

    // ── DangerM: mouse-tracked live hazard (simulates a walking animal) ────────
    // While active, the mouse cursor's ground position is sampled on a timer
    // and fed to BotWalker as a live hazard, and drawn as a small live marker —
    // move the mouse around to test the avoidance/hold-and-wait logic without
    // needing a real animal to cooperate.
    private static final double DANGER_M_SAMPLE_INTERVAL = 0.15; // ~6-7Hz; GPU pick isn't free
    private static final int DANGER_M_BOX_TILES = 1;
    private volatile boolean dangerMActive = false;
    private volatile Coord2d dangerMPos = null;
    private double dangerMSampleTimer = 0;
    private MCache.RectOverlay dangerMOl = null;
    private final MCache.OverlayInfo dangerMInfo = MarkedArea.makeInfo(
        new Color(MarkedArea.Type.DANGER.color.getRed(), MarkedArea.Type.DANGER.color.getGreen(),
                  MarkedArea.Type.DANGER.color.getBlue(), 200));

    // ── Portal-crossing memory ────────────────────────────────────────────────
    // Both endpoints grid-anchored (gridId + tile offset) because absolute
    // coordinates re-anchor on every level change; grid ids are stable across
    // sessions, so crossings persist to disk and future bots always know how to
    // reach a marker on another level (e.g. inside the cave you marked it in).
    public static final class Crossing {
        public final long[] a, b; // {gridId, offX, offY} each
        public Crossing(long[] a, long[] b) { this.a = a; this.b = b; }
    }
    private final List<Crossing> crossings = new ArrayList<>();

    // Passive watcher state: notices the PLAYER walking through a portal by
    // hand (not just bot transits), so routes are learned from normal play.
    private double crossingSampleTimer = 0;
    private long[] lastPlayerAnchor = null;   // last anchor while player present
    private boolean playerWasPresent = false; // presence last sample
    private long[] preTransitAnchor = null;    // anchor captured before a null gap
    private double nearPortalAgo = 999;        // seconds since last seen near a portal

    /** The world-topology graph: how levels connect. Lazily built so it can
     *  read the map file once that exists. */
    private haven.automated.world.Crossings world = null;

    public synchronized haven.automated.world.Crossings world() {
        if (world == null)
            world = new haven.automated.world.Crossings(gui);
        return world;
    }

    public BotAreaManager(GameUI gui) {
        this.gui = gui;
        load();
        loadCrossings();
    }

    public synchronized List<MarkedArea> getAreas() {
        return new ArrayList<>(areas);
    }

    // ── Selection flow ────────────────────────────────────────────────────────

    /** Arm mouse selection; user drags a rect in the world, area gets created. */
    public void startSelection(MarkedArea.Type type, String name, Consumer<MarkedArea> done) {
        MapView mv = gui.map;
        if (mv == null) return;
        pendingType = type;
        pendingName = (name == null || name.trim().isEmpty()) ? type.label : name.trim();
        pendingDone = done;
        mv.registerAreaSelect(new AreaSelectCallback() {
            public void areaselect(Coord ul, Coord br) {
                onSelected(ul, br);
            }
        });
        mv.areaSelect = true;
        gui.msg("Drag a rectangle on the ground to mark: " + pendingName, java.awt.Color.WHITE);
    }

    public void cancelSelection() {
        MapView mv = gui.map;
        if (mv != null && mv.areaSelect)
            mv.unregisterAreaSelect();
        pendingType = null;
        pendingName = null;
        pendingDone = null;
    }

    public boolean selectionPending() {
        MapView mv = gui.map;
        return mv != null && mv.areaSelect;
    }

    /**
     * True while a mark command is armed. Both the world view and the minimap
     * watch this, so one "Water" click arms both and you pick whichever surface
     * suits — the ground in front of you, or the map across the valley.
     */
    public boolean selectionArmed() {
        return pendingType != null;
    }

    /** The type currently being marked, for the selection preview's colour. */
    public MarkedArea.Type armedType() {
        return pendingType;
    }

    /** Finish an armed selection with a rectangle picked on the minimap. */
    public MarkedArea completeOnMap(long segId, Coord segUl, Coord size) {
        MarkedArea.Type type = pendingType != null ? pendingType : MarkedArea.Type.CUSTOM;
        String name = pendingName != null ? pendingName : type.label;
        Consumer<MarkedArea> done = pendingDone;
        cancelSelection();      // disarm the world view too — one pick, one area
        MarkedArea area = markOnMap(segId, segUl, size, type, name);
        if (area != null && done != null) done.accept(area);
        return area;
    }

    private void onSelected(Coord ulTile, Coord brTile) {
        MarkedArea.Type type = pendingType != null ? pendingType : MarkedArea.Type.CUSTOM;
        String name = pendingName != null ? pendingName : type.label;
        Consumer<MarkedArea> done = pendingDone;
        pendingType = null;
        pendingName = null;
        pendingDone = null;

        if (gui.map == null || gui.map.glob == null) {
            gui.error("Map unavailable; area was not saved");
            return;
        }
        MCache map = gui.map.glob.map;
        MCache.Grid grid;
        try {
            grid = map.getgridt(ulTile);
        } catch (Loading l) {
            gui.error("Area grid not loaded, try again");
            return;
        }
        Coord off = ulTile.sub(grid.ul);
        Coord size = brTile.sub(ulTile);
        if (size.x < 1 || size.y < 1) {
            gui.error("Empty selection");
            return;
        }
        if (size.x > MAX_AREA_TILES || size.y > MAX_AREA_TILES) {
            gui.error("Area too large (maximum " + MAX_AREA_TILES + "x" + MAX_AREA_TILES + " tiles)");
            return;
        }

        MarkedArea area = new MarkedArea(name, type, grid.id, off, size);
        area.id = allocId();
        area.resolvedUl = ulTile;
        synchronized (this) {
            areas.add(area);
        }
        try {
            if (overlaysVisible)
                area.showOverlay(map);
            save();
        } catch (RuntimeException e) {
            synchronized (this) {
                areas.remove(area);
            }
            try { area.hideOverlay(map); } catch (RuntimeException ignored) {}
            gui.error("Could not create area: " + e.getMessage());
            return;
        }
        gui.msg("Marked area " + area.tag() + " '" + name + "' ("
            + size.x + "×" + size.y + " tiles)", java.awt.Color.WHITE);
        if (done != null) done.accept(area);
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    /** Called from GameUI.tick: resolve areas against loaded grids every 2s,
     *  sample the live DangerM position while armed, and watch for the player
     *  crossing portals so routes are learned passively. */
    public void tick(double dt) {
        if (dangerMActive) {
            dangerMSampleTimer += dt;
            if (dangerMSampleTimer >= DANGER_M_SAMPLE_INTERVAL) {
                dangerMSampleTimer = 0;
                sampleDangerMPos();
            }
        }
        // World topology: learn every level change the player makes, whatever
        // kind of doorway it was. Supersedes the old watcher, which only noticed
        // transitions taken beside a hard-coded list of cave portals.
        world().tick(dt);
        resolveTimer += dt;
        if (resolveTimer < 2.0) return;
        resolveTimer = 0;
        resolveAll();
    }

    /**
     * Detect manual portal transits: the player's anchor grid changed AND the
     * old grid is no longer loaded (walking between adjacent grids keeps them
     * both loaded — only a level change unloads the old one). Gated on having
     * stood near a portal gob just before, so hearth teleports and knocks
     * don't get recorded as walkable routes.
     */
    private void watchForCrossing(double dt) {
        if (gui.map == null) return;
        nearPortalAgo += dt;
        Gob me = gui.map.player();

        if (me == null) {
            // Mid-transit: the player gob is briefly removed. Freeze the last
            // known anchor as the "before" side so we can pair it once we
            // reappear on the far level.
            if (playerWasPresent && lastPlayerAnchor != null)
                preTransitAnchor = lastPlayerAnchor;
            playerWasPresent = false;
            return;
        }

        MCache map = gui.map.glob.map;
        long[] anchor;
        try {
            Coord tc = me.rc.floor(MCache.tilesz);
            MCache.Grid g = map.getgridt(tc);
            anchor = new long[]{g.id, tc.x - g.ul.x, tc.y - g.ul.y};
        } catch (Loading l) {
            return; // arrival grid still streaming; wait for it
        }

        boolean portalNear = portalWithin(me.rc, 12);
        if (portalNear) nearPortalAgo = 0;

        // A transit is confirmed by either signal, gated on a portal being at
        // hand (rules out hearth teleports, which never drop you at a cave):
        //   • the player vanished and came back  (preTransitAnchor set), or
        //   • the anchor grid changed and the old grid unloaded.
        long[] before = null;
        if (!playerWasPresent && preTransitAnchor != null && preTransitAnchor[0] != anchor[0]) {
            before = preTransitAnchor;
        } else if (lastPlayerAnchor != null && lastPlayerAnchor[0] != anchor[0]
                   && !gridLoaded(map, lastPlayerAnchor[0])) {
            before = lastPlayerAnchor;
        }
        // "portal at hand" = near one now (arrival side always has the return
        // portal) or we were near one within the last few seconds (departure).
        if (before != null && nearPortalAgo < 6)
            recordCrossing(before, anchor);

        preTransitAnchor = null;
        lastPlayerAnchor = anchor;
        playerWasPresent = true;
    }

    private boolean gridLoaded(MCache map, long id) {
        for (MCache.Grid g : map.loadedGrids())
            if (g.id == id) return true;
        return false;
    }

    private boolean portalWithin(Coord2d p, double tiles) {
        for (Gob gob : Utils.getAllGobs(gui)) {
            try {
                Resource res = gob.getres();
                if (res == null || !haven.automated.BotWalker.ESCAPE_PORTALS.contains(res.name)) continue;
            } catch (Loading l) {
                continue;
            }
            if (gob.rc.dist(p) / MCache.tilesz.x < tiles) return true;
        }
        return false;
    }

    /** Record a portal crossing (both ends grid-anchored); dedupes and saves. */
    public synchronized void recordCrossing(long[] a, long[] b) {
        for (Crossing c : crossings) {
            if ((sameEnd(c.a, a) && sameEnd(c.b, b)) || (sameEnd(c.a, b) && sameEnd(c.b, a)))
                return; // already known
        }
        crossings.add(new Crossing(a, b));
        saveCrossings();
        gui.msg("Learned portal route (" + crossings.size() + " known)", java.awt.Color.GRAY);
    }

    private static boolean sameEnd(long[] x, long[] y) {
        return x[0] == y[0] && Math.abs(x[1] - y[1]) <= 5 && Math.abs(x[2] - y[2]) <= 5;
    }

    public synchronized List<Crossing> getCrossings() {
        return new ArrayList<>(crossings);
    }

    /** Whether persisted crossing graph contains an endpoint on this area's map
     *  segment. Grid IDs differ inside one cave, so compare MapFile segment IDs. */
    public synchronized boolean hasPortalMemoryFor(long targetGridId) {
        Long targetSegment = mapSegment(targetGridId);
        if (targetSegment == null) return false;
        for (Crossing crossing : crossings) {
            Long aSegment = mapSegment(crossing.a[0]);
            Long bSegment = mapSegment(crossing.b[0]);
            if ((aSegment != null && aSegment.longValue() == targetSegment.longValue())
                    || (bSegment != null && bSegment.longValue() == targetSegment.longValue()))
                return true;
        }
        return false;
    }

    private Long mapSegment(long gridId) {
        if (gui.mapfile == null || gui.mapfile.file == null) return null;
        MapFile file = gui.mapfile.file;
        try (Locked lk = new Locked(file.lock.readLock())) {
            MapFile.GridInfo info = file.gridinfo.get(gridId);
            return info == null ? null : info.seg;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String crossingsPath() {
        return dataFile("botcrossings.txt").getPath();
    }

    private void loadCrossings() {
        try {
            // Merge every old launch-local copy once. Afterwards all clients use
            // one shared file at Hurricane root, whether started from bin or Release.
            for (File f : readCandidates("botcrossings.txt")) {
                if (!f.exists()) continue;
                for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    String[] p = line.split("\\|");
                    if (p.length != 7 || !p[0].equals("v1")) continue;
                    long[] a = new long[]{Long.parseLong(p[1]), Long.parseLong(p[2]), Long.parseLong(p[3])};
                    long[] b = new long[]{Long.parseLong(p[4]), Long.parseLong(p[5]), Long.parseLong(p[6])};
                    boolean known = false;
                    for (Crossing c : crossings)
                        if ((sameEnd(c.a, a) && sameEnd(c.b, b))
                                || (sameEnd(c.a, b) && sameEnd(c.b, a))) {
                            known = true;
                            break;
                        }
                    if (!known) crossings.add(new Crossing(a, b));
                }
            }
            if (!crossings.isEmpty()) saveCrossings(); // finish migration now
        } catch (Exception e) {
            gui.error("Failed to load portal routes: " + e.getMessage());
        }
    }

    private synchronized void saveCrossings() {
        File file = new File(crossingsPath());
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            w.write("# Hurricane portal crossings. Format: v1|gridA|offAx|offAy|gridB|offBx|offBy\n");
            for (Crossing c : crossings)
                w.write("v1|" + c.a[0] + "|" + c.a[1] + "|" + c.a[2]
                    + "|" + c.b[0] + "|" + c.b[1] + "|" + c.b[2] + "\n");
        } catch (Exception e) {
            gui.error("Failed to save portal routes: " + e.getMessage());
        }
    }

    private void resolveAll() {
        if (gui.map == null) return;
        MCache map = gui.map.glob.map;
        List<MCache.Grid> grids = map.loadedGrids();
        // Re-resolve EVERY area, every pass — never trust a cached position.
        // Grid absolute coords shift when the session coordinate space
        // re-anchors (leaving/entering a cave, long teleports): the grid id is
        // stable but its ul moves, so an area resolved before the transition
        // would otherwise render (and walk!) at the wrong place.
        synchronized (this) {
            for (MarkedArea a : areas) {
                MCache.Grid found = null;
                for (MCache.Grid g : grids) {
                    if (g.id == a.gridId) { found = g; break; }
                }
                if (found == null) {
                    // Anchor grid not loaded (other level / far away): stale
                    // absolute coords are worse than none.
                    if (a.resolvedUl != null)
                        a.invalidate(map);
                } else {
                    a.reanchor(map, found.ul.add(a.gridOffset), overlaysVisible);
                    if (overlaysVisible && !a.overlayShown())
                        a.showOverlay(map);
                }
            }
        }
    }

    public void remove(MarkedArea area) {
        synchronized (this) {
            areas.remove(area);
        }
        if (gui.map != null)
            area.hideOverlay(gui.map.glob.map);
        save();
    }

    public void rename(MarkedArea area, String newName) {
        if (newName == null || newName.trim().isEmpty()) return;
        area.name = newName.trim().replace("|", "/");
        save();
    }

    public void setOverlaysVisible(boolean vis) {
        overlaysVisible = vis;
        if (gui.map == null) return;
        MCache map = gui.map.glob.map;
        synchronized (this) {
            for (MarkedArea a : areas) {
                if (vis) a.showOverlay(map);
                else a.hideOverlay(map);
            }
        }
        if (!vis && dangerMOl != null) {
            map.remove(dangerMOl);
            dangerMOl = null;
        }
    }

    // ── DangerM ──────────────────────────────────────────────────────────────

    /** Flip DangerM on/off. Turning off drops the tracked position and overlay. */
    public void toggleDangerM() {
        dangerMActive = !dangerMActive;
        if (!dangerMActive) {
            dangerMPos = null;
            dangerMSampleTimer = 0;
            if (dangerMOl != null && gui.map != null) {
                gui.map.glob.map.remove(dangerMOl);
                dangerMOl = null;
            }
        }
    }

    public boolean dangerMActive() { return dangerMActive; }

    /** Live world position of the DangerM hazard, or null if inactive/unsampled. */
    public Coord2d dangerMPos() { return dangerMPos; }

    /**
     * GPU terrain-pick the current mouse cursor to a ground position (the same
     * mechanism normal clicks use, see MapView.Maptest) and move the live
     * overlay there. Runs on the tick thread; the pick result lands async, same
     * as click resolution elsewhere in the client.
     */
    private void sampleDangerMPos() {
        MapView mv = gui.map;
        if (mv == null || gui.ui == null) return;
        Coord local = mv.rootxlate(gui.ui.mc);
        if (local.x < 0 || local.y < 0 || local.x >= mv.sz.x || local.y >= mv.sz.y)
            return; // cursor isn't over the map view right now
        mv.new Maptest(local) {
            protected void hit(Coord pc, Coord2d mc) {
                dangerMPos = mc;
                updateDangerMOverlay(mc);
            }
        }.run();
    }

    private void updateDangerMOverlay(Coord2d worldPos) {
        if (!dangerMActive || !overlaysVisible || gui.map == null) return;
        MCache map = gui.map.glob.map;
        int half = DANGER_M_BOX_TILES / 2;
        Coord ul = worldPos.floor(MCache.tilesz).sub(half, half);
        Area a = Area.sized(ul, new Coord(DANGER_M_BOX_TILES, DANGER_M_BOX_TILES));
        if (dangerMOl == null) {
            dangerMOl = map.new RectOverlay(dangerMInfo, a);
            map.add(dangerMOl);
        } else {
            dangerMOl.update(a);
        }
    }

    // ── Queries for bots ──────────────────────────────────────────────────────

    // ── Persistent-map (segment) placement ───────────────────────────────────

    /** An area's placement on the persistent map, independent of any session. */
    public static final class MapPos {
        public final long seg;
        /** Segment tile coord of the area's top-left corner. */
        public final Coord tc;

        public MapPos(long seg, Coord tc) { this.seg = seg; this.tc = tc; }
    }

    /**
     * Where an area sits on the persistent map, or null if its grid has never
     * been explored.
     *
     * Deliberately goes through MapFile rather than through loaded grids: the
     * minimap shows the whole explored world, not just what is streamed in, so
     * areas have to resolve the same way or they'd blink out whenever you
     * scrolled away from them.
     */
    public MapPos mapPos(MarkedArea area) {
        if (area == null || gui.mapfile == null || gui.mapfile.file == null) return null;
        MapFile file = gui.mapfile.file;
        try (Locked lk = new Locked(file.lock.readLock())) {
            MapFile.GridInfo info = file.gridinfo.get(area.gridId);
            if (info == null) return null;
            return new MapPos(info.seg, info.sc.mul(MCache.cmaps).add(area.gridOffset));
        } catch (RuntimeException e) {
            return null; // partial mapfile data — treat as unplaced
        }
    }

    /**
     * Create an area from a rectangle picked on the minimap, given in segment
     * tile coords.
     *
     * The world-view path needs the target grid loaded (it reads the grid id off
     * MCache). Here the segment itself knows the id of every grid it contains,
     * so areas can be marked anywhere you've explored — including across the
     * map, which is rather the point of marking on a map.
     */
    public MarkedArea markOnMap(long segId, Coord segUl, Coord size,
                                MarkedArea.Type type, String name) {
        if (gui.mapfile == null || gui.mapfile.file == null) {
            gui.error("Map file unavailable; area was not saved");
            return null;
        }
        if (size.x < 1 || size.y < 1) {
            gui.error("Empty selection");
            return null;
        }
        if (size.x > MAX_AREA_TILES || size.y > MAX_AREA_TILES) {
            gui.error("Area too large (maximum " + MAX_AREA_TILES + "x" + MAX_AREA_TILES + " tiles)");
            return null;
        }
        MapFile file = gui.mapfile.file;
        long gridId;
        Coord off;
        try (Locked lk = new Locked(file.lock.readLock())) {
            MapFile.Segment seg = file.segments.get(segId);
            if (seg == null) {
                gui.error("Unknown map segment; area was not saved");
                return null;
            }
            Coord gc = segUl.div(MCache.cmaps);
            Long id = seg.map.get(gc);
            if (id == null) {
                gui.error("That spot hasn't been explored yet — no grid to anchor to");
                return null;
            }
            gridId = id;
            off = segUl.sub(gc.mul(MCache.cmaps));
        } catch (RuntimeException e) {
            gui.error("Could not read the map there: " + e.getMessage());
            return null;
        }

        MarkedArea area = new MarkedArea(name, type, gridId, off, size);
        area.id = allocId();
        synchronized (this) {
            areas.add(area);
        }
        save();
        // Resolve straight away when the anchor grid happens to be loaded, so
        // the world overlay appears without waiting for the next resolve pass.
        resolveAll();
        gui.msg("Marked area " + area.tag() + " '" + name + "' ("
            + size.x + "×" + size.y + " tiles) on the map", java.awt.Color.WHITE);
        return area;
    }

    /**
     * Live world position of an area's centre — the framework's answer to
     * "where is this objective right now".
     *
     * Resolves through the persistent map, so it works even when the area's
     * anchor grid isn't loaded: every explored grid's segment coordinate is on
     * record, so the target sits at the player grid's position plus the
     * segment-coordinate delta. Returns null only when the grid is unknown or
     * on another segment (a cave or other level — that needs a portal).
     *
     * Call it fresh every time. Absolute coordinates re-anchor whenever the
     * session coordinate space is re-seated, so a cached value silently points
     * at the wrong place after a level transition.
     */
    public Coord2d resolveCenter(MarkedArea area) {
        if (area == null) return null;
        if (gui.map == null) return null;
        MCache map = gui.map.glob.map;

        // The cached anchor is only good while the grid it was measured against
        // is still loaded. Absolute coordinates re-anchor on every level change,
        // and between stepping through a door and the next resolve pass noticing,
        // the cache still describes the level we just left. In a house's small
        // coordinate space that stale point lands somewhere in the room —
        // frequently right on top of us, which reads as having arrived.
        boolean anchorLive = false;
        for (MCache.Grid g : map.loadedGrids())
            if (g.id == area.gridId) { anchorLive = true; break; }
        if (anchorLive) {
            Coord2d live = area.centerWorld();
            if (live != null) return live;
        }

        if (gui.mapfile == null || gui.mapfile.file == null) return null;
        Gob me = gui.map.player();
        if (me == null) return null;
        Coord off = area.gridOffset.add(area.size.x / 2, area.size.y / 2);
        MapFile file = gui.mapfile.file;
        try (Locked lk = new Locked(file.lock.readLock())) {
            MCache.Grid pgrid = map.getgrid(me.rc.floor(MCache.tilesz).div(MCache.cmaps));
            if (pgrid == null) return null;
            MapFile.GridInfo pInfo = file.gridinfo.get(pgrid.id);
            MapFile.GridInfo tInfo = file.gridinfo.get(area.gridId);
            if (pInfo == null || tInfo == null || pInfo.seg != tInfo.seg) return null;
            Coord ul = pgrid.ul.add(tInfo.sc.sub(pInfo.sc).mul(MCache.cmaps));
            Coord tc = ul.add(off);
            return new Coord2d((tc.x + 0.5) * MCache.tilesz.x, (tc.y + 0.5) * MCache.tilesz.y);
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e) {
            return null; // partial mapfile data — treat as unknown
        }
    }

    public synchronized MarkedArea nearest(MarkedArea.Type type, Coord2d from) {
        return areas.stream()
            .filter(a -> a.type == type && a.resolvedUl != null)
            .min(Comparator.comparingDouble(a -> a.centerWorld().dist(from)))
            .orElse(null);
    }

    public synchronized MarkedArea byName(String name) {
        for (MarkedArea a : areas)
            if (a.name.equalsIgnoreCase(name)) return a;
        return null;
    }

    // ── Persistence ───────────────────────────────────────────────────────────

    /** Stable local storage. Development launchers run from bin or Release;
     *  collapse both to repository root so restarting with another launcher
     *  cannot lose portal memory. Standalone installs keep data beside client. */
    private static File dataRoot() {
        String configured = haven.Client.gameDir;
        File dir = new File((configured == null || configured.isEmpty())
            ? System.getProperty("user.dir") : configured).getAbsoluteFile();
        String name = dir.getName();
        File parent = dir.getParentFile();
        if (parent != null && (name.equalsIgnoreCase("bin") || name.equalsIgnoreCase("Release"))
                && new File(parent, "build.xml").isFile())
            return parent;
        return dir;
    }

    public static File dataFile(String name) {
        return new File(dataRoot(), name);
    }

    /** Shared file first, then old per-launch files for one-time migration. */
    private static List<File> readCandidates(String name) {
        Set<File> files = new LinkedHashSet<>();
        File root = dataRoot();
        files.add(new File(root, name));
        String configured = haven.Client.gameDir;
        File current = new File((configured == null || configured.isEmpty())
            ? System.getProperty("user.dir") : configured).getAbsoluteFile();
        files.add(new File(current, name));
        files.add(new File(root, "bin" + File.separator + name));
        files.add(new File(root, "Release" + File.separator + name));
        return new ArrayList<>(files);
    }

    private static String storePath() {
        return dataFile("botareas.txt").getPath();
    }

    /** Next id to hand out; kept above every id in use so ids stay unique. */
    private int nextId = 1;

    /** Smallest unused id, wrapping 1..99 so tags stay 2 digits. */
    private synchronized int allocId() {
        for (int tries = 0; tries < 99; tries++) {
            int cand = nextId;
            nextId = nextId >= 99 ? 1 : nextId + 1;
            boolean taken = false;
            for (MarkedArea a : areas) if (a.id == cand) { taken = true; break; }
            if (!taken) return cand;
        }
        return nextId; // >99 areas: ids repeat, still better than nothing
    }

    private void load() {
        try {
            File f = null;
            for (File candidate : readCandidates("botareas.txt")) {
                if (candidate.exists()) { f = candidate; break; }
            }
            if (f == null)
                return;
            int maxId = 0;
            List<MarkedArea> loaded = new ArrayList<>();
            for (String line : Files.readAllLines(Paths.get(f.getPath()), StandardCharsets.UTF_8)) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                MarkedArea a = MarkedArea.deserialize(line);
                if (a != null) { loaded.add(a); maxId = Math.max(maxId, a.id); }
            }
            nextId = Math.min(99, maxId) + 1;
            for (MarkedArea a : loaded) {
                if (a.id <= 0) a.id = allocId(); // pre-id (v1) areas get one now
                areas.add(a);
            }
            save(); // rewrite with ids so they persist as v2
        } catch (Exception e) {
            gui.error("Failed to load bot areas: " + e.getMessage());
        }
    }

    public synchronized void save() {
        File file = new File(storePath());
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            w.write("# Hurricane bot areas. Format: v2|id|gridId|offX|offY|w|h|type|name\n");
            for (MarkedArea a : areas)
                w.write(a.serialize() + "\n");
        } catch (Exception e) {
            gui.error("Failed to save bot areas: " + e.getMessage());
        }
    }
}
