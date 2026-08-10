package haven.automated.areas;

import haven.*;
import haven.render.BaseColor;
import haven.render.States;

import java.awt.Color;
import java.util.Arrays;
import java.util.Collection;

/**
 * A user-marked world area, anchored to a map grid so it survives sessions.
 * World-absolute tile coordinates are only valid while the anchor grid is
 * loaded; they are re-resolved from (gridId, offset) each session.
 */
public class MarkedArea {
    public enum Type {
        WATER("Water", new Color(60, 120, 255)),
        FOOD("Food", new Color(90, 200, 60)),
        STORAGE("Storage", new Color(230, 170, 40)),
        RESOURCE("Resource", new Color(180, 60, 220)),
        CUSTOM("Custom", new Color(220, 60, 60)),
        /** Test hazard: BotWalker treats this like a dangerous animal (keep-out). */
        DANGER("Danger", new Color(255, 40, 40));

        public final String label;
        public final Color color;

        Type(String label, Color color) {
            this.label = label;
            this.color = color;
        }
    }

    /** Unique per-session id (2 digits), assigned by the manager. Lets the user
     *  tell otherwise-identical areas apart in the list and in the world. */
    public int id = 0;

    public String name;
    public Type type;
    /** Anchor: id of the MCache grid containing the area's top-left tile. */
    public long gridId;
    /** Tile offset of the top-left corner inside the anchor grid (0..99). */
    public Coord gridOffset;
    /** Size in tiles. */
    public Coord size;

    /** Absolute tile coords of top-left, null until the anchor grid is seen this session. */
    public Coord resolvedUl = null;

    private MCache.RectOverlay borderOl = null;
    private final MCache.OverlayInfo borderInfo;

    /** Keep-out buffer shown around DANGER areas — matches BotWalker.keepTiles
     *  so what you see is exactly what the walker avoids. */
    public static final int DANGER_BUFFER_TILES = 12;
    private MCache.RectOverlay bufferOl = null;
    private final MCache.OverlayInfo bufferInfo;

    public MarkedArea(String name, Type type, long gridId, Coord gridOffset, Coord size) {
        this.name = name;
        this.type = type;
        this.gridId = gridId;
        this.gridOffset = gridOffset;
        this.size = size;
        Color c = type.color;
        this.borderInfo = makeInfo(new Color(c.getRed(), c.getGreen(), c.getBlue(), 200));
        // Fainter ring marking the keep-out distance, beehive-radius style.
        this.bufferInfo = (type == Type.DANGER)
            ? makeInfo(new Color(c.getRed(), c.getGreen(), c.getBlue(), 90))
            : null;
    }

    /** The keep-out ring's tile area (DANGER only), or null. */
    private Area bufferArea() {
        if (type != Type.DANGER || resolvedUl == null) return null;
        return tileArea().margin(DANGER_BUFFER_TILES);
    }

    /** Exposed so other live-hazard overlays (e.g. BotAreaManager's DangerM
     *  tracker) can share the same "show" tag / maskdepth material setup. */
    public static MCache.OverlayInfo makeInfo(Color col) {
        final Material mat = new Material(new BaseColor(col), States.maskdepth);
        return new MCache.OverlayInfo() {
            public Collection<String> tags() {
                return Arrays.asList("show");
            }

            public Material mat() {
                return mat;
            }
        };
    }

    /** Absolute tile area, or null if unresolved. */
    public Area tileArea() {
        if (resolvedUl == null) return null;
        return Area.sized(resolvedUl, size);
    }

    /** Center of the area in world (map) coordinates, or null if unresolved. */
    public Coord2d centerWorld() {
        if (resolvedUl == null) return null;
        return new Coord2d(
            (resolvedUl.x + size.x / 2.0) * MCache.tilesz.x,
            (resolvedUl.y + size.y / 2.0) * MCache.tilesz.y);
    }

    /** Point on the area's world rectangle closest to {@code p}, or null if unresolved. */
    public Coord2d nearestWorld(Coord2d p) {
        if (resolvedUl == null) return null;
        double x0 = resolvedUl.x * MCache.tilesz.x;
        double y0 = resolvedUl.y * MCache.tilesz.y;
        double x1 = (resolvedUl.x + size.x) * MCache.tilesz.x;
        double y1 = (resolvedUl.y + size.y) * MCache.tilesz.y;
        double cx = Math.max(x0, Math.min(p.x, x1));
        double cy = Math.max(y0, Math.min(p.y, y1));
        return new Coord2d(cx, cy);
    }

    public boolean containsTile(Coord tc) {
        Area a = tileArea();
        return a != null && a.contains(tc);
    }

    /**
     * Is world point {@code wp} inside this area expanded by {@code keepTiles}?
     * Rectangular (matches the buffer ring drawn in the world), so the walker's
     * keep-out and the visible red buffer are the exact same shape.
     */
    public boolean withinKeepTiles(Coord2d wp, double keepTiles) {
        Area a = tileArea();
        if (a == null) return false;
        return a.margin((int) Math.ceil(keepTiles)).contains(wp.floor(MCache.tilesz));
    }

    /**
     * Re-anchor to a freshly computed absolute position. Grid absolute coords
     * are NOT stable across level transitions (leaving and re-entering a cave
     * re-anchors the session coordinate space), so the manager recomputes
     * gridUl+offset every resolve pass and pushes updates through here; the
     * overlay is moved in place rather than left at the stale coordinates.
     */
    public void reanchor(MCache map, Coord newUl, boolean overlaysVisible) {
        if (newUl.equals(resolvedUl)) return;
        resolvedUl = newUl;
        if (borderOl != null) {
            borderOl.update(tileArea());
            if (bufferOl != null)
                bufferOl.update(bufferArea());
        } else if (overlaysVisible) {
            showOverlay(map);
        }
    }

    /** Grid vanished (level change): absolute coords are meaningless now. */
    public void invalidate(MCache map) {
        resolvedUl = null;
        hideOverlay(map);
    }

    /** Attach overlays to the map once resolved. Idempotent. */
    public void showOverlay(MCache map) {
        if (resolvedUl == null || borderOl != null) return;
        // A single full-area overlay renders as one thin perimeter line
        // (MapMesh.olmod draws edges only where a tile's neighbour is outside
        // the overlay), giving a clean wireframe rather than a thick band.
        borderOl = map.new RectOverlay(borderInfo, tileArea());
        map.add(borderOl);
        // DANGER: fainter outer ring at the walker's keep-out distance, so the
        // buffer the bot respects is visible in the world (beehive-radius style).
        if (bufferInfo != null) {
            bufferOl = map.new RectOverlay(bufferInfo, bufferArea());
            map.add(bufferOl);
        }
    }

    public void hideOverlay(MCache map) {
        if (borderOl != null) {
            map.remove(borderOl);
            borderOl = null;
        }
        if (bufferOl != null) {
            map.remove(bufferOl);
            bufferOl = null;
        }
    }

    public boolean overlayShown() {
        return borderOl != null;
    }

    /** Short tag shown in the world and as a list prefix, e.g. "#03". */
    public String tag() {
        return String.format("#%02d", id);
    }

    /** Full label for the UI list, e.g. "#03 Water (Water, 2x3)". */
    public String displayName() {
        return tag() + " " + name + " (" + type.label + ", " + size.x + "x" + size.y + ")";
    }

    // ── Serialization ────────────────────────────────────────────────────────
    // v2|id|gridId|offX|offY|w|h|type|name   (v1 had no id — still read for compat)

    public String serialize() {
        return "v2|" + id + "|" + gridId + "|" + gridOffset.x + "|" + gridOffset.y + "|"
            + size.x + "|" + size.y + "|" + type.name() + "|"
            + name.replace("|", "/");
    }

    public static MarkedArea deserialize(String line) {
        try {
            String[] p = line.split("\\|");
            MarkedArea a;
            if (p[0].equals("v2")) {
                int id = Integer.parseInt(p[1]);
                long gridId = Long.parseLong(p[2]);
                Coord off = new Coord(Integer.parseInt(p[3]), Integer.parseInt(p[4]));
                Coord sz = new Coord(Integer.parseInt(p[5]), Integer.parseInt(p[6]));
                Type type = Type.valueOf(p[7]);
                String name = p.length > 8 ? p[8] : type.label;
                a = new MarkedArea(name, type, gridId, off, sz);
                a.id = id;
            } else if (p[0].equals("v1")) {
                long gridId = Long.parseLong(p[1]);
                Coord off = new Coord(Integer.parseInt(p[2]), Integer.parseInt(p[3]));
                Coord sz = new Coord(Integer.parseInt(p[4]), Integer.parseInt(p[5]));
                Type type = Type.valueOf(p[6]);
                String name = p.length > 7 ? p[7] : type.label;
                a = new MarkedArea(name, type, gridId, off, sz); // id assigned by manager
            } else {
                return null;
            }
            return a;
        } catch (Exception e) {
            return null;
        }
    }
}
