package haven.automated;

import haven.*;

import java.awt.Color;
import java.util.*;

import static haven.OCache.posres;

public class SquirrelCacheLooterBot implements Runnable {
    private final GameUI gui;
    public volatile boolean stop = false;

    private static final String CACHE_RES = "gfx/terobjs/map/squirrelcache";
    private static final Set<String> WANTED = new HashSet<>(Arrays.asList(
        "Walnut",
        "Chestnut",
        "Hazelnut",
        "Beech Nut",
        "Tuft of squirrel's finest hair"
    ));

    public SquirrelCacheLooterBot(GameUI gui) {
        this.gui = gui;
    }

    @Override
    public void run() {
        try {
            List<Gob> caches = findCaches();
            if (caches.isEmpty()) {
                if (gui.syslog != null) gui.syslog.append("No squirrel caches visible.", Color.YELLOW);
                return;
            }

            List<Gob> route = nearestNeighborTSP(caches);
            if (gui.syslog != null) gui.syslog.append("Squirrel cache looter: " + route.size() + " caches found.", Color.GREEN);

            boolean pfWasOn = OptWnd.walkWithPathFinderCheckBox.a;
            if (!pfWasOn) OptWnd.walkWithPathFinderCheckBox.set(true);

            try {
                for (Gob cache : route) {
                    if (stop) break;
                    if (!gobStillExists(cache)) continue;
                    try {
                        lootCache(cache);
                    } catch (InterruptedException e) {
                        throw e;
                    } catch (Exception e) {
                        // skip broken cache, continue route
                    }
                }
            } finally {
                if (!pfWasOn) OptWnd.walkWithPathFinderCheckBox.set(false);
            }

            if (gui.syslog != null) gui.syslog.append("Squirrel cache looter: done.", Color.GREEN);
        } catch (InterruptedException e) {
            // stopped
        } finally {
            gui.squirrelCacheLooterBot = null;
            gui.squirrelCacheLooterThread = null;
        }
    }

    // ── Discovery ────────────────────────────────────────────────────────────

    private List<Gob> findCaches() {
        List<Gob> result = new ArrayList<>();
        for (Gob gob : Utils.getAllGobs(gui)) {
            try {
                Resource res = gob.getres();
                if (res != null && res.name.equals(CACHE_RES))
                    result.add(gob);
            } catch (Loading ignored) {}
        }
        return result;
    }

    private boolean gobStillExists(Gob gob) {
        synchronized (gui.map.glob.oc) {
            for (Gob g : gui.map.glob.oc)
                if (g == gob) return true;
        }
        return false;
    }

    // ── TSP: nearest-neighbour heuristic ─────────────────────────────────────

    private List<Gob> nearestNeighborTSP(List<Gob> caches) {
        List<Gob> remaining = new ArrayList<>(caches);
        List<Gob> route = new ArrayList<>();
        Coord2d cur = gui.map.player().rc;
        while (!remaining.isEmpty()) {
            Gob nearest = null;
            double best = Double.MAX_VALUE;
            for (Gob g : remaining) {
                double d = g.rc.dist(cur);
                if (d < best) { best = d; nearest = g; }
            }
            route.add(nearest);
            remaining.remove(nearest);
            cur = nearest.rc;
        }
        return route;
    }

    // ── Loot one cache ───────────────────────────────────────────────────────

    private void lootCache(Gob cache) throws InterruptedException {
        // Walk near the cache (pfLeftClick just walks, no click on arrival)
        gui.map.pfLeftClick(cache.rc.floor(), null);
        if (!AUtils.waitPf(gui)) {
            AUtils.unstuck(gui);
            Thread.sleep(500);
        }
        Thread.sleep(200);

        // Clear hand if holding something
        if (gui.vhand != null)
            gui.vhand.item.wdgmsg("drop", Coord.z);

        // Record currently open windows so we can find the new one
        Set<Widget> before = openWindows();

        // Right-click the cache → "Open"
        FlowerMenu.setNextSelection("Open");
        gui.map.wdgmsg("click", Coord.z, cache.rc.floor(posres), 3, 0, 0,
            (int) cache.id, cache.rc.floor(posres), 0, -1);

        // Wait for the container window to appear (up to 3 s)
        Window cacheWnd = waitForNewWindow(before, 3000);
        if (cacheWnd == null) return;

        Thread.sleep(200);

        // Take only wanted items
        takeWanted(cacheWnd);

        // Close the window (server may have already closed it)
        if (cacheWnd.ui != null)
            cacheWnd.wdgmsg("close");
        Thread.sleep(200);
    }

    // ── Container helpers ────────────────────────────────────────────────────

    private Set<Widget> openWindows() {
        Set<Widget> set = new HashSet<>();
        for (Widget w = gui.lchild; w != null; w = w.prev)
            if (w instanceof Window) set.add(w);
        return set;
    }

    private Window waitForNewWindow(Set<Widget> before, int timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            for (Widget w = gui.lchild; w != null; w = w.prev) {
                if (w instanceof Window && !before.contains(w)) {
                    // Make sure it has an inventory inside
                    if (findInventory((Window) w) != null)
                        return (Window) w;
                }
            }
            Thread.sleep(100);
        }
        return null;
    }

    private Inventory findInventory(Window wnd) {
        for (Widget c = wnd.child; c != null; c = c.next)
            if (c instanceof Inventory) return (Inventory) c;
        return null;
    }

    private void takeWanted(Window wnd) throws InterruptedException {
        Inventory inv = findInventory(wnd);
        if (inv == null) return;
        for (WItem wi : inv.getAllItems()) {
            try {
                String name = wi.item.getname();
                if (WANTED.contains(name)) {
                    wi.item.wdgmsg("transfer", Coord.z, 1);
                    Thread.sleep(50);
                }
            } catch (Loading ignored) {}
        }
    }
}
