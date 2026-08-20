package haven.automated.areas;

import haven.*;
import haven.automated.BotWalker;
import haven.automated.bots.Upkeep;
import haven.automated.movement.MoveProfile;
import haven.automated.movement.Steersman;
import haven.automated.world.Crossings;
import haven.automated.world.Traveller;

import java.awt.Color;

/**
 * Unified test/control UI for the bot-area framework: lists all marked
 * areas, lets you mark new ones with the mouse, walk to them with the
 * animal-avoiding pathfinder, and manage them.
 *
 * Toggle in-game with console command :areas
 */
public class BotAreasWindow extends Window {
    private final GameUI gui;
    private final BotAreaManager mgr;
    private final AreaList list;
    private final TextEntry nameEntry;
    private final Label statusLbl;
    private final Label infoLbl;
    private final Label infoLbl2;
    private final Label profileLbl;
    private final Button dangerMBtn;
    private Thread walkThread = null;

    private static final Coord2d TILE = MCache.tilesz;

    public BotAreasWindow(GameUI gui, BotAreaManager mgr) {
        super(Coord.z, "Bot Areas", true);
        // The X button did nothing at all.
        //
        // It sends wdgmsg("close"), which for a window the client made itself
        // goes to a parent that has never heard of it. Pointed at show(false)
        // rather than at a destroy, because GameUI holds these windows for the
        // life of the session and toggles them with show(!visible) — tearing
        // one down would leave it holding a dead reference and the menu entry
        // would stop working. Each window's own show(false) already stops its
        // bot and clears its overlays.
        reqclose(() -> show(false));
        this.gui = gui;
        this.mgr = mgr;

        int y = 0;
        int listW = UI.scale(330);

        add(new Label("Mark new area:"), new Coord(0, y));
        y += UI.scale(16);
        nameEntry = add(new TextEntry(UI.scale(150), ""), new Coord(0, y));
        int bx = UI.scale(155);
        for (MarkedArea.Type t : MarkedArea.Type.values()) {
            Button b = add(new Button(UI.scale(62), t.label, () -> startMark(t)),
                           new Coord(bx, y - UI.scale(2)));
            bx += UI.scale(66);
            if (bx + UI.scale(62) > UI.scale(490)) { // wrap
                bx = UI.scale(155);
                y += UI.scale(24);
            }
        }
        y += UI.scale(28);

        // DangerM: click to arm, then the mouse cursor's ground position acts
        // as a live moving hazard (a stand-in for a walking animal) until you
        // click it again to stop. Lets avoidance be tested by hand.
        dangerMBtn = add(new Button(UI.scale(150), dangerMLabel(), this::toggleDangerM), new Coord(0, y));
        y += UI.scale(24);

        list = add(new AreaList(listW, 10), new Coord(0, y));

        int rx = listW + UI.scale(10);
        int ry = y;
        // One walk button. Whether a cart is coming along is a fact about the
        // world, not a mode the operator should have to pick: the profile is
        // re-detected every tick and the planner follows it, so two buttons
        // could only ever disagree with each other.
        add(new Button(UI.scale(140), "Walk to area", this::steerToSelected), new Coord(rx, ry));
        ry += UI.scale(26);
        add(new Button(UI.scale(140), "Stop walking", this::stopWalking), new Coord(rx, ry));
        ry += UI.scale(26);
        add(new Button(UI.scale(140), "Rename to entry text", this::renameSelected), new Coord(rx, ry));
        ry += UI.scale(26);
        add(new Button(UI.scale(140), "Delete", this::deleteSelected), new Coord(rx, ry));
        ry += UI.scale(26);
        add(new Button(UI.scale(140), "Toggle overlays", () -> {
            mgr.setOverlaysVisible(!mgr.overlaysVisible);
            status("Overlays " + (mgr.overlaysVisible ? "shown" : "hidden"));
        }), new Coord(rx, ry));
        ry += UI.scale(26);
        add(new Button(UI.scale(140), "Cancel selection", () -> {
            mgr.cancelSelection();
            status("Selection cancelled");
        }), new Coord(rx, ry));

        y += list.sz.y + UI.scale(8);

        // ── Capability tests ─────────────────────────────────────────────────
        // Each exercises one framework service end to end, so a failure points
        // at a specific capability rather than at "the bot doesn't work".
        int tx = 0;
        int bw = UI.scale(108);
        add(new Button(bw, "Refill water", this::testRefillWater), new Coord(tx, y));
        tx += bw + UI.scale(5);
        add(new Button(bw, "Find food", this::testFindFood), new Coord(tx, y));
        tx += bw + UI.scale(5);
        add(new Button(bw, "Detect cart", this::testDetectCart), new Coord(tx, y));
        y += UI.scale(28);
        tx = 0;
        // No separate cross-level button: "Walk to area" now crosses levels
        // itself, so having both would just be two names for one thing.
        add(new Button(bw, "World map info", this::testWorldInfo), new Coord(tx, y));
        y += UI.scale(28);

        profileLbl = add(new Label(" "), new Coord(0, y));
        y += UI.scale(15);
        infoLbl = add(new Label(" "), new Coord(0, y));
        y += UI.scale(15);
        infoLbl2 = add(new Label(" "), new Coord(0, y));
        y += UI.scale(15);
        statusLbl = add(new Label("Ready. Console command :areas toggles this window."), new Coord(0, y));

        pack();
    }

    private void status(String s) {
        statusLbl.settext(s);
    }

    // ── Actions ──────────────────────────────────────────────────────────────

    private void startMark(MarkedArea.Type t) {
        String name = nameEntry.text().trim();
        mgr.startSelection(t, name.isEmpty() ? null : name, a -> status(
            "Saved '" + a.name + "' [" + a.type.label + "] " + a.size.x + "×" + a.size.y));
        status("Drag on the ground OR on the map to mark " + t.label + " area...");
    }

    private String dangerMLabel() {
        return mgr.dangerMActive() ? "DangerM: ON (click mouse to stop)" : "DangerM: OFF (click to arm)";
    }

    private void toggleDangerM() {
        mgr.toggleDangerM();
        dangerMBtn.change(dangerMLabel());
        status(mgr.dangerMActive()
            ? "DangerM armed — move the mouse over the ground to simulate a walking hazard"
            : "DangerM stopped");
    }

    /**
     * The closed-loop mover: replans against the live world ~10x a second and
     * steers a short carrot, so animals are avoided as they move rather than as
     * they were when the route was planned.
     *
     * The objective is passed as a SUPPLIER, not a position — the manager
     * re-resolves the marked area from its grid anchor every pass, so a
     * coordinate-space re-anchor mid-walk is absorbed instead of sending the
     * character to a stale absolute position.
     */
    private void steerToSelected() {
        MarkedArea sel = list.sel;
        if (sel == null) { status("No area selected"); return; }
        if (!replaceWalk()) return;
        walkThread = new Thread(() -> {
            try {
                Steersman steer = new Steersman(gui);
                steer.statusSink = this::status;
                // Always go through the Traveller. On the same level it just
                // hands straight to the Steersman; on another it walks the
                // recorded doorways. Going direct meant a destination inside a
                // house or cave sat reporting "not resolvable" forever while a
                // perfectly good route was on record — the caller shouldn't
                // have to know which side of a door the objective is on.
                Traveller t = new Traveller(gui, mgr.world(), steer);
                // Prefix every line with the live profile, so it is visible at a
                // glance whether the load is attached and what is being planned
                // for — the thing the separate cart-walk button used to show.
                t.statusSink = msg -> status("[" + steer.profile().label + "] " + msg);
                steer.statusSink = msg -> status("[" + steer.profile().label + "] " + msg);
                status("Going to '" + sel.name + "'...");
                Traveller.Result r = t.travelTo(sel);
                status("Result: " + r);
            } catch (InterruptedException e) {
                status("Walk interrupted");
            } catch (Throwable t) {
                status("Walk error: " + t);
                t.printStackTrace();
            }
        }, "Traveller");
        walkThread.start();
    }

    /** Stop any walk in flight; false if it refused to die. */
    private boolean replaceWalk() {
        if (walkThread != null && walkThread.isAlive()) {
            walkThread.interrupt();
            try {
                walkThread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (walkThread.isAlive()) { status("Previous walk won't stop — try again"); return false; }
        }
        return true;
    }

    private void walkToSelected() {
        MarkedArea sel = list.sel;
        if (sel == null) { status("No area selected"); return; }
        // A new command replaces the old walk — the user said walk, we walk.
        if (!replaceWalk()) return;
        walkThread = new Thread(() -> {
            try {
                BotWalker walker = new BotWalker(gui);
                walker.statusSink = this::status; // live walker state in this window
                status("Walking to '" + sel.name + "'...");
                BotWalker.Result r = walker.walkToArea(sel);
                status("Walk result: " + r);
            } catch (InterruptedException e) {
                status("Walk interrupted");
            } catch (Throwable t) {
                status("Walk error: " + t);
                t.printStackTrace();
            }
        }, "BotWalker");
        walkThread.start();
    }

    // ── Capability tests ─────────────────────────────────────────────────────

    private interface Task { void run() throws InterruptedException; }

    /** Run a test on the shared bot thread, so Stop walking cancels it too. */
    private void runTask(String name, Task task) {
        if (!replaceWalk()) return;
        walkThread = new Thread(() -> {
            try {
                task.run();
            } catch (InterruptedException e) {
                status(name + ": interrupted");
            } catch (Throwable t) {
                status(name + ": error — " + t);
                t.printStackTrace();
            }
        }, name);
        walkThread.start();
    }

    /**
     * The area to test against: the selected one if it's the right type,
     * otherwise the nearest of that type, otherwise any of that type at all
     * (which covers areas too far away to have resolved yet).
     */
    private MarkedArea pickArea(MarkedArea.Type type) {
        MarkedArea sel = list.sel;
        if (sel != null && sel.type == type) return sel;
        Gob me = gui.map != null ? gui.map.player() : null;
        if (me != null) {
            MarkedArea near = mgr.nearest(type, me.rc);
            if (near != null) return near;
        }
        for (MarkedArea a : mgr.getAreas())
            if (a.type == type) return a;
        return null;
    }

    private void testRefillWater() {
        // The bots' own water mark, not this window's list.
        //
        // This window is a debugging interface and its areas are whatever was
        // last being poked at — so testing the refill against them tests
        // something no bot will ever do. The mark that matters is the one in the
        // Bot Needs window, which is what every bot actually drinks from.
        haven.automated.bot.Needs.load(gui);
        MarkedArea found = haven.automated.bot.Needs.waterArea(gui);
        if (found == null) found = pickArea(MarkedArea.Type.WATER);
        final MarkedArea water = found;
        if (water == null) {
            status("No water marked — mark one in the Bot Needs window");
            return;
        }
        runTask("RefillWaterTest", () -> {
            Steersman s = new Steersman(gui);
            s.statusSink = this::status;
            Upkeep up = new Upkeep(gui, s);
            up.statusSink = this::status;
            up.waterArea = water;
            // Tests REFILLING, not thirst. Gating this on stamina made the whole
            // test a no-op on a character who wasn't thirsty.
            up.openEquippedContainers();   // else the belt's skins aren't counted
            String before = up.containerCensus();
            gui.msg("Water test: containers wanting water — " + before + up.beltHint(),
                    java.awt.Color.WHITE);
            status("Water test: " + before + " want water — heading to '" + water.name + "'");
            boolean ok = up.refillWater();
            String after = up.containerCensus();
            status("Water test: " + (ok ? "OK" : "FAILED")
                + "  before [" + before + "]  after [" + after + "]" + up.beltHint());
        });
    }

    private void testFindFood() {
        MarkedArea food = pickArea(MarkedArea.Type.FOOD);
        if (food == null) { status("No Food area marked — mark one first"); return; }
        runTask("FindFoodTest", () -> {
            Steersman s = new Steersman(gui);
            s.statusSink = this::status;
            Upkeep up = new Upkeep(gui, s);
            up.statusSink = this::status;
            up.foodArea = food;
            double before = up.energy();
            // Ask for a little more than we have, so the test always does
            // something; a flat high target silently no-ops on a fed character.
            double target = Math.min(0.95, before + 0.10);
            status(String.format("Food test: energy %.0f%% — heading to '%s'",
                                 before * 100, food.name));
            boolean ok = up.ensureEnergy(target);
            status(String.format("Food test: %s (energy %.0f%% → %.0f%%)",
                                 ok ? "OK" : "did NOT reach target",
                                 before * 100, up.energy() * 100));
        });
    }

    /** Report what the movement layer currently thinks it's dragging around. */
    private void testDetectCart() {
        MoveProfile p = MoveProfile.detect(gui);
        if (!p.encumbered()) {
            // No walking to find out.
            //
            // This used to take a step and watch what followed, because
            // attachment could only be seen in a load that was moving. It can
            // be read off the load itself now, so stepping about is not a test
            // — it is just moving the character for no reason, in a button
            // whose whole job is to answer a question.
            status("No vehicle attached — profile: on foot");
        } else {
            status(String.format("Towing %s — leash %.1f tiles, settle %.1f tiles, "
                                 + "footprint %.1f units",
                                 p.cart.name(), p.cart.leash / MCache.tilesz.x,
                                 p.cart.settle / MCache.tilesz.x, p.cart.extent()));
        }
        gui.msg("Move profile: " + p, java.awt.Color.WHITE);
        dumpAttachment();
    }

    /**
     * Print what the client actually knows about every vehicle near us.
     *
     * Which attribute marks "this cart is attached to me" is not documented and
     * turns out not to be the obvious one, so rather than guessing again, this
     * shows the raw state — the Moving subclass and its target, the follow/
     * occupant links in both directions, and the poses the character is in. One
     * line of this while holding a cart settles it.
     */
    private void dumpAttachment() {
        haven.Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) { gui.msg("cart-debug: no player gob", java.awt.Color.ORANGE); return; }

        StringBuilder sb = new StringBuilder();
        sb.append("cart-debug: me=").append(me.id)
          .append(" occupiedGobID=").append(me.occupiedGobID);
        try {
            synchronized (me.occupants) {
                sb.append(" occupants=").append(me.occupants.size());
                for (haven.Gob g : me.occupants) sb.append('[').append(resOf(g)).append(']');
            }
        } catch (RuntimeException e) {
            sb.append(" occupants=?");
        }
        try {
            sb.append(" poses=").append(me.getPoses());
        } catch (RuntimeException e) {
            sb.append(" poses=?");
        }
        gui.msg(sb.toString(), java.awt.Color.WHITE);

        // Gates too: whether a gate reads as open is decided by one inherited
        // line (rbuf[0] != 1) that nobody here has ever checked against a gate
        // known to be shut. A wrong answer is either a wall the planner walks
        // into or a gap it plans through, so it is worth seeing the bytes.
        int gates = 0;
        for (haven.Gob g : haven.Utils.getAllGobs(gui)) {
            String rn = resOf(g);
            if (rn == null || !rn.endsWith("gate")) continue;
            if (g.rc.dist(me.rc) > 20 * MCache.tilesz.x) continue;
            StringBuilder v = new StringBuilder("cart-debug: GATE ").append(rn)
                .append(String.format(" %.1f tiles", g.rc.dist(me.rc) / MCache.tilesz.x));
            try {
                haven.ResDrawable rd = g.getattr(haven.ResDrawable.class);
                if (rd == null) {
                    v.append(" sdt=none");
                } else {
                    haven.MessageBuf sdt = rd.sdt.clone();
                    StringBuilder hex = new StringBuilder();
                    while (!sdt.eom() && hex.length() < 32)
                        hex.append(String.format("%02x", sdt.uint8()));
                    v.append(" sdt=[").append(hex.length() == 0 ? "empty" : hex).append(']');
                    v.append(" readsOpen=").append(rd.sdt.clone().checkrbuf(0) == 1);
                }
            } catch (RuntimeException e) {
                v.append(" sdt=?");
            }
            try {
                v.append(" | ").append(
                    haven.automated.movement.Cart.explain(me, g));
            } catch (RuntimeException ignored) {
            }
            gui.msg(v.toString(), java.awt.Color.WHITE);
            if (++gates >= 3) break;
        }

        int n = 0;
        for (haven.Gob g : haven.Utils.getAllGobs(gui)) {
            if (g.id == me.id) continue;
            String rn = resOf(g);
            if (rn == null || !rn.contains("vehicle")) continue;
            if (g.rc.dist(me.rc) > 20 * MCache.tilesz.x) continue;
            StringBuilder v = new StringBuilder();
            v.append("cart-debug: ").append(rn).append(" id=").append(g.id)
             .append(String.format(" %.1f tiles", g.rc.dist(me.rc) / MCache.tilesz.x))
             .append(" occupiedGobID=").append(g.occupiedGobID);
            try {
                haven.Moving mv = g.getattr(haven.Moving.class);
                v.append(" moving=").append(mv == null ? "null"
                                                       : mv.getClass().getSimpleName());
                if (mv instanceof haven.Homing)
                    v.append(" homingTgt=").append(((haven.Homing) mv).tgt);
                if (mv instanceof haven.Following)
                    v.append(" followTgt=").append(((haven.Following) mv).tgt);
            } catch (RuntimeException e) {
                v.append(" moving=?");
            }
            try {
                synchronized (g.occupants) {
                    v.append(" occupants=").append(g.occupants.size());
                }
            } catch (RuntimeException e) {
                v.append(" occupants=?");
            }
            try {
                v.append(" poses=").append(g.getPoses());
            } catch (RuntimeException e) {
                v.append(" poses=?");
            }
            // A cart tilts up when it is picked up, and that tilt has to be
            // driven by something the server sent. Poses came back empty in both
            // states, which leaves the drawable's own state bytes — the same
            // channel a gate uses to say whether it is open. Material has no
            // business in this: two carts of different woods are still both
            // carts, and one of them being held is not a property of its wood.
            // Everything the client is holding about this gob.
            //
            // The sprite turned out to be the material picker, which is why
            // every cart reads the same and a plow reads differently — it is
            // describing what the thing is made of, not what it is doing. So
            // the lifted state is somewhere else on the gob entirely: another
            // attribute, or an overlay. Both are listed here rather than
            // guessed at.
            try {
                StringBuilder at = new StringBuilder(" attrs=");
                for (Class<?> c : g.attr.keySet())
                    at.append(c.getSimpleName()).append(',');
                v.append(at);
            } catch (RuntimeException e) {
                v.append(" attrs=?");
            }
            // What is actually drawing this thing, and what state it holds.
            //
            // The tilt is not in the poses (a cart is not a composite model),
            // not in the animation mask (its sprite is not a skeletal one), and
            // not in the state bytes (they read the same lifted or lowered). So
            // it lives in the sprite itself — which for most objects is code
            // shipped inside the resource rather than anything in this source
            // tree. That object can still be looked at.
            try {
                haven.ResDrawable rdx = g.getattr(haven.ResDrawable.class);
                if (rdx != null && rdx.spr != null) {
                    v.append(" spr=").append(rdx.spr.getClass().getName());
                    for (java.lang.reflect.Field f : rdx.spr.getClass().getDeclaredFields()) {
                        Class<?> t = f.getType();
                        if (!t.isPrimitive() && t != String.class) continue;
                        if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                        try {
                            f.setAccessible(true);
                            v.append(' ').append(f.getName()).append('=')
                             .append(f.get(rdx.spr));
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (RuntimeException e) {
                v.append(" spr=?");
            }
            try {
                haven.ResDrawable rd0 = g.getattr(haven.ResDrawable.class);
                if (rd0 != null && rd0.spr instanceof haven.SkelSprite)
                    v.append(String.format(" curfl=%08x",
                                           ((haven.SkelSprite) rd0.spr).curfl));
                else
                    v.append(" curfl=n/a");
            } catch (RuntimeException e) {
                v.append(" curfl=?");
            }
            try {
                haven.ResDrawable rd = g.getattr(haven.ResDrawable.class);
                if (rd == null) {
                    v.append(" sdt=none drawable=")
                     .append(g.getattr(haven.Drawable.class) == null ? "null"
                             : g.getattr(haven.Drawable.class).getClass().getSimpleName());
                } else {
                    haven.MessageBuf sdt = rd.sdt.clone();
                    StringBuilder hex = new StringBuilder();
                    while (!sdt.eom() && hex.length() < 32)
                        hex.append(String.format("%02x", sdt.uint8()));
                    v.append(" sdt=[").append(hex.length() == 0 ? "empty" : hex).append(']');
                }
            } catch (RuntimeException e) {
                v.append(" sdt=?");
            }
            try {
                v.append(" | ").append(
                    haven.automated.movement.Cart.explain(me, g));
            } catch (RuntimeException ignored) {
            }
            gui.msg(v.toString(), java.awt.Color.WHITE);
            if (++n >= 4) break;
        }
        if (n == 0) gui.msg("cart-debug: no vehicle gob within 20 tiles",
                            java.awt.Color.ORANGE);
    }

    private static String resOf(haven.Gob g) {
        try {
            haven.Resource r = g.getres();
            return (r == null) ? null : r.name;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** What the world graph currently knows, and how to get to the selection. */
    private void testWorldInfo() {
        Crossings w = mgr.world();
        gui.msg("World map: " + w.summary(), java.awt.Color.WHITE);
        MarkedArea sel = list.sel;
        if (sel == null) { status(w.summary()); return; }
        Crossings.Place here = w.playerPlace();
        Crossings.Place there = w.placeOf(sel.gridId,
            sel.gridOffset.x + sel.size.x / 2, sel.gridOffset.y + sel.size.y / 2);
        if (there == null) {
            status(w.summary() + " — '" + sel.name + "' is on an unmapped level");
        } else if (here == null) {
            status(w.summary() + " — can't tell where we are yet");
        } else {
            Crossings.Plan p = w.plan(here, there, null, true);
            if (p == null) {
                status(w.summary() + " — NO known route to '" + sel.name + "'");
            } else if (p.hops.isEmpty()) {
                status(String.format("%s — '%s' is walkable from here, ~%.0f tiles",
                                     w.summary(), sel.name, p.cost));
            } else {
                status(String.format("%s — '%s': %d level change(s), ~%.0f tiles via %s",
                                     w.summary(), sel.name, p.hops.size(), p.cost,
                                     p.hops.get(0).from.res.replaceAll(".*/", "")));
            }
        }
    }

    private void testWalkWithCart() {
        MarkedArea sel = list.sel;
        if (sel == null) { status("Select a destination area first"); return; }
        MoveProfile start = MoveProfile.detect(gui);
        if (!start.encumbered())
            gui.msg("Cart walk: no vehicle attached — this will just walk on foot.",
                    java.awt.Color.YELLOW);
        runTask("CartWalkTest", () -> {
            Steersman s = new Steersman(gui);
            // Prefixing every line with the live profile is the actual test:
            // you can watch the footprint switch the moment the cart attaches
            // or comes loose mid-route.
            s.statusSink = msg -> status("[" + s.profile().label + "] " + msg);
            // Through the Traveller, for the same reason "Walk to area" is: a
            // bare Steersman has no way to resolve a goal that isn't on this
            // level and reports "not resolvable" forever while a recorded route
            // sits unused. Whether a cart can follow that route is a separate
            // question, and one this test is a fair way to find out.
            Traveller t = new Traveller(gui, mgr.world(), s);
            t.statusSink = msg -> status("[" + s.profile().label + "] " + msg);
            status("Cart walk: heading to '" + sel.name + "'...");
            Traveller.Result r = t.travelTo(sel);
            status("Cart walk: " + r + " (ended " + s.profile().label + ")");
        });
    }

    private void stopWalking() {
        if (walkThread != null && walkThread.isAlive()) {
            walkThread.interrupt();
            status("Stopping...");
        } else {
            status("Not walking");
        }
    }

    private void renameSelected() {
        MarkedArea sel = list.sel;
        if (sel == null) { status("No area selected"); return; }
        String name = nameEntry.text().trim();
        if (name.isEmpty()) { status("Type the new name in the text field first"); return; }
        mgr.rename(sel, name);
        status("Renamed to '" + sel.name + "'");
    }

    private void deleteSelected() {
        MarkedArea sel = list.sel;
        if (sel == null) { status("No area selected"); return; }
        mgr.remove(sel);
        list.sel = null;
        status("Deleted " + sel.tag() + " '" + sel.name + "'");
    }

    // ── Info panel ───────────────────────────────────────────────────────────

    private double profileTimer = 0;

    @Override
    public void tick(double dt) {
        super.tick(dt);
        // Live footprint readout: pick a cart up and watch this change, which is
        // the quickest way to tell whether detection works at all. Sampled at
        // 4Hz because it walks the gob list.
        profileTimer += dt;
        if (profileTimer >= 0.25) {
            profileTimer = 0;
            try {
                MoveProfile p = MoveProfile.detect(gui);
                profileLbl.settext(p.encumbered()
                    ? String.format("Moving as: %s  (footprint %.1f tiles, cliffs blocked)",
                                    p.label, p.radius / MCache.tilesz.x)
                    : "Moving as: on foot");
            } catch (RuntimeException e) {
                profileLbl.settext("Moving as: ?");
            }
        }
        MarkedArea sel = list.sel;
        if (sel == null) {
            infoLbl.settext(mgr.getAreas().size() + " areas total");
            infoLbl2.settext(" ");
            return;
        }
        String res;
        if (sel.resolvedUl != null) {
            res = "tiles " + sel.resolvedUl + " .. " + sel.tileArea().br;
        } else {
            res = levelInfo(sel);
        }
        infoLbl.settext(sel.tag() + " '" + sel.name + "' [" + sel.type.label + "] grid=" + sel.gridId
            + " off=" + sel.gridOffset + " size=" + sel.size.x + "×" + sel.size.y);
        infoLbl2.settext(res + "  " + distStr(sel));
    }

    /**
     * What the world graph says about an area that isn't on screen: same level
     * but far off, another level with a route, or another level without one.
     * Cached because it runs a Dijkstra and reads the map file.
     */
    private String cachedLevelInfo = "";
    private MarkedArea cachedLevelFor = null;
    private double levelInfoTimer = 99;

    private String levelInfo(MarkedArea sel) {
        levelInfoTimer += 0.05;
        if (sel == cachedLevelFor && levelInfoTimer < 2.0) return cachedLevelInfo;
        levelInfoTimer = 0;
        cachedLevelFor = sel;
        try {
            Crossings w = mgr.world();
            Crossings.Place here = w.playerPlace();
            Crossings.Place there = w.placeOf(sel.gridId,
                sel.gridOffset.x + sel.size.x / 2, sel.gridOffset.y + sel.size.y / 2);
            if (there == null) {
                cachedLevelInfo = "UNMAPPED — that grid isn't in the map file yet";
            } else if (here == null) {
                cachedLevelInfo = "waiting for map data...";
            } else {
                Crossings.Plan p = w.plan(here, there, null, true);
                if (p == null) {
                    cachedLevelInfo = "NO ROUTE — walk there once by hand and it'll be learned";
                } else if (p.hops.isEmpty()) {
                    cachedLevelInfo = String.format("walkable from here, ~%.0f tiles", p.cost);
                } else {
                    // Same segment with doorways in the plan means the two ends of
                    // this level aren't joined up — worth saying, because it looks
                    // wrong otherwise.
                    cachedLevelInfo = String.format("%s — %d doorway(s), ~%.0f tiles via %s",
                        (here.seg == there.seg) ? "THIS LEVEL but not walkable direct"
                                                : "OTHER LEVEL",
                        p.hops.size(), p.cost, p.hops.get(0).from.res.replaceAll(".*/", ""));
                }
            }
        } catch (RuntimeException e) {
            cachedLevelInfo = "level info unavailable";
        }
        return cachedLevelInfo;
    }

    private String distStr(MarkedArea a) {
        Coord2d c = a.centerWorld();
        Gob player = gui.map != null ? gui.map.player() : null;
        if (c == null || player == null) return "";
        return String.format("dist: %.0f tiles", player.rc.dist(c) / TILE.x);
    }

    // ── List widget ──────────────────────────────────────────────────────────

    private class AreaList extends OldListBox<MarkedArea> {
        AreaList(int w, int rows) {
            super(w, rows, UI.scale(20));
        }

        protected MarkedArea listitem(int i) {
            return mgr.getAreas().get(i);
        }

        protected int listitems() {
            return mgr.getAreas().size();
        }

        protected void drawitem(GOut g, MarkedArea a, int i) {
            Color c = a.type.color;
            g.chcolor(c.getRed(), c.getGreen(), c.getBlue(), 255);
            g.frect(new Coord(UI.scale(2), UI.scale(4)), UI.scale(new Coord(12, 12)));
            g.chcolor();
            // Areas marked on the map are usually nowhere near the player, so
            // "unloaded" is the normal state and shouldn't read like a fault.
            // Distinguish "placed on the map, just far away" from "no idea".
            String unloaded = a.resolvedUl != null ? ""
                : (mgr.mapPos(a) != null ? "  [far]" : "  [unplaced]");
            g.text(a.tag() + " " + a.name + "  (" + a.type.label + ", "
                   + a.size.x + "×" + a.size.y + ")" + unloaded,
                   new Coord(UI.scale(18), UI.scale(2)));
        }

        public void change(MarkedArea item) {
            sel = item;
        }
    }

    @Override
    public void wdgmsg(Widget sender, String msg, Object... args) {
        if (sender == this && msg.equals("close")) {
            hide();
        } else {
            super.wdgmsg(sender, msg, args);
        }
    }
}
