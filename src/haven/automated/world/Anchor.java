package haven.automated.world;

import haven.Area;
import haven.Coord;
import haven.Coord2d;
import haven.GameUI;
import haven.Gob;
import haven.Loading;
import haven.MCache;
import haven.MapFile;
import haven.Utils;
import haven.resutil.Ridges;

import java.io.File;

/**
 * A rectangle of ground, named by the grid it sits on rather than by where it
 * is.
 *
 * Absolute tile coordinates are not a place. They are re-based on every level
 * change, so the same numbers describe a spot in a cave, a spot in a house and a
 * spot in a field, and an area recorded as numbers "contains" whichever of those
 * the character happens to be standing in. What survives is the pair (grid id,
 * offset within that grid): grid ids are stable identity, and the offset is
 * fixed relative to something real.
 *
 * So this holds the pair and works the numbers out afresh every time it is
 * asked. Nothing is cached, which is the point — a cached answer is right until
 * a doorway, and then silently wrong in a way that reads as having arrived
 * somewhere you have never been.
 *
 * <h2>Independent by design</h2>
 *
 * A bot that needs to know where to work should not have to be told through a
 * shared registry of marked areas. That registry is a testing interface for the
 * movement framework and is free to change, be emptied, or be used for something
 * else entirely between one run and the next; a job that quietly depends on
 * whatever happens to be in it is a job that breaks for reasons nowhere near
 * itself. Each bot owns its own ground, in its own file, and this is the whole
 * of what owning it takes.
 */
public final class Anchor {
    public final String name;
    /** Grid the top-left corner sits on. Stable across sessions and levels. */
    public final long gridId;
    /** Tile offset of the top-left corner inside that grid. */
    public final Coord off;
    /** Size in tiles. */
    public final Coord size;

    public Anchor(String name, long gridId, Coord off, Coord size) {
        this.name = name;
        this.gridId = gridId;
        this.off = off;
        this.size = size;
    }

    /**
     * Where the top-left corner is right now, in absolute tiles — or null if
     * that cannot be said from where we are standing.
     *
     * Two ways of answering, and the order matters. If the anchor grid is loaded
     * the map itself says where it is, which is exact. Otherwise the stored map
     * can place it, but only if it is on the same segment as us: a grid on
     * another segment has coordinates in another space, and comparing them
     * produces a confident answer about nowhere.
     *
     * Null is a real answer here and callers must treat it as one. It means "not
     * on this level, or not known yet" — never "at the origin".
     */
    /** Is this anchor's own grid actually loaded, as opposed to guessed at
     *  from the saved map? The two are very different kinds of "here". */
    public boolean gridHere(GameUI gui) {
        if (gui == null || gui.map == null || gui.map.glob == null) return false;
        try {
            for (MCache.Grid g : gui.map.glob.map.loadedGrids()) {
                if (g.id == gridId) return true;
            }
        } catch (RuntimeException e) {
        }
        return false;
    }

    public long grid() { return gridId; }

    public Coord ul(GameUI gui) {
        if (gui == null || gui.map == null || gui.map.glob == null) return null;
        MCache map = gui.map.glob.map;
        try {
            for (MCache.Grid g : map.loadedGrids()) {
                if (g.id == gridId) return g.ul.add(off);
            }
        } catch (RuntimeException e) {
            return null;
        }
        return fromStoredMap(gui, map);
    }

    /** The same question, answered from the saved map when the grid itself is
     *  not loaded. Same segment only; see above. */
    private Coord fromStoredMap(GameUI gui, MCache map) {
        if (gui.mapfile == null || gui.mapfile.file == null) return null;
        Gob me = gui.map.player();
        if (me == null) return null;
        MapFile file = gui.mapfile.file;
        try (haven.Locked lk = new haven.Locked(file.lock.readLock())) {
            MCache.Grid pgrid = map.getgrid(me.rc.floor(MCache.tilesz).div(MCache.cmaps));
            if (pgrid == null) return null;
            MapFile.GridInfo pInfo = file.gridinfo.get(pgrid.id);
            MapFile.GridInfo tInfo = file.gridinfo.get(gridId);
            if (pInfo == null || tInfo == null || pInfo.seg != tInfo.seg) return null;
            return pgrid.ul.add(tInfo.sc.sub(pInfo.sc).mul(MCache.cmaps)).add(off);
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e) {
            return null;                    // partial map data: treat as unknown
        }
    }

    /** The tiles it covers here, or null if it is not here. */
    public Area tiles(GameUI gui) {
        Coord c = ul(gui);
        return (c == null) ? null : Area.sized(c, size);
    }

    /** The middle of it in world coordinates, or null if it is not here. */
    public Coord2d centre(GameUI gui) {
        Coord c = ul(gui);
        if (c == null) return null;
        return new Coord2d((c.x + (size.x / 2.0)) * MCache.tilesz.x,
                           (c.y + (size.y / 2.0)) * MCache.tilesz.y);
    }

    public boolean contains(GameUI gui, Coord tile) {
        Area a = tiles(gui);
        return a != null && a.contains(tile);
    }

    public boolean contains(GameUI gui, Coord tile, int margin) {
        Area a = tiles(gui);
        return a != null && a.margin(margin).contains(tile);
    }

    /**
     * Build one from a rectangle the user dragged out on the ground.
     *
     * @return null if the ground under the corner is not loaded, or the drag was
     *         empty — both of which are the caller's to report.
     */
    public static Anchor of(GameUI gui, String name, Coord ulTile, Coord brTile) {
        if (gui == null || gui.map == null || gui.map.glob == null) return null;
        Coord size = brTile.sub(ulTile);
        if (size.x < 1 || size.y < 1) return null;
        try {
            MCache.Grid grid = gui.map.glob.map.getgridt(ulTile);
            if (grid == null) return null;
            return new Anchor(name, grid.id, ulTile.sub(grid.ul), size);
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ── Storage ──────────────────────────────────────────────────────────────

    public String store() {
        return gridId + " " + off.x + " " + off.y + " " + size.x + " " + size.y
            + " " + name.replace('\n', ' ');
    }

    public static Anchor parse(String line) {
        if (line == null) return null;
        String[] p = line.trim().split("\\s+", 6);
        if (p.length < 5) return null;
        try {
            return new Anchor(p.length > 5 ? p[5] : "area", Long.parseLong(p[0]),
                              new Coord(Integer.parseInt(p[1]), Integer.parseInt(p[2])),
                              new Coord(Integer.parseInt(p[3]), Integer.parseInt(p[4])));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Where a bot keeps its own files.
     *
     * The same root the rest of the client's data uses, collapsed from bin/ and
     * Release/ back to the repository so that starting through a different
     * launcher does not look like starting fresh.
     */
    /** Where the client's own bot data lives — the one root already proven to
     *  work, rather than a second copy of the same reasoning that may resolve
     *  somewhere else. */
    public static File dataFile(String name) {
        return haven.automated.areas.BotAreaManager.dataFile(name);
    }

    private static File unusedDataFile(String name) {
        String configured = haven.Client.gameDir;
        File dir = new File((configured == null || configured.isEmpty())
            ? System.getProperty("user.dir") : configured).getAbsoluteFile();
        String leaf = dir.getName();
        File parent = dir.getParentFile();
        if (parent != null && (leaf.equalsIgnoreCase("bin") || leaf.equalsIgnoreCase("Release"))
            && new File(parent, "build.xml").isFile())
            dir = parent;
        return new File(dir, name);
    }

    /** The same ground, whatever it is called. */
    public boolean equals2(Anchor o) {
        return o != null && o.gridId == gridId && o.off.equals(off) && o.size.equals(size);
    }

    public String toString() {
        return name + " (" + size.x + "×" + size.y + ")";
    }
}
