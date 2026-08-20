package haven.automated.world;

import haven.Coord;
import haven.GameUI;
import haven.Loading;
import haven.Locked;
import haven.MCache;
import haven.MapFile;

import java.awt.Color;

/**
 * Leaving a note on the map itself.
 *
 * A bot that discovers something about a place — this water holds sturgeon,
 * this cave is a dead end, this clay pit is worked out — has nowhere to put it
 * that a person will ever look. Its own log file is read by nobody, and chat
 * scrolls away. The map is the one place a fact about a location belongs, and
 * the client already has markers: they draw on the minimap, they persist, and
 * they can be searched.
 *
 * <h2>Segment coordinates are not session coordinates</h2>
 *
 * A marker is stored against a <em>segment</em> — the map file's own idea of a
 * contiguous piece of world — and a tile offset within it. Session tile
 * coordinates are re-based every login and mean nothing to it. The translation
 * goes through the grid the tile sits on: the grid's id is stable, the map file
 * knows where that grid sits inside its segment, and the offset within the grid
 * is arithmetic. That is the same chain {@link Anchor} uses, for the same
 * reason.
 *
 * Everything here answers false rather than throwing when the map has not
 * streamed in far enough to say. A marker that could not be placed is a marker
 * that was not placed; it is never worth failing a job over.
 */
public class MapMarks {
    private MapMarks() {}

    /**
     * Put a marker at a session tile.
     *
     * @param onmap whether it also draws on the minimap rather than only in
     *              the map window. Usually yes: a marker nobody sees while
     *              playing is a marker that may as well be a log line.
     * @return true if it went down.
     */
    public static boolean mark(GameUI gui, Coord tile, String name,
                               Color color, boolean onmap) {
        MapFile file = file(gui);
        if (file == null || tile == null) return false;
        try {
            MCache map = gui.map.glob.map;
            MCache.Grid grid = map.getgrid(tile.div(MCache.cmaps));
            if (grid == null) return false;
            try (Locked lk = new Locked(file.lock.readLock())) {
                MapFile.GridInfo info = file.gridinfo.get(grid.id);
                if (info == null) return false;
                Coord sc = info.sc.mul(MCache.cmaps).add(tile.sub(grid.ul));
                file.add(new MapFile.PMarker(file, info.seg, sc, name, color, onmap));
                return true;
            }
        } catch (Loading l) {
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Is there already one of ours at this tile?
     *
     * Matched on position and on the name starting with the bot's own prefix,
     * so a bot re-marking somewhere it has been does not stack a hundred
     * markers on one spot, and does not go removing the player's own.
     */
    public static boolean marked(GameUI gui, Coord tile, String prefix) {
        return find(gui, tile, prefix) != null;
    }

    public static MapFile.Marker find(GameUI gui, Coord tile, String prefix) {
        MapFile file = file(gui);
        if (file == null || tile == null) return null;
        try {
            MCache map = gui.map.glob.map;
            MCache.Grid grid = map.getgrid(tile.div(MCache.cmaps));
            if (grid == null) return null;
            try (Locked lk = new Locked(file.lock.readLock())) {
                MapFile.GridInfo info = file.gridinfo.get(grid.id);
                if (info == null) return null;
                Coord sc = info.sc.mul(MCache.cmaps).add(tile.sub(grid.ul));
                for (MapFile.Marker m : file.markers) {
                    if (m.seg != info.seg) continue;
                    if (!sc.equals(m.tc)) continue;
                    if (prefix != null && (m.nm == null || !m.nm.startsWith(prefix))) continue;
                    return m;
                }
            }
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
        return null;
    }

    /** Replace the marker at a tile, or place one if there is none. */
    public static boolean remark(GameUI gui, Coord tile, String prefix, String name,
                                 Color color, boolean onmap) {
        MapFile.Marker had = find(gui, tile, prefix);
        if (had != null) {
            MapFile file = file(gui);
            if (file != null) file.remove(had);
        }
        return mark(gui, tile, name, color, onmap);
    }

    /** How many of ours are on the map, for a debug panel. */
    public static int count(GameUI gui, String prefix) {
        MapFile file = file(gui);
        if (file == null) return -1;
        int n = 0;
        try (Locked lk = new Locked(file.lock.readLock())) {
            for (MapFile.Marker m : file.markers)
                if (m.nm != null && (prefix == null || m.nm.startsWith(prefix))) n++;
        } catch (RuntimeException e) {
            return -1;
        }
        return n;
    }

    /** Take all of ours off again. */
    public static int clear(GameUI gui, String prefix) {
        MapFile file = file(gui);
        if (file == null || prefix == null) return 0;
        java.util.List<MapFile.Marker> doomed = new java.util.ArrayList<>();
        try (Locked lk = new Locked(file.lock.readLock())) {
            for (MapFile.Marker m : file.markers)
                if (m.nm != null && m.nm.startsWith(prefix)) doomed.add(m);
        } catch (RuntimeException e) {
            return 0;
        }
        for (MapFile.Marker m : doomed) file.remove(m);
        return doomed.size();
    }

    private static MapFile file(GameUI gui) {
        try {
            if (gui == null || gui.mapfile == null || gui.map == null
                || gui.map.glob == null) return null;
            return gui.mapfile.file;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
