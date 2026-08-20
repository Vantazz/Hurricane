package haven.automated.movement;

import haven.Coord2d;
import haven.GameUI;
import haven.Gob;
import haven.LinMove;
import haven.Loading;
import haven.Resource;
import haven.Utils;
import haven.automated.AUtils;
import haven.automated.areas.BotAreaManager;
import haven.automated.areas.MarkedArea;

import java.util.ArrayList;
import java.util.List;

/**
 * The standard hazard sources, and the collector that gathers them.
 *
 * Adding a new kind of thing to avoid means adding a {@link Source} here — the
 * planner, the steering loop and the cost model all stay untouched. That's the
 * difference between a configured policy and a hard-coded special case.
 */
public class Hazards {

    /** Supplies live hazards. Register extra ones on {@link Steersman#sources}. */
    public interface Source {
        void collect(List<Hazard> out);
    }

    // ── What is actually worth avoiding ──────────────────────────────────────

    /**
     * Creatures the avoidance ignores, whatever the aggro list says.
     *
     * {@link AUtils#potentialAggroTargets} answers a different question from the
     * one the walker is asking. It is the list of things a player might
     * reasonably swing at, and it is right for that — but "could be attacked"
     * and "is worth planning a detour around" are not the same set, and the
     * gap between them is paid for in route quality. A fox will not trouble a
     * grown character and ants will not trouble anybody, yet every one of them
     * punches a keep-out hole in the local grid, bends routes around ground that
     * is perfectly safe, and — because a bot standing still checks the wider
     * alarm radius between every action — makes work stop and back away from a
     * fox trotting past.
     *
     * Subtracted here rather than deleted from the aggro list, because the aggro
     * bots still want to be able to target them. One list, two readings, and
     * this is the one that means "get out of the way of".
     *
     * <p><b>The anthill soldiers stay.</b> {@code queenant}, {@code warriorant},
     * {@code royalguardant} and {@code redants} are not the ants that wander
     * through a meadow; they are what lives down an anthill and they will kill a
     * character who stands next to one. The client's own list already groups
     * them apart from {@code ants/ants} for that reason, and this game is
     * permadeath — so "ants" here means the critter, and anything wanting the
     * soldiers gone too has to say so on purpose.
     *
     * Live and mutable: add or remove a resource name and the next planning pass
     * uses it. No rebuild.
     */
    public static final java.util.Set<String> ignored =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    static {
        ignored.add("gfx/kritter/ants/ants");
        ignored.add("gfx/kritter/fox/fox");
    }

    /**
     * Is this creature worth planning around?
     *
     * The one place the question is answered, so the framework walker, the old
     * walker and anything written later cannot end up disagreeing about which
     * animals matter — which would show as a route that avoids a fox and a
     * bot that walks straight past one, or the reverse.
     */
    public static boolean dangerous(String resName) {
        return resName != null
            && !ignored.contains(resName)
            && AUtils.potentialAggroTargets.contains(resName);
    }

    // ── Implementations ──────────────────────────────────────────────────────

    /** A moving creature. Predicts forward along its actual velocity vector. */
    public static class Mob implements Hazard {
        public final Coord2d pos;
        public final Coord2d vel;   // world units/sec; zero if standing still
        public final double hard, soft;
        public final String name;

        public Mob(Coord2d pos, Coord2d vel, double hardTiles, double softTiles, String name) {
            this.pos = pos;
            this.vel = vel;
            this.hard = hardTiles * TILE;
            this.soft = softTiles * TILE;
            this.name = name;
        }

        public double distAt(double x, double y, double t) {
            return Math.hypot(x - (pos.x + (vel.x * t)), y - (pos.y + (vel.y * t)));
        }

        public double hardRadius() { return hard; }
        public double softRadius() { return soft; }
        public Coord2d centre() { return pos; }

        public boolean moves() { return vel.abs() > 0.5; }

        public double reach(double horizon) {
            return soft + (vel.abs() * horizon);
        }

        public String label() { return name; }
    }

    /** A fixed point — the DangerM mouse probe, or any one-off marker. */
    public static class Point implements Hazard {
        public final Coord2d pos;
        public final double hard, soft;
        private final String name;

        public Point(Coord2d pos, double hardTiles, double softTiles, String name) {
            this.pos = pos;
            this.hard = hardTiles * TILE;
            this.soft = softTiles * TILE;
            this.name = name;
        }

        public double distAt(double x, double y, double t) { return Math.hypot(x - pos.x, y - pos.y); }
        public double hardRadius() { return hard; }
        public double softRadius() { return soft; }
        public Coord2d centre() { return pos; }
        public String label() { return name; }
    }

    /** A marked rectangular area — distance to the rect, not to its centre. */
    public static class Rect implements Hazard {
        public final MarkedArea area;
        public final double hard, soft;

        public Rect(MarkedArea area, double hardTiles, double softTiles) {
            this.area = area;
            this.hard = hardTiles * TILE;
            this.soft = softTiles * TILE;
        }

        public double distAt(double x, double y, double t) {
            Coord2d n = area.nearestWorld(new Coord2d(x, y));
            return n == null ? Double.MAX_VALUE : Math.hypot(x - n.x, y - n.y);
        }

        public double hardRadius() { return hard; }
        public double softRadius() { return soft; }

        public Coord2d centre() {
            Coord2d c = area.centerWorld();
            return c == null ? Coord2d.z : c;
        }

        /** Rect corners can sit far from the centre; cover the whole diagonal. */
        public double reach(double horizon) {
            return soft + (Math.hypot(area.size.x, area.size.y) * TILE);
        }

        public String label() { return area.tag() + " " + area.name; }
    }

    // ── Sources ──────────────────────────────────────────────────────────────

    /**
     * Live creatures. Which resources count as dangerous stays a NAME LIST
     * ({@link AUtils#potentialAggroTargets}, less {@link #ignored}) because the
     * client genuinely has no hostility flag to derive it from — but it enters
     * the planner as one pluggable source among several rather than as an
     * inline test.
     */
    public static class Creatures implements Source {
        private final GameUI gui;
        public double hardTiles, softTiles;
        public boolean includePlayers;

        public Creatures(GameUI gui, double hardTiles, double softTiles, boolean includePlayers) {
            this.gui = gui;
            this.hardTiles = hardTiles;
            this.softTiles = softTiles;
            this.includePlayers = includePlayers;
        }

        public void collect(List<Hazard> out) {
            if (gui.map == null) return;
            long self = gui.map.plgob;
            for (Gob gob : Utils.getAllGobs(gui)) {
                if (gob.id == self) continue;
                String rn;
                try {
                    Resource res = gob.getres();
                    if (res == null || res.name == null) continue;
                    rn = res.name;
                } catch (Loading l) {
                    continue;
                }
                if (rn.equals("gfx/borka/body")) {
                    if (!includePlayers) continue;
                } else if (!dangerous(rn)) {
                    continue;
                }
                if (Boolean.TRUE.equals(gob.knocked)) continue; // KO'd or dead

                Coord2d vel = Coord2d.z;
                try {
                    LinMove lm = gob.getattr(LinMove.class);
                    if (lm != null && lm.v != null) vel = lm.v;
                } catch (RuntimeException e) {
                    // attribute churn mid-read; a zero velocity is a safe default
                }
                out.add(new Mob(gob.rc, vel, hardTiles, softTiles, shortName(rn)));
            }
        }

        private static String shortName(String res) {
            int i = res.lastIndexOf('/');
            return i < 0 ? res : res.substring(i + 1);
        }
    }

    /** User-marked DANGER rectangles, plus the mouse-tracked DangerM probe. */
    public static class MarkedDanger implements Source {
        private final GameUI gui;
        public double hardTiles, softTiles;

        public MarkedDanger(GameUI gui, double hardTiles, double softTiles) {
            this.gui = gui;
            this.hardTiles = hardTiles;
            this.softTiles = softTiles;
        }

        public void collect(List<Hazard> out) {
            BotAreaManager mgr = gui.botAreaManager;
            if (mgr == null) return;
            for (MarkedArea a : mgr.getAreas()) {
                if (a.type == MarkedArea.Type.DANGER && a.resolvedUl != null)
                    out.add(new Rect(a, hardTiles, softTiles));
            }
            if (mgr.dangerMActive()) {
                Coord2d p = mgr.dangerMPos();
                if (p != null) out.add(new Point(p, hardTiles, softTiles, "DangerM"));
            }
        }
    }

    /** Gather everything the given sources know about right now. */
    public static List<Hazard> collect(List<Source> sources) {
        List<Hazard> out = new ArrayList<>();
        for (Source s : sources) {
            try {
                s.collect(out);
            } catch (Loading l) {
                // partially-loaded world; whatever this source knows can wait a tick
            }
        }
        return out;
    }
}
