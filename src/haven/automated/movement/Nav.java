package haven.automated.movement;

import haven.Coord;
import haven.Coord2d;
import haven.Gob;
import haven.Loading;
import haven.MCache;
import haven.ResDrawable;
import haven.Resource;
import haven.Tiler;
import haven.automated.helpers.HitBoxes;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.PriorityQueue;

/**
 * The single traversability model — terrain, cliffs, object hitboxes and
 * hazards merged into one window-local cost grid, at sub-tile resolution.
 *
 * This replaces the two disagreeing world models the old stack had (a tile-level
 * A* that knew cliffs but no objects, and a visibility graph that knew objects
 * but no cliffs). Everything that can stop or discourage a step is expressed the
 * same way here, so no layer above has to special-case any of it.
 *
 * A uniform grid — not the visibility graph the old local pathfinder used —
 * because the graph costs O(V^2) line-of-sight walks to build and must be
 * rebuilt whenever anything moves. That expense is exactly what forced the old
 * plan-once-then-execute-blindly design. A grid is rebuilt by stamping, which is
 * proportional to obstacle area rather than window area, so it is cheap enough
 * to redo several times a second and therefore cheap enough to REACT.
 *
 * Buffers are allocated once and reused; {@link #rebuild} overwrites in place.
 * Not thread-safe: one Nav per walking thread.
 */
public class Nav {
    /** Sub-tile resolution. 4 gives 2.75-unit cells — fine enough to fit through
     *  doorways, coarse enough that a 57-tile window stays a ~52k-cell array. */
    public static final int CELLS_PER_TILE = 4;
    public static final double CELL = MCache.tilesz.x / CELLS_PER_TILE;

    /* The body radius obstacles are grown by now comes from the active
     * MoveProfile — see MoveProfile.FOOT_RADIUS for the on-foot value — because
     * it changes when the character picks up a cart. */

    /** Cliffs are climbable but cost this many extra cells to cross, so a
     *  reasonable detour wins and a necessary climb still happens. */
    public double cliffCost = 160;

    /** Peak added cost at the edge of a hazard's hard ring, in cells of detour. */
    public double hazardWeight = 90;

    /**
     * Comfort margin. Routes are nudged toward the middle of open ground rather
     * than scraping along obstacle faces, because the client's idea of an
     * obstacle's extent is never exactly the server's — and a path that shaves a
     * corner is precisely the one where the server stops you dead and the walk
     * degenerates into nudge-nudge-nudge-give-up.
     *
     * Kept deliberately weak: a genuinely narrow gap is still taken, it just
     * loses to an open route of similar length.
     */
    public double clearanceCells = 3;
    public double clearanceWeight = 10;

    /** How far ahead creature movement is predicted, and with what confidence. */
    private static final double[] PREDICT_T = {0.0, 0.7, 1.4};
    private static final double[] PREDICT_W = {1.0, 0.7, 0.45};

    private static final double SQRT2 = Math.sqrt(2);

    public final int radiusTiles, tilesAcross, cellsAcross, ncells;
    private final MCache mc;

    /** Session tile coord of the window's upper-left tile, and its world origin. */
    public Coord tileUl = Coord.z;
    private Coord2d originW = Coord2d.z;

    private final boolean[] raw;    // physical obstacles at their true extent
    /**
     * Objects only, without the terrain.
     *
     * Kept apart because the two are not charged the same body. Afloat, the
     * character walks at their own width as far as the GROUND is concerned —
     * the boat rides up onto the shore quite happily — but the hull still
     * collides with a tree standing on that shore. One radius cannot say both,
     * and using either alone is wrong in a way that stalls: the small one picks
     * landings the hull cannot reach, the large one fences off every shoreline.
     */
    private final boolean[] rawObs;
    /** Chamfer distance to the nearest OBJECT, for the hull's own clearance. */
    private final float[] clrObs;
    /** Where the window was centred, which is where the character is. */
    private Coord2d centreW = Coord2d.z;
    private final boolean[] blocked;// raw, grown by the player radius, plus hazards
    private final float[] haz;      // hazard cost
    private final float[] pen;      // progress-penalty cost
    private final float[] clr;      // cells to nearest raw obstacle, capped
    private final float[] clrCost;  // comfort cost derived from clr
    private final boolean[] tileBlk;
    private final float[] tileZ;
    private final float[] tileBreak;
    /** Per-tile edge breaks: north edge and west edge, from {@link Cliffs}. */
    private final boolean[] tileBrkN, tileBrkW;
    /** Ridge tiles, held back until portal mouths have been carved out of them. */
    private final boolean[] tileCliff;

    // A* scratch, reused across replans.
    private final double[] gsc;
    private final int[] parent;
    private final boolean[] closed;
    private int stamp = 0;
    private final int[] seen;

    public Nav(MCache mc, int radiusTiles) {
        this.mc = mc;
        this.radiusTiles = radiusTiles;
        this.tilesAcross = (radiusTiles * 2) + 1;
        this.cellsAcross = tilesAcross * CELLS_PER_TILE;
        this.ncells = cellsAcross * cellsAcross;
        raw = new boolean[ncells];
        rawObs = new boolean[ncells];
        clrObs = new float[ncells];
        blocked = new boolean[ncells];
        haz = new float[ncells];
        pen = new float[ncells];
        clr = new float[ncells];
        clrCost = new float[ncells];
        tileBlk = new boolean[tilesAcross * tilesAcross];
        tileZ = new float[tilesAcross * tilesAcross];
        tileBreak = new float[tilesAcross * tilesAcross];
        tileBrkN = new boolean[tilesAcross * tilesAcross];
        tileBrkW = new boolean[tilesAcross * tilesAcross];
        tileCliff = new boolean[tilesAcross * tilesAcross];
        gsc = new double[ncells];
        parent = new int[ncells];
        closed = new boolean[ncells];
        seen = new int[ncells];
    }

    // ── Coordinate helpers ───────────────────────────────────────────────────

    public int cx(double wx) { return (int) Math.floor((wx - originW.x) / CELL); }
    public int cy(double wy) { return (int) Math.floor((wy - originW.y) / CELL); }

    public boolean inside(int cxi, int cyi) {
        return cxi >= 0 && cyi >= 0 && cxi < cellsAcross && cyi < cellsAcross;
    }

    public int idx(int cxi, int cyi) { return (cyi * cellsAcross) + cxi; }

    /** Cell index for a world point, or -1 if outside the window. */
    public int cellAt(Coord2d w) {
        int a = cx(w.x), b = cy(w.y);
        return inside(a, b) ? idx(a, b) : -1;
    }

    /** North-west corner of the window, in world units. */
    public Coord2d originWorld() { return originW; }

    /** Width of the window, in world units. */
    public double spanWorld() { return cellsAcross * CELL; }

    public Coord2d world(int i) {
        int a = i % cellsAcross, b = i / cellsAcross;
        return new Coord2d(originW.x + ((a + 0.5) * CELL), originW.y + ((b + 0.5) * CELL));
    }

    public boolean blocked(int i) { return blocked[i]; }

    /**
     * Obstacles at their true extent, with nothing grown onto them.
     *
     * {@link #blocked} has the walker's own radius baked in, which is right for
     * routing the walker and wrong for asking whether some other body — a cart
     * being towed, at its own size and its own angle — fits somewhere. Testing a
     * second body against the grown grid would charge it the walker's radius on
     * top of its own.
     */
    public boolean rawAt(Coord2d w) {
        int i = cellAt(w);
        return (i < 0) || raw[i];
    }

    /**
     * Distance in world units from here to the nearest obstacle, capped.
     *
     * Also from the undilated grid, and for the same reason as {@link #rawAt}:
     * it answers "how much room is there", so a caller can ask on behalf of a
     * body whose width isn't the walker's.
     */
    public double clearanceAt(Coord2d w) {
        int i = cellAt(w);
        return (i < 0) ? 0 : clr[i] * CELL;
    }
    public double hazardAt(int i) { return haz[i]; }
    public double extraAt(int i) { return haz[i] + pen[i]; }

    /** Hazard cost at a world point, or 0 outside the window. */
    public double hazardAt(Coord2d w) {
        int i = cellAt(w);
        return i < 0 ? 0 : haz[i];
    }

    // ── Build ────────────────────────────────────────────────────────────────

    /**
     * Rebuild the window around {@code centre}. Everything is stamped fresh —
     * there is no incremental state to go stale, which is what makes this safe
     * to call at several hertz.
     */
    /** How wide we are and whether we may climb; set per rebuild. */
    private MoveProfile profile = MoveProfile.ON_FOOT;

    public MoveProfile profile() { return profile; }

    public void rebuild(Coord2d centre, List<Gob> gobs, long selfId,
                        List<Hazard> hazards, PenaltyField penalties, boolean avoidWet) {
        rebuild(centre, gobs, selfId, hazards, penalties, avoidWet, MoveProfile.ON_FOOT);
    }

    public void rebuild(Coord2d centre, List<Gob> gobs, long selfId,
                        List<Hazard> hazards, PenaltyField penalties, boolean avoidWet,
                        MoveProfile profile) {
        this.profile = (profile == null) ? MoveProfile.ON_FOOT : profile;
        this.centreW = centre;
        Coord pt = centre.floor(MCache.tilesz);
        tileUl = pt.sub(radiusTiles, radiusTiles);
        originW = new Coord2d(tileUl.x * MCache.tilesz.x, tileUl.y * MCache.tilesz.y);

        Arrays.fill(raw, false);
        Arrays.fill(rawObs, false);
        Arrays.fill(blocked, false);
        Arrays.fill(haz, 0f);
        Arrays.fill(pen, 0f);

        // Order matters. Physical obstacles are stamped at their TRUE extent
        // first, then one distance transform both grows them by the player
        // radius and yields the comfort gradient. Doing it this way instead of
        // inflating each shape as it is drawn is what lets a non-rectangular
        // obstacle keep its actual shape: you cannot expand a polygon by
        // fattening its bounding box without swallowing the gaps around it.
        terrain(avoidWet);
        cliffs(gobs);
        obstacles(gobs, selfId);
        clearance();
        hazards(hazards);
        penalties(penalties);
    }

    /**
     * Two-pass chamfer distance to the nearest blocked cell, turned into a soft
     * cost. Cheap (two linear sweeps) and it buys most of the robustness: the
     * planner stops producing routes that only work if the character is
     * pixel-perfect, which is the difference between "walks past the tree" and
     * "grinds against the tree, gives up, backtracks, tries again".
     */
    private void clearance() {
        float body = (float) (profile.radius / CELL);
        float cap = body + (float) clearanceCells + 1f;
        for (int i = 0; i < ncells; i++)
            clr[i] = raw[i] ? 0f : cap;

        final float D1 = 1f, D2 = 1.4142f;
        for (int y = 0; y < cellsAcross; y++) {
            for (int x = 0; x < cellsAcross; x++) {
                int i = idx(x, y);
                float d = clr[i];
                if (d == 0f) continue;
                if (x > 0) d = Math.min(d, clr[i - 1] + D1);
                if (y > 0) d = Math.min(d, clr[i - cellsAcross] + D1);
                if (x > 0 && y > 0) d = Math.min(d, clr[i - cellsAcross - 1] + D2);
                if (x < cellsAcross - 1 && y > 0) d = Math.min(d, clr[i - cellsAcross + 1] + D2);
                clr[i] = Math.min(d, cap);
            }
        }
        for (int y = cellsAcross - 1; y >= 0; y--) {
            for (int x = cellsAcross - 1; x >= 0; x--) {
                int i = idx(x, y);
                float d = clr[i];
                if (d == 0f) {
                    clrCost[i] = 0f;
                    // Same rule for the ground: standing on it proves it is not
                    // what is holding us.
                    if (!atUs(x, y, profile.radius)) blocked[i] = true;
                    continue;
                }
                if (x < cellsAcross - 1) d = Math.min(d, clr[i + 1] + D1);
                if (y < cellsAcross - 1) d = Math.min(d, clr[i + cellsAcross] + D1);
                if (x < cellsAcross - 1 && y < cellsAcross - 1) d = Math.min(d, clr[i + cellsAcross + 1] + D2);
                if (x > 0 && y < cellsAcross - 1) d = Math.min(d, clr[i + cellsAcross - 1] + D2);
                d = Math.min(d, cap);
                clr[i] = d;
                // Configuration space: anything the body couldn't fit into is a
                // wall, so the planner may treat the character as a point.
                //
                // Except the ground we are standing on. A hearth teleport puts
                // the character INSIDE the hearth fire's own hitbox, and a
                // minehole or a doorway can do the same — so every cell within
                // reach of the escape search is blocked, and the walker reports
                // being enclosed while standing somewhere it plainly just
                // arrived. We are demonstrably in this cell; it cannot be the
                // thing preventing us from leaving it.
                if (d < body && !atUs(x, y, profile.radius)) {
                    blocked[i] = true;
                    clrCost[i] = 0f;
                    continue;
                }
                float want = (float) clearanceCells;
                float free = d - body;
                if (free >= want) {
                    clrCost[i] = 0f;
                } else {
                    float f = 1f - (free / want);
                    clrCost[i] = (float) (clearanceWeight * f * f);
                }
            }
        }
        hullClearance();
    }

    /**
     * The hull's own clearance from OBJECTS, which is a different body.
     *
     * Afloat the character is charged their own width against the ground — a
     * boat rides up onto the shore and the walker must be allowed to plan that —
     * but the hull is still a large solid thing as far as a tree on that shore
     * is concerned. Charging the boat's width against the terrain fences off
     * every shoreline; charging the character's width against the objects picks
     * spots the hull cannot physically reach and then stalls bumping into them.
     *
     * Two passes over two masks, then. Nothing changes on foot, where the two
     * radii are the same number and this pass can only block what the first one
     * already blocked.
     */
    private void hullClearance() {
        double hull = profile.obstacleRadius;
        if (hull <= profile.radius) return;             // on foot: nothing to add
        float body = (float) (hull / CELL);
        float cap = body + 1f;
        for (int i = 0; i < ncells; i++)
            clrObs[i] = rawObs[i] ? 0f : cap;

        final float D1 = 1f, D2 = 1.4142f;
        for (int y = 0; y < cellsAcross; y++) {
            for (int x = 0; x < cellsAcross; x++) {
                int i = idx(x, y);
                float d = clrObs[i];
                if (d == 0f) continue;
                if (x > 0) d = Math.min(d, clrObs[i - 1] + D1);
                if (y > 0) d = Math.min(d, clrObs[i - cellsAcross] + D1);
                if (x > 0 && y > 0) d = Math.min(d, clrObs[i - cellsAcross - 1] + D2);
                if (x < cellsAcross - 1 && y > 0) d = Math.min(d, clrObs[i - cellsAcross + 1] + D2);
                clrObs[i] = Math.min(d, cap);
            }
        }
        for (int y = cellsAcross - 1; y >= 0; y--) {
            for (int x = cellsAcross - 1; x >= 0; x--) {
                int i = idx(x, y);
                float d = clrObs[i];
                if (d > 0f) {
                    if (x < cellsAcross - 1) d = Math.min(d, clrObs[i + 1] + D1);
                    if (y < cellsAcross - 1) d = Math.min(d, clrObs[i + cellsAcross] + D1);
                    if (x < cellsAcross - 1 && y < cellsAcross - 1)
                        d = Math.min(d, clrObs[i + cellsAcross + 1] + D2);
                    if (x > 0 && y < cellsAcross - 1)
                        d = Math.min(d, clrObs[i + cellsAcross - 1] + D2);
                    d = Math.min(d, cap);
                    clrObs[i] = d;
                }
                // Except where we already are.
                //
                // Something overlapping us cannot be the thing preventing us
                // from moving — we are demonstrably in it. Without this
                // exemption a hull sitting on any object at all (its own cargo,
                // whatever the shore has drifted against it) blocks its own
                // start cell and every cell the escape search can reach, and
                // the walker reports being enclosed while floating in the open.
                // The terrain pass has never had this problem because terrain
                // cannot be somewhere we are standing.
                if (d < body && !atUs(x, y, hull)) blocked[i] = true;
            }
        }
    }

    /** Is this cell inside the body we already occupy? */
    private boolean atUs(int x, int y, double within) {
        double wx = originW.x + ((x + 0.5) * CELL);
        double wy = originW.y + ((y + 0.5) * CELL);
        return Math.hypot(wx - centreW.x, wy - centreW.y) <= within;
    }

    /** How much room there is from OBJECTS at a point — the figure a hull cares
     *  about, as opposed to {@link #clearanceAt}, which counts the terrain too. */
    public double objectClearanceAt(Coord2d w) {
        int i = cellAt(w);
        return (i < 0) ? 0 : clrObs[i] * CELL;
    }

    /** Tile passability and the height data cliff edges are derived from. */
    private void terrain(boolean avoidWet) {
        for (int ty = 0; ty < tilesAcross; ty++) {
            for (int tx = 0; tx < tilesAcross; tx++) {
                int ti = (ty * tilesAcross) + tx;
                Coord tc = tileUl.add(tx, ty);
                boolean blk;
                float z = 0, bz = Float.POSITIVE_INFINITY;
                try {
                    int t = mc.gettile(tc);
                    Resource res = mc.tilesetr(t);
                    // Afloat the rules invert — water is the floor and land is
                    // the wall — so both readings go through one question
                    // rather than a conditional here and a different one in
                    // the global planner. On foot this is the same test it has
                    // always been.
                    blk = (res == null)
                        || !Terrain.passable(res.name, profile.afloat, avoidWet);
                    z = (float) mc.getfz(tc);
                    Tiler tl = mc.tiler(t);
                    if (tl instanceof haven.resutil.Ridges.RidgeTile)
                        bz = (float) ((haven.resutil.Ridges.RidgeTile) tl).breakz();
                } catch (Loading l) {
                    blk = true;     // unloaded map is impassable until it streams in
                } catch (RuntimeException e) {
                    blk = true;
                }
                // A ridge tile is solid over its whole area, exactly as the
                // client's cliff highlight paints it -- see Cliffs. Recorded
                // rather than stamped, because a cave mouth is a hole in one.
                tileCliff[ti] = !blk && Cliffs.tile(mc, tc);
                tileBlk[ti] = blk;
                tileZ[ti] = z;
                tileBreak[ti] = bz;
                tileBrkN[ti] = Cliffs.horiz(mc, tc);
                tileBrkW[ti] = Cliffs.vert(mc, tc);
                if (blk) {
                    int c0x = tx * CELLS_PER_TILE, c0y = ty * CELLS_PER_TILE;
                    for (int dy = 0; dy < CELLS_PER_TILE; dy++)
                        for (int dx = 0; dx < CELLS_PER_TILE; dx++)
                            raw[idx(c0x + dx, c0y + dy)] = true;
                }
            }
        }
    }

    /**
     * Ridge tiles become wall — except where a portal is cut into one.
     *
     * A cave mouth is a hole in a cliff face, and the shelf it opens onto is
     * usually ridge tiles too. Blocking every ridge tile therefore seals the
     * only ground the mouth can be approached from, and the router answers by
     * snapping the goal to whatever open cell it can find, which is over the
     * top or round the back.
     *
     * Only the tiles at the MOUTH'S OWN HEIGHT are opened. Carving a plain
     * radius around the gob instead punches a hole straight through the cliff
     * and hands the router a legitimate-looking route in over the roof — the
     * back entrance that does not exist. The shelf outside a cave is level with
     * it; the ground on top of it is a cliff's height above, which is the same
     * test that picks the mouth's front in the first place.
     */
    private void cliffs(List<Gob> gobs) {
        List<Coord2d> mouths = new ArrayList<>();
        if (gobs != null) {
            for (Gob g : gobs) {
                try {
                    Resource res = g.getres();
                    if (res != null && haven.automated.world.Portals.isPortalRes(res.name))
                        mouths.add(g.rc);
                } catch (RuntimeException e) {      // includes Loading
                }
            }
        }
        double carve = MOUTH_CARVE_TILES * MCache.tilesz.x;
        for (int ty = 0; ty < tilesAcross; ty++) {
            for (int tx = 0; tx < tilesAcross; tx++) {
                int ti = (ty * tilesAcross) + tx;
                if (!tileCliff[ti]) continue;
                double cx = (tileUl.x + tx + 0.5) * MCache.tilesz.x;
                double cy = (tileUl.y + ty + 0.5) * MCache.tilesz.y;
                boolean doorway = false;
                Coord2d here = new Coord2d(cx, cy);
                for (Coord2d m : mouths) {
                    if (Math.hypot(m.x - cx, m.y - cy) > carve) continue;
                    if (!level(here, m)) continue;
                    doorway = true;
                    break;
                }
                if (doorway) continue;
                tileBlk[ti] = true;
                int c0x = tx * CELLS_PER_TILE, c0y = ty * CELLS_PER_TILE;
                for (int dy = 0; dy < CELLS_PER_TILE; dy++)
                    for (int dx = 0; dx < CELLS_PER_TILE; dx++)
                        raw[idx(c0x + dx, c0y + dy)] = true;
            }
        }
    }

    /** Is this ground at the same height as the mouth, rather than above it? */
    private boolean level(Coord2d a, Coord2d b) {
        try {
            return Math.abs(mc.zsurf.getz(a) - mc.zsurf.getz(b)) <= MOUTH_Z_TOLERANCE;
        } catch (RuntimeException e) {      // includes Loading
            return false;
        }
    }

    /** How far around a portal the cliff is treated as opened. */
    private static final double MOUTH_CARVE_TILES = 3.5;
    /** Height slack between a mouth and its own shelf. */
    private static final double MOUTH_Z_TOLERANCE = 5.0;

    private void mark(int cx, int cy) {
        if (inside(cx, cy)) raw[idx(cx, cy)] = true;
    }

    /**
     * Stamp object hitboxes, grown by the player radius. Cost is proportional to
     * the area actually covered, not to the window, which is why this is
     * affordable every replan.
     */
    private void obstacles(List<Gob> gobs, long selfId) {
        double lim = (radiusTiles + 4) * MCache.tilesz.x;
        Coord2d wc = new Coord2d(originW.x + (cellsAcross * CELL / 2),
                                 originW.y + (cellsAcross * CELL / 2));
        for (Gob gob : gobs) {
            if (gob.id == selfId) continue;
            // The cart we're pulling travels with us; planning around it would
            // wall us in with our own vehicle.
            if (profile.ignore.contains(gob.id)) continue;
            Coord2d gc = gob.rc;
            if (gc == null || Math.abs(gc.x - wc.x) > lim || Math.abs(gc.y - wc.y) > lim)
                continue;
            String rn;
            try {
                Resource res = gob.getres();
                if (res == null || res.name == null) continue;
                rn = res.name;
            } catch (Loading l) {
                continue;
            }
            // Solid to a person is not solid to a hull. The profile knows which
            // we are; the geometry cannot.
            if (!profile.solid(rn)) continue;
            // Gob populates the box cache itself once its resource settles
            // (Gob.updateHitboxes -> HitBoxes.addHitBox). Don't force it here:
            // the uncached paths hit SQLite, and doing that on the walking
            // thread every tick would stall the control loop. A gob we don't
            // know yet is simply not an obstacle for another tick or two.
            HitBoxes.CollisionBoxSecondary[] boxes = HitBoxes.collisionBoxMap.get(rn);
            if (boxes == null) continue;
            Boolean live = liveHitable(gob, rn);
            // Force-solid is for RIGS only.
            //
            // A gob whose only collision layer is a non-hitable one is usually
            // a footprint — where a thing may not be BUILT — rather than a
            // wall. Forcing those solid was added so a cart would go round a
            // hearth fire, and it does; the cost is that it also fences a
            // person off from something they can run straight through, which is
            // how a hearth teleport ended with the walker reporting enclosed.
            //
            // Whether it is in the way is a question about the body, not about
            // the resource: on foot, no; towing or riding, yes.
            boolean force = !anyHitable(boxes) && solidWhenNothingIs(rn) && profile.rig;
            for (HitBoxes.CollisionBoxSecondary box : boxes) {
                boolean hit = (live != null) ? live : (box.hitAble || force);
                if (!hit || box.coords == null || box.coords.length < 2) continue;
                stampShape(gc, gob.a, box.coords, true);
            }
        }
    }

    /**
     * Collision whose answer depends on the gob's CURRENT state rather than on
     * its resource, or null to use the cached value.
     *
     * {@link HitBoxes} keys its cache by resource name and bakes the answer in
     * at first sighting — including, via checkHitAble, whether a gate happened
     * to be open at the time. That verdict is then persisted to hitboxes.db and
     * reused for every gate forever. A shut gate is a very large obstacle to be
     * wrong about, so state-dependent collision is re-read per gob, per rebuild.
     */
    /**
     * Should a gob with no hitable box at all be treated as solid anyway?
     *
     * {@link HitBoxes#checkHitAble} clears the flag for obstacle layers tagged
     * "build" or "ext". That is right for what those tags usually mark — the
     * footprint saying where another building may not be placed, which is a
     * planning rule and not a wall. It is wrong whenever a gob's only collision
     * description happens to carry one of those tags, and then the gob becomes a
     * ghost: parked carts first, hearth fires next, and no reason to think the
     * list ends there.
     *
     * So the question is asked of the shape of the evidence rather than of the
     * resource name. A gob the cache has geometry for, none of which it will
     * admit to being solid, is far more likely to be something whose flag was
     * cleared by that one rule than something genuinely walk-through — and of
     * the two ways to be wrong, believing the geometry is the one that does not
     * end with a cart wedged in it. Naming resources one at a time only ever
     * finds the ones already tripped over.
     *
     * Applied only when NOTHING on the gob is hitable, because a gob's boxes are
     * not interchangeable: a mine hole has a wide outer box you walk over freely
     * and a small inner one you do not, and forcing all of them solid would wall
     * off the ground around every hole in the world.
     */
    static boolean solidWhenNothingIs(String rn) {
        return true;
    }

    /** True if any of a gob's boxes are collidable in their own right. */
    static boolean anyHitable(HitBoxes.CollisionBoxSecondary[] boxes) {
        if (boxes == null) return false;
        for (HitBoxes.CollisionBoxSecondary b : boxes)
            if (b.hitAble) return true;
        return false;
    }

    static Boolean liveHitable(Gob gob, String rn) {
        if (!rn.endsWith("gate")) return null;
        try {
            ResDrawable rd = gob.getattr(ResDrawable.class);
            if (rd == null) return null;
            return rd.sdt.checkrbuf(0) != 1;    // rbuf[0] == 1 means open
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Rasterise one collision shape at its true extent.
     *
     * Obstacle layers carry arbitrary polygons ({@code Resource.Obstacle.p} is
     * {@code Coord2d[][]}), so reducing them to a bounding box — as the old
     * local pathfinder did, and as this did until now — turns every L-shaped
     * building, angled palisade and narrow-trunked tree into a solid rectangle,
     * sealing gaps that are genuinely walkable. That is most of what "struggles
     * around complicated gobs" amounts to.
     */
    /**
     * A cached hitbox entry as an actual polygon.
     *
     * Entries do not all arrive in the same shape. Two points are a min/max
     * pair describing a rectangle, and some four-point entries store their
     * corners in an order that traces a bowtie rather than a box. Both are
     * axis-aligned rectangles, so the bounding box is exact for them and a
     * faithful reading of the vertex list is not.
     *
     * Shared, because everything that reasons about collision has to agree on
     * what these entries mean. Reading them one way here and another way
     * somewhere else is how one planner comes to believe in a wall the other
     * cannot see.
     */
    static Coord2d[] shapeOf(Coord2d[] pts) {
        if (pts == null || pts.length < 2) return null;
        if (pts.length == 2 || !ordered(pts)) {
            double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE;
            double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
            for (Coord2d p : pts) {
                minX = Math.min(minX, p.x); minY = Math.min(minY, p.y);
                maxX = Math.max(maxX, p.x); maxY = Math.max(maxY, p.y);
            }
            return new Coord2d[] { new Coord2d(minX, minY), new Coord2d(maxX, minY),
                                   new Coord2d(maxX, maxY), new Coord2d(minX, maxY) };
        }
        return pts;
    }

    private void stampShape(Coord2d gc, double angle, Coord2d[] pts, boolean objects) {
        double cos = Math.cos(angle), sin = Math.sin(angle);
        Coord2d[] shape = shapeOf(pts);
        if (shape == null) return;
        double[] px = new double[shape.length], py = new double[shape.length];
        for (int i = 0; i < shape.length; i++) { px[i] = shape[i].x; py[i] = shape[i].y; }

        int n = px.length;
        double[] qx = new double[n], qy = new double[n];
        double bbMinX = Double.MAX_VALUE, bbMinY = Double.MAX_VALUE;
        double bbMaxX = -Double.MAX_VALUE, bbMaxY = -Double.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            qx[i] = gc.x + (px[i] * cos) - (py[i] * sin);
            qy[i] = gc.y + (px[i] * sin) + (py[i] * cos);
            bbMinX = Math.min(bbMinX, qx[i]); bbMinY = Math.min(bbMinY, qy[i]);
            bbMaxX = Math.max(bbMaxX, qx[i]); bbMaxY = Math.max(bbMaxY, qy[i]);
        }

        // An obstacle we are standing INSIDE is not stamped at all.
        //
        // A hearth teleport lands the character in the middle of the hearth
        // fire's own footprint, and a minehole or a doorway can do the same.
        // Exempting the single cell under our feet is not enough: the shape is
        // wider than one cell, so every neighbour is blocked too and the router
        // has nowhere to go — the walker reports being enclosed while standing
        // somewhere it has just arrived, with zero clearance in every direction.
        //
        // Whatever we are inside is demonstrably not stopping us being there,
        // so it cannot be what stops us leaving. Dropping the whole shape gives
        // a way out; putting it back costs nothing, because the moment we step
        // clear of it the test stops passing and it is solid again.
        if (inPoly(qx, qy, centreW.x, centreW.y)) return;

        // An obstacle we are standing INSIDE is not stamped at all.
        //
        // A hearth teleport lands the character within the hearth fire's own
        // outline, and a minehole or a doorway can do the same. Exempting the
        // single cell under our feet does not help: the outline covers whatever
        // it covers, so the neighbours are blocked too and the router has
        // nowhere to go — the walker reports being enclosed while standing
        // somewhere it has just arrived, with zero clearance in every direction.
        //
        // Tested against the polygon itself rather than against any assumption
        // about its size or shape. Whatever we are inside is demonstrably not
        // stopping us being there, so it cannot be what stops us leaving.
        // Dropping the whole shape gives a way out, and putting it back costs
        // nothing: the moment we step clear the test stops passing and it is
        // solid again.
        if (inPoly(qx, qy, centreW.x, centreW.y)) return;

        int x0 = Math.max(0, cx(bbMinX)), x1 = Math.min(cellsAcross - 1, cx(bbMaxX));
        int y0 = Math.max(0, cy(bbMinY)), y1 = Math.min(cellsAcross - 1, cy(bbMaxY));
        for (int b = y0; b <= y1; b++) {
            double wy = originW.y + ((b + 0.5) * CELL);
            for (int a = x0; a <= x1; a++) {
                double wx = originW.x + ((a + 0.5) * CELL);
                if (inPoly(qx, qy, wx, wy)) {
                    raw[idx(a, b)] = true;
                    if (objects) rawObs[idx(a, b)] = true;
                }
            }
        }
    }

    /**
     * Are these vertices a usable traversal order? Cached four-corner entries
     * are sometimes stored as (min, max, maxX/minY, minX/maxY), which is a
     * bowtie rather than a rectangle; consistent winding tells the two apart.
     */
    private static boolean ordered(Coord2d[] pts) {
        if (pts.length < 3) return false;
        if (pts.length > 4) return true;        // genuine obstacle polygons
        boolean neg = false, pos = false;
        for (int i = 0; i < pts.length; i++) {
            Coord2d a = pts[i], b = pts[(i + 1) % pts.length], c = pts[(i + 2) % pts.length];
            double cross = ((b.x - a.x) * (c.y - b.y)) - ((b.y - a.y) * (c.x - b.x));
            if (cross < 0) neg = true;
            else if (cross > 0) pos = true;
            if (neg && pos) return false;
        }
        return true;
    }

    /** Crossing-number containment; handles convex and concave polygons alike. */
    private static boolean inPoly(double[] qx, double[] qy, double px, double py) {
        boolean in = false;
        for (int i = 0, j = qx.length - 1; i < qx.length; j = i++) {
            if (((qy[i] > py) != (qy[j] > py))
                && (px < (((qx[j] - qx[i]) * (py - qy[i])) / (qy[j] - qy[i])) + qx[i]))
                in = !in;
        }
        return in;
    }

    /**
     * Stamp hazards as a cost gradient. Only the present moment can hard-block;
     * predicted positions add cost but never build walls, because an animal that
     * might walk somewhere must not be allowed to trap us there.
     */
    private void hazards(List<Hazard> hazards) {
        double horizon = PREDICT_T[PREDICT_T.length - 1];
        for (Hazard h : hazards) {
            Coord2d c = h.centre();
            double reach = h.reach(horizon);
            int x0 = Math.max(0, cx(c.x - reach)), x1 = Math.min(cellsAcross - 1, cx(c.x + reach));
            int y0 = Math.max(0, cy(c.y - reach)), y1 = Math.min(cellsAcross - 1, cy(c.y + reach));
            double hard = h.hardRadius(), soft = Math.max(h.softRadius(), hard + 1e-6);
            double span = soft - hard;

            // Stationary hazards need only the present sample; predicting three
            // times over a 20-tile radius is most of the cost and buys nothing
            // for something that isn't going anywhere.
            int samples = h.moves() ? PREDICT_T.length : 1;
            double reach2 = reach * reach;

            for (int b = y0; b <= y1; b++) {
                double wy = originW.y + ((b + 0.5) * CELL);
                double dy = wy - c.y;
                for (int a = x0; a <= x1; a++) {
                    double wx = originW.x + ((a + 0.5) * CELL);
                    double dx = wx - c.x;
                    if ((dx * dx) + (dy * dy) > reach2) continue;   // cheap round cull
                    double add = 0;
                    for (int k = 0; k < samples; k++) {
                        double d = h.distAt(wx, wy, PREDICT_T[k]);
                        if (d >= soft) continue;
                        double f;
                        if (d <= hard) {
                            // Only the present may build a wall. A place an
                            // animal MIGHT walk to must not be allowed to trap us.
                            if (k == 0) blocked[idx(a, b)] = true;
                            f = 1.0;
                        } else {
                            f = 1.0 - ((d - hard) / span);
                        }
                        add = Math.max(add, hazardWeight * f * f * PREDICT_W[k]);
                    }
                    if (add > 0) {
                        int i = idx(a, b);
                        if (add > haz[i]) haz[i] = (float) add;
                    }
                }
            }
        }
    }

    private void penalties(PenaltyField penalties) {
        if (penalties == null) return;
        for (PenaltyField.Entry e : penalties.live()) {
            int tx = e.tile.x - tileUl.x, ty = e.tile.y - tileUl.y;
            if (tx < 0 || ty < 0 || tx >= tilesAcross || ty >= tilesAcross) continue;
            int c0x = tx * CELLS_PER_TILE, c0y = ty * CELLS_PER_TILE;
            for (int dy = 0; dy < CELLS_PER_TILE; dy++)
                for (int dx = 0; dx < CELLS_PER_TILE; dx++)
                    pen[idx(c0x + dx, c0y + dy)] += (float) e.weight;
        }
    }

    // ── Cliff edges ──────────────────────────────────────────────────────────

    private int tileOf(int cell) {
        int a = (cell % cellsAcross) / CELLS_PER_TILE;
        int b = (cell / cellsAcross) / CELLS_PER_TILE;
        return (b * tilesAcross) + a;
    }

    /** Ridge break between two tiles, read off the edge flags {@link Cliffs} set. */
    private boolean cliff(int ta, int tb) {
        if (ta == tb) return false;
        int ax = ta % tilesAcross, ay = ta / tilesAcross;
        int bx = tb % tilesAcross, by = tb / tilesAcross;
        if (Math.abs(ax - bx) > 1 || Math.abs(ay - by) > 1) return false;
        if (ax != bx && tileBrkW[(ay * tilesAcross) + Math.max(ax, bx)]) return true;
        if (ay != by && tileBrkN[(Math.max(ay, by) * tilesAcross) + ax]) return true;
        if (ax != bx && ay != by) {             // diagonal: either leg of the corner
            if (tileBrkW[(by * tilesAcross) + Math.max(ax, bx)]) return true;
            if (tileBrkN[(Math.max(ay, by) * tilesAcross) + bx]) return true;
        }
        return false;
    }

    // ── Search ───────────────────────────────────────────────────────────────

    public static class Path {
        /** Cell indices from just after the start to the end of the route. */
        public final int[] cells;
        public final boolean reachedGoal;

        Path(int[] cells, boolean reachedGoal) {
            this.cells = cells;
            this.reachedGoal = reachedGoal;
        }

        public boolean any() { return cells.length > 0; }

        /** The first {@code n} steps of this plan and no more. Never claims to
         *  reach the goal, because by construction it stops short of it. */
        public Path prefix(int n) {
            int k = Math.max(0, Math.min(n, cells.length));
            return new Path(java.util.Arrays.copyOf(cells, k), false);
        }
    }

    /**
     * Nearest non-blocked cell to {@code from}, breadth-first. Standing inside an
     * obstacle or a hazard ring is normal (an animal walks onto you); the old
     * pathfinder gave up here, so recovery had to be written by hand upstream.
     */
    /**
     * The nearest standable cell to {@code from} that can be reached from
     * {@code start} — our side of whatever is in the way.
     *
     * {@link #nearestFree} rings outward and takes the first unblocked cell it
     * meets, wherever it happens to be. When the point being aimed at sits
     * inside an object — the middle of an area marked for the cupboards in it,
     * say — the first free cell in that scan is very often the one BEHIND the
     * object. A* is then asked for a route into a pocket on the far side, finds
     * none, and the walker reports no way through while standing a couple of
     * tiles away with a clear approach to the near face.
     *
     * So candidates are also required to be on this side of it. The check costs
     * nothing in the ordinary case, where the first candidate is reachable and
     * this returns exactly what {@link #nearestFree} would have.
     *
     * @return -1 if nothing near it is reachable, leaving the caller to fall
     *         back rather than pretending.
     */
    public int nearestFreeFrom(int start, int from, int maxRadiusCells) {
        if (from < 0 || start < 0) return -1;
        if (!blocked[from] && !sealedBetween(start, from)) return from;
        int sx = from % cellsAcross, sy = from / cellsAcross;
        int tried = 0;
        for (int r = 1; r <= maxRadiusCells; r++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dx = -r; dx <= r; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != r) continue;
                    int a = sx + dx, b = sy + dy;
                    if (!inside(a, b)) continue;
                    int i = idx(a, b);
                    if (blocked[i]) continue;
                    if (++tried > REACH_PROBES) return -1;   // bounded, not exhaustive
                    if (sealedBetween(start, i)) continue;
                    return i;
                }
            }
        }
        return -1;
    }

    /** How many candidate goals are worth flood-testing before giving up. */
    private static final int REACH_PROBES = 24;

    public int nearestFree(int from, int maxRadiusCells) {
        if (from < 0) return -1;
        if (!blocked[from]) return from;
        int sx = from % cellsAcross, sy = from / cellsAcross;
        for (int r = 1; r <= maxRadiusCells; r++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dx = -r; dx <= r; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != r) continue;
                    int a = sx + dx, b = sy + dy;
                    if (!inside(a, b)) continue;
                    int i = idx(a, b);
                    if (!blocked[i]) return i;
                }
            }
        }
        return -1;
    }

    /**
     * Is the ground we are standing on a closed pocket that does not contain
     * {@code goal}?
     *
     * The difference between "I can't see a way there yet" and "there is no way
     * there" is whether the free ground around us runs off the edge of this
     * window. If it does, the answer is unknown: the route out may simply be
     * further than we can see, and giving up would be wrong. If it does not —
     * the reachable ground is bounded on every side by obstacles that are
     * themselves inside the window — then we have looked at the entire pocket,
     * and no amount of waiting or replanning will find a way out of it.
     *
     * That is a walled yard, a fenced pen, or a cave chamber with no exit, and
     * it is worth answering quickly, because the alternative is a minute and a
     * half of standing in a corner before a caller upstream is told to go and
     * find another way round.
     *
     * Eight-connected on purpose: it fills more ground than a walker can strictly
     * use, so it errs towards reporting "not sealed" and leaving the slow path to
     * make the call.
     */
    /** What a flood fill from where we stand found. */
    public static final class Reach {
        /** How much free ground is connected to us, in cells. */
        public final int cells;
        /** The fill ran off the edge of the window, so it may continue. */
        public final boolean open;
        /** The goal is in it. */
        public final boolean hasGoal;

        Reach(int cells, boolean open, boolean hasGoal) {
            this.cells = cells; this.open = open; this.hasGoal = hasGoal;
        }

        /** Bounded, and the goal is outside it: provably no way there. */
        public boolean sealed() { return !open && !hasGoal; }
    }

    public Reach reach(int start, int goal) {
        if (start < 0 || blocked[start]) return new Reach(0, true, false);
        boolean[] fill = new boolean[ncells];
        int[] stack = new int[ncells];
        int sp = 0, n = 0;
        boolean open = false, hasGoal = false;
        stack[sp++] = start;
        fill[start] = true;
        while (sp > 0) {
            int c = stack[--sp];
            n++;
            if (c == goal) hasGoal = true;
            int cxi = c % cellsAcross, cyi = c / cellsAcross;
            // Reached the edge of what we can see: the pocket may well continue.
            if (cxi == 0 || cyi == 0 || cxi == cellsAcross - 1 || cyi == cellsAcross - 1) {
                open = true;
                continue;
            }
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (dx == 0 && dy == 0) continue;
                    int i = idx(cxi + dx, cyi + dy);
                    if (fill[i] || blocked[i]) continue;
                    fill[i] = true;
                    stack[sp++] = i;
                }
            }
        }
        return new Reach(n, open, hasGoal);
    }

    public boolean sealedFrom(int start, int goal) {
        return (goal >= 0) && reach(start, goal).sealed();
    }

    /**
     * Is there provably no way between these two, either way round?
     *
     * Flooding outwards from where we stand only settles the question when WE
     * are the ones shut in. Standing in open country outside a walled yard, the
     * fill runs off the edge of the window immediately and proves nothing —
     * while the thing we want is sitting inside a pocket a few tiles across that
     * would have been settled in a millisecond had anyone looked at it from the
     * other end.
     *
     * Both enclosures matter and either one is conclusive, so both get asked.
     * The second fill is only paid for when the first came back inconclusive,
     * which is the common case precisely because the world outside is large.
     */
    public boolean sealedBetween(int a, int b) {
        if (a < 0 || b < 0) return false;
        return reach(a, b).sealed() || reach(b, a).sealed();
    }

    /**
     * A* from {@code start} to {@code goal}. If the goal can't be reached inside
     * the window, returns the route to the closest approach reached instead —
     * the caller walks it and replans, which is how a partly-unknown world is
     * handled without any special case.
     */
    public Path route(int start, int goal, int budget) {
        if (start < 0 || goal < 0) return new Path(new int[0], false);
        stamp++;
        int gx = goal % cellsAcross, gy = goal / cellsAcross;

        PriorityQueue<double[]> open = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
        gsc[start] = 0;
        parent[start] = -1;
        seen[start] = stamp;
        closed[start] = false;
        open.add(new double[]{h(start, gx, gy), start});

        int best = start;
        double bestH = h(start, gx, gy);
        int expanded = 0;

        while (!open.isEmpty() && expanded < budget) {
            double[] cur = open.poll();
            int ci = (int) cur[1];
            if (closed[ci] && seen[ci] == stamp) continue;
            closed[ci] = true;
            seen[ci] = stamp;
            expanded++;

            if (ci == goal) return new Path(backtrack(start, ci), true);
            double hh = h(ci, gx, gy);
            if (hh < bestH) { bestH = hh; best = ci; }

            int cxi = ci % cellsAcross, cyi = ci / cellsAcross;
            int ct = tileOf(ci);
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (dx == 0 && dy == 0) continue;
                    int a = cxi + dx, b = cyi + dy;
                    if (!inside(a, b)) continue;
                    int ni = idx(a, b);
                    if (blocked[ni]) continue;
                    boolean diag = (dx != 0) && (dy != 0);
                    if (diag) {
                        // No corner cutting: both orthogonals must be open.
                        if (blocked[idx(cxi + dx, cyi)] || blocked[idx(cxi, cyi + dy)]) continue;
                    }
                    double step = diag ? SQRT2 : 1.0;
                    int nt = tileOf(ni);
                    if (nt != ct && cliff(ct, nt)) {
                        // On foot a ridge is merely expensive; with a cart it is
                        // a wall, and no amount of detour cost expresses that.
                        if (!profile.cliffs) continue;
                        if (diag) continue;             // climbs happen straight on
                        step += cliffCost;
                    }
                    double ng = gsc[ci] + step + haz[ni] + pen[ni] + clrCost[ni];
                    if (seen[ni] == stamp && closed[ni]) continue;
                    if (seen[ni] == stamp && gsc[ni] <= ng) continue;
                    gsc[ni] = ng;
                    parent[ni] = ci;
                    seen[ni] = stamp;
                    closed[ni] = false;
                    open.add(new double[]{ng + h(ni, gx, gy), ni});
                }
            }
        }
        if (best != start) return new Path(backtrack(start, best), false);
        return new Path(new int[0], false);
    }

    private double h(int i, int gx, int gy) {
        int a = i % cellsAcross, b = i / cellsAcross;
        int dx = Math.abs(a - gx), dy = Math.abs(b - gy);
        return (dx + dy) + ((SQRT2 - 2) * Math.min(dx, dy)); // octile
    }

    private int[] backtrack(int start, int end) {
        int n = 0;
        for (int c = end; c != -1 && c != start; c = parent[c]) n++;
        int[] out = new int[n];
        int w = n - 1;
        for (int c = end; c != -1 && c != start; c = parent[c]) out[w--] = c;
        return out;
    }

    /**
     * Best place to stand to get away from hazards: a Dijkstra flood over free
     * cells scoring each by hazard cost, mildly preferring nearby ones.
     *
     * Fleeing is not a subsystem here — it is this same grid searched with a
     * different objective, which is why it needs no separate blacklists,
     * retry counters or corner-escape heuristics.
     */
    public int refuge(int start, int maxCells) {
        if (start < 0) return -1;
        stamp++;
        PriorityQueue<double[]> open = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
        gsc[start] = 0;
        parent[start] = -1;
        seen[start] = stamp;
        closed[start] = false;
        open.add(new double[]{0, start});

        int best = -1;
        double bestScore = Double.MAX_VALUE;
        int visited = 0;

        while (!open.isEmpty() && visited < maxCells) {
            double[] cur = open.poll();
            int ci = (int) cur[1];
            if (closed[ci] && seen[ci] == stamp) continue;
            closed[ci] = true;
            seen[ci] = stamp;
            visited++;

            double score = haz[ci] + (gsc[ci] * 0.12);
            if (score < bestScore) { bestScore = score; best = ci; }
            if (haz[ci] <= 0 && gsc[ci] > 0) break;      // already clear; take it

            int cxi = ci % cellsAcross, cyi = ci / cellsAcross;
            int ct = tileOf(ci);
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (dx == 0 && dy == 0) continue;
                    int a = cxi + dx, b = cyi + dy;
                    if (!inside(a, b)) continue;
                    int ni = idx(a, b);
                    if (blocked[ni]) continue;
                    boolean diag = (dx != 0) && (dy != 0);
                    if (diag && (blocked[idx(cxi + dx, cyi)] || blocked[idx(cxi, cyi + dy)]))
                        continue;
                    int nt = tileOf(ni);
                    if (nt != ct && cliff(ct, nt)) continue;   // never climb to flee
                    double ng = gsc[ci] + (diag ? SQRT2 : 1.0) + pen[ni] + clrCost[ni];
                    if (seen[ni] == stamp && (closed[ni] || gsc[ni] <= ng)) continue;
                    gsc[ni] = ng;
                    parent[ni] = ci;
                    seen[ni] = stamp;
                    closed[ni] = false;
                    open.add(new double[]{ng, ni});
                }
            }
        }
        return best;
    }

    /**
     * Can the character walk straight from {@code a} to {@code b}?
     *
     * This is the guarantee the old design lacked. A click is not a path — the
     * server walks its OWN way to wherever you clicked, so a click on the far
     * side of a bend is a click through the obstacle the plan was carefully
     * routing around. The server refuses or stalls, the client sees no movement,
     * and the whole nudge/backtrack/retry spiral follows from that one mismatch.
     *
     * Requiring line of sight through free cells (and no ridge in between) means
     * the character can always simply walk to what we clicked.
     */
    public boolean losFree(Coord2d a, Coord2d b) {
        double dist = a.dist(b);
        if (dist < 1e-6) return true;
        int steps = (int) Math.ceil(dist / (CELL * 0.4));
        int prevTile = -1;
        for (int i = 0; i <= steps; i++) {
            double t = (double) i / steps;
            double x = a.x + ((b.x - a.x) * t);
            double y = a.y + ((b.y - a.y) * t);
            int cxi = cx(x), cyi = cy(y);
            if (!inside(cxi, cyi)) return false;
            int ci = idx(cxi, cyi);
            if (blocked[ci]) return false;
            int ti = tileOf(ci);
            if (prevTile >= 0 && ti != prevTile && cliff(prevTile, ti)) return false;
            prevTile = ti;
        }
        return true;
    }

    /** Convert a cell path to world waypoints. */
    public List<Coord2d> worldPath(Path p) {
        List<Coord2d> out = new ArrayList<>(p.cells.length);
        for (int c : p.cells) out.add(world(c));
        return out;
    }
}
