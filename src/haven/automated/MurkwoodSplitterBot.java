package haven.automated;

import haven.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static haven.Inventory.sqsz;

import static haven.OCache.posres;

public class MurkwoodSplitterBot extends Window implements Runnable {
    private final CheckBox activeBox;
    private final CheckBox chopBox;
    private final GameUI gui;

    private volatile boolean stop   = false;
    private volatile boolean active = false;
    private volatile boolean chop   = false;

    private static final String BLOCK_NAME    = "Block of Mirkwood";
    private static final String BRANCH_NAME   = "Branch, stack of";
    private static final String WOODWORM_NAME = "Woodworm";
    private static final String TRUNK_RES     = "gfx/terobjs/trees/oldtrunk";

    public MurkwoodSplitterBot(GameUI gui) {
        super(UI.scale(170, 75), "Mirkwood Splitter");
        this.gui = gui;

        activeBox = new CheckBox("Split & Drop") {
            { a = false; }
            public void set(boolean val) { active = val; a = val; }
        };
        chopBox = new CheckBox("Chop Trunks") {
            { a = false; }
            public void set(boolean val) { chop = val; a = val; }
        };
        add(activeBox, UI.scale(10, 15));
        add(chopBox,   UI.scale(10, 37));
    }

    @Override
    public void run() {
        try {
            while (!stop) {
                // Always split+drop regardless of chopping state
                if (active || chop)
                    splitAndDrop();
                // Only click a new trunk when not already chopping
                if (chop && gui.prog == null)
                    chopNearest();
                Thread.sleep(100);
            }
        } catch (InterruptedException e) {
            // stopped
        }
    }

    private void chopNearest() {
        Gob player = gui.map.player();
        if (player == null) return;

        Gob nearest = null;
        for (Gob gob : Utils.getAllGobs(gui)) {
            try {
                Resource res = gob.getres();
                if (res != null && res.name.equals(TRUNK_RES)) {
                    if (nearest == null || gob.rc.dist(player.rc) < nearest.rc.dist(player.rc))
                        nearest = gob;
                }
            } catch (Loading ignored) {}
        }
        if (nearest == null) return;
        FlowerMenu.setNextSelection("Chop into blocks");
        gui.map.wdgmsg("click", Coord.z, nearest.rc.floor(posres), 3, 0, 0, (int) nearest.id, nearest.rc.floor(posres), 0, -1);
    }

    private void splitAndDrop() throws InterruptedException {
        Inventory inv = gui.maininv;
        if (inv == null) return;

        // Split every Block of Mirkwood
        List<WItem> blocks = findMirkwoodBlocks(inv);
        for (WItem wi : blocks) {
            if (stop) return;
            if (!isStillPresent(inv, wi)) continue;
            FlowerMenu.setNextSelection("Split");
            wi.item.wdgmsg("iact", Coord.z, 0);
            Thread.sleep(200);
        }

        // Stack all Woodworm stacks together
        stackWoodworms(inv);

        // Drop all Branch stacks
        List<WItem> branches = findByName(inv, BRANCH_NAME);
        for (WItem wi : branches) {
            if (stop) return;
            if (!isStillPresent(inv, wi)) continue;
            wi.item.wdgmsg("drop", Coord.z, -1);
            Thread.sleep(30);
        }
    }

    private void stackWoodworms(Inventory inv) throws InterruptedException {
        if (gui.vhand != null) return;
        List<WItem> worms = new ArrayList<>();
        for (WItem wi : inv.getAllItems()) {
            try {
                String name = wi.item.getname();
                if (name.equals(WOODWORM_NAME) || name.equals(WOODWORM_NAME + ", stack of"))
                    worms.add(wi);
            } catch (Loading ignored) {}
        }
        if (worms.size() < 2) return;

        // Sort by stack size ascending so we merge smallest into next-smallest
        Map<WItem, Integer> sizes = new HashMap<>();
        for (WItem wi : worms) {
            int amt = 1;
            try {
                for (ItemInfo info : wi.item.info())
                    if (info instanceof GItem.Amount)
                        amt = ((GItem.Amount) info).itemnum();
            } catch (Loading ignored) {}
            sizes.put(wi, amt);
        }
        List<WItem> sorted = sizes.entrySet().stream()
                .sorted(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());

        WItem src = sorted.get(0);
        WItem dst = sorted.get(1);
        if (!isStillPresent(inv, src) || !isStillPresent(inv, dst)) return;
        src.item.wdgmsg("take", Coord.z);
        dst.item.wdgmsg("itemact", 3);
        inv.wdgmsg("drop", new Coord(src.c.x / sqsz.x, src.c.y / sqsz.y));
        Thread.sleep(50);
    }

    private static List<WItem> findMirkwoodBlocks(Inventory inv) {
        List<WItem> result = new ArrayList<>();
        for (WItem wi : inv.getAllItems()) {
            try {
                if (wi.item.getname().equals(BLOCK_NAME))
                    result.add(wi);
            } catch (Loading ignored) {}
        }
        return result;
    }

    private static List<WItem> findByName(Inventory inv, String name) {
        List<WItem> result = new ArrayList<>();
        for (WItem wi : inv.getAllItems()) {
            try {
                if (wi.item.getname().equals(name))
                    result.add(wi);
            } catch (Loading ignored) {}
        }
        return result;
    }

    private static boolean isStillPresent(Inventory inv, WItem wi) {
        for (Widget c = inv.child; c != null; c = c.next)
            if (c == wi) return true;
        return false;
    }

    @Override
    public void wdgmsg(Widget sender, String msg, Object... args) {
        if (sender == this && Objects.equals(msg, "close")) {
            stop = true;
            reqdestroy();
            gui.murkwoodSplitterBot = null;
            gui.murkwoodSplitterThread = null;
        } else {
            super.wdgmsg(sender, msg, args);
        }
    }

    @Override
    public void reqdestroy() {
        Utils.setprefc("wndc-murkwoodSplitterBotWindow", this.c);
        super.reqdestroy();
    }
}
