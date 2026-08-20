# The botting framework

This is a general framework for writing bots against the Hurricane client, not a
collection of scripts that happen to share a folder. Everything here exists
because two or more bots needed it, and the whole point is that a third bot
should not have to discover it again.

---

## The rule

> **If a second bot could conceivably need it, it does not belong inside a bot.**

Not "if a second bot needs it today" — *conceivably*. Walking up to an object,
counting what you are carrying, answering a flower menu, waiting for the server,
noticing an animal: none of that is about chopping trees or cooking grubs, and
every hour spent debugging one of those inside a bot is an hour that buys
nothing for the next one.

This rule is not stylistic. It is written in the scar tissue of this codebase:

- `TreeChopper` worked out how to find a spot with clear line of sight to a
  target. `GrubStocker` then spent **nine rounds** failing to walk up to a
  cupboard, because that knowledge was locked inside a private method of another
  bot. It is now `movement/Reach.java`.
- Both bots independently grew a `count(name)` that counted inventory *widgets*
  rather than items, so a stack of five branches read as one. Both were wrong in
  the same way. There is now one, in `bot/Inv.java`, and it is right.
- Three bots grew their own `status()`/`say()`/`check()`/`rig()` scaffolding and
  the copies drifted. That is `bot/Bot.java` now.

When you find yourself writing a private helper in a bot, stop and ask whether
it is about *this job* or about *playing the game*. If it is the second, it goes
in the framework — even if it takes longer today.

---

## Layout

```
automated/
  movement/     getting there: routing, obstacles, carts, hazards
  world/        where "there" is: marks, portals, cross-level travel
  bot/          doing things once you arrive: inventory, menus, crafting, health
  bots/         the jobs themselves — and nothing else
  areas/        the UI for marking ground
```

A bot should read as a description of a job. If a bot file contains geometry,
protocol details, or timing, that is a smell.

---

## `movement/` — getting there

| Class | What it is for |
|---|---|
| `Steersman` | The walker. Routes and steps, on foot or towing a cart. Owns danger radii. |
| `Reach` | **Where to stand to reach a thing.** See below — this is the one bots keep needing. (Lives in `bot/Approach` today.) |
| `Obstacles` | Collision geometry read from the same layers the client draws (`Shift+B`). |
| `Nav`, `CartSolve` | Route search on foot and with a cart. |
| `Cart` | Cart state: towed vs parked, leash vs settle. |
| `Hazards`, `Hazard` | What counts as dangerous and how close it is. |
| `MoveProfile` | Body radius, what may be ignored, **and whether we are afloat**. |
| `Terrain` | The one place tile *names* are classified — walls, wet, water, hull-breaking. |
| `Waters` | The one place water *geography* is read: shores, launches, connectivity. |
| `MoveDebug` | On-screen debug: routes, red hitboxes, yellow cliffs, hazard rings, timestamps. |

### `MoveDebug` has two switches and they mean different things

`MoveDebug.enabled` is not a setting, however much it reads like one:
`Steersman.reset` turns it on at the start of **every walk**, on the entirely
sound grounds that while a bot is being debugged there is no case where seeing
the route is unwanted.

That reasoning stops holding the moment the walker is something a *person*
drives. `WalkHere` paints the whole obstacle field red and yellow on the way to
the shop, and before this there was nothing anywhere that could turn it off
again — the only two writes in the tree both set it true.

So `MoveDebug.shown()` is the player's switch, checked second in `draw` and
remembered between sessions (Options → Movement, or the menu-grid Toggles
button). A bot may ask as loudly as it likes; the answer can still be no.
`enabled` keeps its old meaning — whether anybody has anything to show — and
`Steersman` was left alone.
| `WalkHere` | The walker, for the **player**: press a key, walk to what the mouse is over. |

### The walker is worth having outside a bot — `WalkHere`

A plain left click is a straight run with no routing, which is the fact this
whole document is downstream of, and it is just as true when a person is holding
the mouse. `WalkHere` is an action button (Custom Client Extras → Other Scripts
& Tools) that walks to whatever the cursor is over — the ground, or **the
minimap**, which is the better half of it, since pointing at somewhere half a
map away is exactly the walk an unrouted click cannot do. Pressed again while
walking, it stops.

**A press, not a mode.** It was a toggle first, and a toggle has to intercept
ordinary left-clicks to be useful — which quietly changes what every click in
the game means, for the sake of maybe one walk in twenty. A press asks for the
good route exactly when it is wanted and leaves the mouse alone otherwise.
`SmartWalk` is still a toggle and is welcome to be; they no longer overlap.

It routes and steers and **nothing else** — no fleeing, no cave escapes, no
hearth-home. Everything in `Safety` is deliberately not called: surprising the
player who is driving is worse than stopping and saying why. That is the line
between a movement aid and a bot, and it is the reason this lives in `movement/`
rather than in `bots/`.

**Carts and boats need no code here.** `Steersman` re-asks `MoveProfile.detect`
on every planning pass and hands a cart to `CartSolve` itself, so a click while
towing is planned at the load's width and a click while afloat is planned over
water — for free, and by the same reading every bot uses. What `WalkHere` adds
is only what a *person* needs on top of it:

- **A tolerance that matches the rig.** A towed cart settles a distance behind
  the puller and a hull carries momentum, so one number cannot serve all three
  modes. Insisting on foot precision while hauling asks for something the
  mechanic does not offer, and it reports as `STUCK` from a character standing
  on the spot. Re-read inside the goal supplier, since that is the one place
  that sees the player let go of the cart mid-walk.
- **Afloat, pointing at the beach means the water beside it.** Land is a wall to
  a boat, so the literal reading is a refusal. The aim moves to the nearest
  water — found with `Waters.flood` **from the boat**, never by distance from
  the target, or it lands across a sandbank and the boat spends the afternoon
  grinding at it. Bounded: water far from what was pointed at is a different
  destination, not "alongside", so past `beachTiles` the request stands.

  **And only when the ground can actually be read.** `Waters.name` answers
  `null` for an unstreamed tile and `Terrain.sailable(null)` is false, so
  "not sailable, therefore land" declares the whole ocean dry the moment it is
  over the horizon. That is precisely where a minimap target is: the near half
  of the sea worked, the far half was "helpfully" replaced with a puddle inside
  flood range, and every long voyage stopped sixty tiles out — looking exactly
  like boat routing being broken, when the destination was being thrown away
  before the router ever saw it. Three answers, kept apart: readably water, go;
  readably land, come alongside; **cannot say, do nothing**.

  Compare `Vehicles.leave`, where unreadable ground must count as *water*
  because being wrong there drowns the character. Same distinction, opposite
  safe default — which is the lesson. "Cannot say" is a third answer and has to
  be reasoned about every time, never folded into whichever branch is nearer to
  hand.
- **Saying which world it failed in.** "No way through" means something quite
  different with a cart than in a boat, and it is the first thing anyone asks.

`automated/SmartWalk` is the same idea on `BotWalker`, and stays. It is the
toggle; this is the key. They no longer contend for the same click.

**Reading the cursor without a click.** `MapView.Maptest` is the GPU terrain pick
a normal click uses, and it answers **asynchronously** — so a caller can only
report whether the cursor was over the map, never what it hit. `MiniMap.xlate`
is the synchronous counterpart for minimaps, and every `MiniMap` in the tree is
asked rather than one named field: the corner map and the map window are the
same widget, and a rule written against whichever one was open at the time fails
on the other. Only the session's own segment can be walked to — segments have no
geometric relation to each other, so a point on another one is drawable and not
reachable.

### `Reach.beside(gui, steer, target, status)`

**An object's middle is inside the object.** Routing to it cannot succeed, and
"no way through here" is the correct answer to that question. No amount of
retrying, widening the tolerance, or trying the next object changes it — the
*question* is wrong.

What a bot actually wants is nearby ground that is (a) standable at body width
and (b) has an unobstructed line to the target. `Reach` works that out: rings of
candidates expanding outward, fanned from the side you are already on so the
shortest walk is tried first, each tested against `Obstacles` and then handed to
the walker.

Call this before *every* interaction with an object. `Bot.walkBeside(gob)` wraps
it.

> A log is the exception that misleads: its middle *is* ground, so
> `walkTo(log.rc)` works and looks like the pattern to copy. It is not.

### Afloat, the terrain rules invert

Water is the floor and land is the wall, and **three separate layers read
tiles** — the local grid (`Nav.terrain`), the coarse global route
(`TilePlan.passable`) and the stand-off search (`Approach`). Any one of them
left in the wrong mode plans a route the other two refuse to walk, which shows
up as a boat grinding against a headland reporting no way through.

So there is one question, `Terrain.passable(name, afloat, avoidWet)`, and one
place the mode is decided: `MoveProfile.afloat`. It is read from the world —
riding a vehicle, and that vehicle sitting on water — rather than from a list of
hull names, so it needs no maintenance as the game adds boats.

**`gfx/tiles/odeeper` is a wall, not a cost.** Very deep ocean damages a hull
quickly, a broken hull in open sea drowns the character, and this game is
permadeath. A cost is something a planner pays when the detour is long enough;
there is no detour worth that. `Terrain.sailable` excludes it and everything
that routes a boat goes through `Terrain.sailable`.

### Water connectivity is not water distance

`Waters.flood` walks outward over *sailable* tiles and returns them nearest
first. Use it, not a radius scan, for anything a boat has to reach: the nearest
water tile to a boat is frequently on the other side of a sandbank, and a
bot that picks by distance spends the day rowing at a lake it is not on.

---

## `world/` — where "there" is

| Class | What it is for |
|---|---|
| `Anchor` | A piece of marked ground that survives relogging: `(gridId, offset, size)`. |
| `Traveller` | Cross-level travel — doors, portals, mine holes. |
| `Crossings`, `Portals` | The map of how levels connect. |
| `MapMarks` | Leaving a note on the map itself, where a person will see it. |

### Findings belong on the map, not in a log file

A bot that learns something about a *place* has nowhere to put it that anyone
will look: its own data file is read by nobody and chat scrolls away.
`MapMarks.mark/remark/clear` puts a real map marker there — it draws on the
minimap, persists between sessions, and can be searched by name. Prefix the
name so a bot can find, replace and clear its own without touching the player's.

Marker coordinates are **segment**-relative, not session tiles, and the
translation goes through the grid the tile sits on — the same chain `Anchor`
uses and for the same reason. Everything there answers false rather than
throwing when the map has not streamed far enough to say: a marker that could
not be placed is never worth failing a job over.

### Marks are grid-relative, and grids are the only thing that survives

Tile coordinates are meaningless across a level transition. Only `MCache.Grid.id`
survives, so an `Anchor` stores a grid id plus an offset and re-resolves every
time it is used. **Never cache the resolved tile rectangle.**

`Anchor.ul()` has two paths and they are not equally trustworthy:

1. The anchor's own grid is loaded → exact.
2. Otherwise, the position is *inferred* from the saved map file by segment
   coordinates → a guess, and it can report ground you are not standing on as
   being underfoot.

`Anchor.gridHere(gui)` distinguishes them. Print it in debug panels. A mark that
does not resolve is **not** the same as a mark with nothing in it, and treating
them alike is how a bot stood in a room full of cupboards reporting none.

### "At" a mark is not "in" it — `Bot.in` / `Bot.standIn`

`Bot.at(anchor)` is forgiving by **three tiles**, and that is right for what it
is usually asked: "am I at the cupboards" means the room, and a walk to a mark
full of furniture legitimately stops outside it.

It is exactly wrong for a job where being in the marked ground *is* the work.
`GrubStocker` gated its gathering on `at(thicket)`, so it settled three tiles
outside, waited, collected nothing, and after two minutes announced that the
thicket was probably marked on the wrong tile. The mark was fine. The question
was — and the report blamed the one thing that was right.

- `in(anchor)` is the exact test, no skirt.
- `standIn(anchor)` gets the character onto a tile inside it: nearest tile
  first, and **each attempt judged by where the character actually ends up**,
  never by what the walk returned. A tolerance tight enough to guarantee landing
  on one particular tile is also tight enough for the walker to report falling
  short while standing on it, so the walk's own answer is the wrong thing to
  believe. The ground underfoot is not.

A loop that must stay put should re-check `in()` each pass. Nothing moves the
character on purpose, but a shove, a knock or a step taken to get clear does it
anyway — and in a waiting loop, drifting off the mark looks exactly like patience.

### `goTo(anchor)` is best-effort

Its last leg aims at the middle of the marked rectangle. A rectangle full of
furniture has no middle to stand in, so it will legitimately report failure
while leaving you right beside the target. **Treat "did not arrive" as "look
around and see", never as "give up".** Areas are for *finding* things; objects
are for walking to.

**And never guard the call with `anchor.tiles(gui) != null`.** A mark that does
not resolve on this level is exactly the case the traveller exists for — doors,
portals, mine holes. Skipping it there means the character never moves, and the
failure then surfaces as whatever the *next* step measured from where it was
already standing. That is how "no water nearby" got reported three floors down
a mine: the walk to the water was skipped because the water was not on this
level, which is the reason to walk rather than the reason not to.

---

## `bot/` — doing things once you arrive

| Class | What it is for |
|---|---|
| `Bot` | Base class: lifecycle, status, walking, hearth travel, and every helper below. |
| `Wait` | Condition waits. **Never `Thread.sleep` for the server.** |
| `Gobs` | Finding objects, reading names, state bytes and overlays. |
| `Act` | Clicks, held items, modifiers, flower menus, menu-grid actions, armed cursors. |
| `Inv` | What is carried — pack, worn, and every open container — and whether there is room. |
| `Containers` | Cupboards, crates, chests, stockpiles, `ISBox`, bulk dumps. |
| `Craft` | The recipe window. |
| `Vitals` | Meters, health, eating. |
| `Almanac` | Time of day, season, phase of the moon. |
| `Placing` | Putting a carried object down on a chosen spot. |
| `Carry` | Shouldered loads: lifting, knowing you have one, setting it down. |
| `Vehicles` | Boarding, leaving, lifting, and **the cargo that has no gob id**. |
| `Dialogs` | Windows the server puts up, read as rows of buttons and labels. |
| `Approach` | Where to stand so a click on a thing actually works. |
| `Supplies` | Water, food, and restocking a shopping list from marked cupboards. |
| `Needs` | The shared water/food marks every bot uses. |
| `Safety` | Fleeing, waiting out danger, and knowing where nothing can reach you. |
| `Progress` | Telling a slow round from a stuck one. |
| `Icons` | The map-icon catalogue: what kinds of thing exist, and which one this is. |
| `Felling` | Trees, logs, stumps, and standing still while one comes down. |

A job's own parts — a fishing rig, a chopping map — are not subclasses and
cannot see `Bot`'s protected fields. Hand them the `Bot` and let them ask:
`waits()`, `actions()`, `inventory()`, `containers()`, `meters()`, `safety()`,
`carrier()`, `vehicles()`, `placer()`, `walker()`. The alternative is the part
quietly building its own `Wait` or `Inv` and drifting from the one the bot uses.

---

## The traps, and where each one is now handled

Each of these cost at least a full debugging session. They are listed so the
next bot does not pay again.

### 1. Never sleep waiting for the server — `Wait`

A fixed pause is a guess at a round trip, wrong in both directions. Worse, it
tells the caller nothing, so code written that way *cannot distinguish "it
worked" from "it did not"*. That is how a failed craft got reported as a missing
brand and a partial take got reported as a completed errand.

```java
// no
item.wdgmsg("take", Coord.z);
Thread.sleep(300);

// yes
item.wdgmsg("take", Coord.z);
if (!wait.until(() -> gui.vhand != null)) { warn("never reached the cursor"); return false; }
```

A fixed sleep is only ever correct as an **idle cadence**, where nothing is
being waited *for*: polling health while resting, standing in a thicket.

### 2. Never act on top of a running action — `Wait.idle`

Acting while `gui.prog != null` cancels what is running. Every bot that "retried"
a step by starting it again was cancelling its own previous attempt, reading the
cancellation as a failure, and retrying — forever. It also stomps on crafts the
*player* started. Call `wait.idle(gui)` at the top of a retry.

### 3. Clicking is three different messages — `Act`

| You want | Message |
|---|---|
| Interact with an object, empty-handed | `click` (button 3) — `act.rightClick` |
| Apply the item on your cursor to an object | **`itemact`** — `act.useOn` |
| Use an item in your inventory | `iact` on the item |

Sending `click` while holding a lit brand pokes the object and ignores the
brand, which then burns out. This is silent; the server simply does nothing.

### 3a. A full cursor is not a full cursor yet

`gui.vhand != null` is the *client* having made the widget, and it goes true a
moment before the server has finished the transfer. An `itemact` sent inside that
moment arrives at a server that still thinks the hand is empty — so it is read as
a **bare right-click**. On a fireplace that opens it, and the lit brand then
burns down in hand while the bot waits for a fire nobody lit.

Nothing about it looks like a race. The right message was sent, the object
responded, and the response was an ordinary menu — it was simply one beat early.

Wait on **both halves**: the thing is on the cursor *and* it has left the pack.
The second is the server's own acknowledgement and it is the one that gets
forgotten. Still a condition, never a sleep.

And notice when it did not take: an `itemact` the server accepted as one **does
not raise a flower menu**. If a menu comes up, the click was read as an empty
hand — close it (never leave one hanging) and try again while there is still
something to try with.

### 4. Raising a menu is not answering it — `Act.pick`

A flower menu needs a choice or nothing happens. Both the fireplace and eating
failed this way, and both *looked* like they worked because the subsequent wait
just timed out quietly.

**Choose by name, never by index.** The menu draws options numbered from 1 and
stores them from 0. On a fireplace, one past `Open` is `Put out` — so an
off-by-one does not fail safely, it stamps out the fire you just lit.

### 4a. Sometimes the menu *is* the question — `Act.open` / `Act.Menu`

`pick(gob, "Chop")` is the right shape when the bot already knows the word it
wants. It is the wrong shape when what a thing offers depends on the season, on
the tools being carried, or on which of forty kinds of bush this turned out to
be. Asked that way a bot can only guess a name and read silence when the guess
is wrong — and silence is the one answer that says nothing.

`Act.open(gob)` right-clicks and hands the menu back **unanswered**, with its
options readable on `Menu.options`. Choose from it, or `cancel()` it. One round
trip, the same one a player makes, and the options are then a *fact* that can be
written down rather than a guess to be re-made.

Two things will answer a menu before anything has read it, and both must be shut
off first — `open` does it, but anything hand-rolling this must too:

- a pending `FlowerMenu.setNextSelection` left behind by another script;
- the player's own auto-select list (`GameUI.flowerMenuAutoSelect`). Save it,
  clear it, and **restore it in a `finally`** — `Act.autoSelect()` is the pair.
  Restoring from a field that is only set when a full run starts is how a
  one-off test button turns the player's setting off and leaves it off.

**No menu is not a failure, and it is not a success either.** Plenty of things
in this game are simply taken by the right-click. But a click the server ignored
looks identical from here, and treating that as "this kind offers nothing more"
settles it for ever on the strength of nothing having happened. What separates
them is whether anything *changed* — the object gone, the pack heavier, a
progress bar up. Test that, do not assume either way.

### 5. Menu-grid action strings are not button names — `Act.menuAct`

`wdgmsg("act", "craft", "fire")` is a guess and a wrong guess produces silence,
which then gets misdiagnosed as whatever the next step was waiting for. Search
`gui.menu.paginae` for the button by the name written on it and send the action
it carries. `act.actionsLike("fire")` lists candidates — put it in your debug
panel.

### 6. Count items, not slots — `Inv.count`

`getItemsPartial(name).size()` counts widgets. A stack of five is one widget.
Sum `GItem.Amount.itemnum()` instead.

### 7. Room is measured against the item, and held back before it is spent — `Inv`

Two separate mistakes:

- Asking "does a 2×2 block fit?" when fetching a 1×1 branch.
- Reserving space by testing whether the reserve still exists. Gathering that
  stops when `isRoom(2,2)` *first fails* stops at exactly the state where the
  fuel errand becomes impossible. A reserve is a free-slot count checked *while
  it is still there*.

Also: something that stacks needs no free slot if you already carry one.

### 8. Confirm every transfer individually — `Inv`, `Containers`

Sending N messages and checking the total once cannot tell "still in flight"
from "never happened", so a partial result reads as complete. Move one at a
time, confirm each, and return **how many actually moved** so the caller can
compare against what it asked for.

### 8a. A larder is whatever the player keeps things in — `Containers.STORES`

Naming one resource — `gfx/terobjs/cupboard` — reads as harmless and is not: it
puts a bot in a room full of crates reporting that there are no cupboards, and
the mark looks wrong when it is fine.

`Containers.STORES` is derived from **`Config.containersResPaths`**, the list the
client already maintains for its own fullness highlighting, minus a stated
`NOT_STORES`. Do not write a second list: this one grows as the game adds
containers, and a private copy goes stale in the silent direction. The exclusions
are exceptions with reasons — a **barrel** holds one commodity and is what the
water errand fills, so offering it to a deposit round is a bot patiently trying
to stuff cooked food into the drinking water; `map/*` containers are dungeon loot,
not storage.

Two more traps come with widening:

- **Watch windows by ownership, not by caption.** Waiting for a title beginning
  `"Cupboard"` opens a crate perfectly successfully and then reports that the
  crate did not open. `Containers.openStores()` uses `Inv.foreign()`, which is
  the real question and one no caption can answer.
- **Keep the two directions in step.** A framework that can put food into a crate
  and cannot take it back out works until somebody reorganises the larder, and
  then fails by walking to a room full of food and reporting there is none. So
  `Supplies.eatFrom` and `restock` moved with the deposit side.

`storesIn` is exact and `storesNear` is forgiving — trap 15 applies unchanged,
and **a mark is permission**, so anything that decides what to *open* uses the
exact one.

### 9. Clicking an open stockpile closes it — `Containers.openPile`

Which turns a retry into a dead end. Windows this bot opened are remembered and
reused while they stay on screen. Identify a window by *being new after the
click*, not by matching resource names — a pile is named for the item it holds,
not for the pile.

### 10. State bytes, not overlays — `Gobs.state`

"Is this fire lit" lives in the object's state byte (`rbuf` in the inspector).
A hearth's *overlays* are the things standing on it — a spit, a pot — and a
burning fire is not among them.

It is a **bitfield, not a level**. Measured on one fireplace: `2` empty and out,
`11` fuelled and out, `15` lit. 15 and 11 differ by one bit and that bit is the
flame; any `>=` threshold gets all three wrong. Print `Gobs.bits(state)` in
debug panels.

### 11. The craft window is hidden, not destroyed — `Craft`

`gui.makewnd` is built once at login. Its caption names the last recipe forever;
it never answers "is it open". Check `visible`.

Opening a recipe and crafting it are separate steps: a menu action like
"Light fire" opens a *recipe*, it does not hand you the product. And one press
of Craft All makes **one** item — keep pressing while the recipe can still be
filled. "Done" is *not* "ingredients reached zero": a recipe consuming two at a
time always leaves an odd one behind, so that wait never returns.

### 12. The health meter is hard health — `Vitals`

The tooltip carries three figures — `154/270/286` = current / hard / maximum.
The meter is the middle over the last, so it reads 95% while half the health is
gone. For a bot the useful figure is nearly always **current over maximum**;
wounds and ordinary damage heal the same way.

Energy is the meter **× 10 000**: `0.7741` displays as `7741%`.

### 13. Placement follows the mouse — `Placing`

A placement site must be **dry, level, and empty — including of you**. Three
separate conditions, each refused in silence, and silence is indistinguishable
from a placement that never happened. Level is not the same as "not a cliff":
`Cliffs.tile` asks whether an edge is a break big enough to stop a cart, and
ground can be well short of that and still be a hillside — `Cliffs.flat` measures
the height spread across the tile's own four corners.

The third one is the trap, and it has two halves that are easy to confuse.
**The placement click autowalks the character to the site, so walking there
first guarantees failure** — the site then has a person standing on it. But that
does not mean distance is free: **the walk is a straight run with no routing**,
so the site also needs a clear line from where you stand. An empty clearing
behind a rock is one the character sets off towards, shoulders the rock, and
stops at; the placement never happens and nothing says why.

Testing only that the site is empty is half the job, and it is the half that is
invisible when it is missing. `Waters.clearGroundNear` does both: `ptClear` for
the site, `segClearOf` for the run to it. The player is left *out* of that
obstacle field — the line starts inside their own hitbox — and "not standing on
it" comes from the minimum-distance argument instead.

Because it walks, **committing the ghost is not the object going down** — the
load leaves the shoulder on arrival. Any wait shorter than the walk is a
distance limit wearing a timeout's clothes: near spots work and far ones report
a refusal that never happened.

**"A gob that was not there before" identifies nothing.** Gobs appear as the map
streams in, so a stockpile at the base coming into view is new too. `makePile`
took one and every later step then worked on a pile thirty tiles away — fish
carried to it, the barrow's site measured from it, the placement walking the
character across the map — with no error anywhere, because each step did exactly
what it was told about the wrong object. Match on **new *and* near the spot you
aimed at**, and make the trace print the gob's own position rather than the spot
you asked for, or the two can never be seen to differ.

Right-clicking a carried object raises a ghost that tracks the cursor. You must
send the position explicitly with `placeAt`. **Never move the mouse and never
depend on where it is.** Confirm the ghost appeared before committing — it is
slower for an object the server just created than for one lying around, which is
why the first of a load places and the second silently does not.

### 13a. "Could be attacked" is not "worth avoiding" — `Hazards.dangerous`

`AUtils.potentialAggroTargets` is the list of things a player might reasonably
swing at, and it is right for that. It is the wrong question for a walker.
Every entry punches a keep-out hole in the local grid and, because a bot
standing still checks the wider alarm radius between every action, every entry
can also make work stop — so a fox trotting past downs tools, and ants bend
routes around ground that is perfectly safe.

One list, two readings. `Hazards.ignored` subtracts what is not worth a detour
and `Hazards.dangerous(res)` is the single place the avoidance question is
answered, so the `Steersman` and the older `BotWalker` cannot end up disagreeing
— which would show as Smart Walk swerving round a fox that Walk Here strolls
past, with nothing on screen to say why. The aggro list itself is untouched:
targeting still knows about them.

**The anthill soldiers are not the meadow ants.** `queenant`, `warriorant`,
`royalguardant` and `redants` will kill a character who stands next to one, and
the client's own list already groups them apart from `ants/ants`. This game is
permadeath, so an exclusion is written per resource and never per family.

### 14. Two danger radii, and every bot must check the second — `Safety`

The walker refuses to *route* through danger. That is not enough: routing danger
is a line on a map, and a character walking past its edge is fine because it is
already moving. A character standing still to work is not. So there is a wider
`alarmTiles` for "stop working", and only the bot knows when it is between
actions. Call `safe.fleeIfNeeded()` **between every action**, not just before
long ones.

Fleeing is *directly away*, with alternatives fanned either side. A random
bearing sends the character past the thing it is fleeing, and refusing to move
is the one response guaranteed to be wrong.

### 15. Finding is not counting — `Gobs.in` vs `Gobs.near`

Different questions, different tolerances. A count must be exact — a two-tile
skirt reported five cupboards where there were three. Finding something to walk
to must be forgiving — an object whose centre sits a tile outside the mark is
still the object you marked, and exactness left a bot standing beside a cupboard
insisting there were none. One margin for both is wrong whichever value it takes.

### 16. Stop with a reason; never loop — `Progress`

Every step can honestly say "not yet, try again". That is right for a walk in
progress and wrong when the reason will still hold next time. Nothing inside a
step can tell the difference; the *round* can. If a whole pass changed nothing,
going round again will not help.

**A bot that stops with a reason is worth far more than one that loops, because
the reason is the bug report.**

### 17. A compound item's state is its `Contents` count — `Inv.contents`

A fishing rod is a pole, plus a line, plus a hook, plus a bait. Each attached
part shows up as one nested `ItemInfo.Contents`, so counting them says exactly
how far the assembly has got — and it keeps saying so after a relog, after a
line snaps while nobody was watching, and after the bot is restarted. A count
kept in the bot goes wrong the first time any of those happens and never comes
right.

Attaching is `itemact` **addressed to the target item's own widget**, not to the
map and not to a gob. Confirm by the contents count going up: a part that will
not fit produces no error at all.

### 18. Equipment is not the inventory — but a cupboard is not yours — `Inv`

Two halves, and they pull in opposite directions.

**Look everywhere you carry.** Pack, every equipment slot, and the containers
hanging off the body — belt, creels, satchels. A search that only reads the pack
reports being out of hooks while wearing fifty. `Inv.equipped()` walks **all**
the slots, because the version that scanned the two that waterskins usually hang
in could not see a bucket in the character's own hand.

**And nowhere you do not.** An open cupboard's window is an `Inventory` like any
other, so a helper that walked *every* open inventory counted the cupboard's
contents as carried — and a restock that opens the cupboards in order to empty
them then concluded it already had everything it came for, closed them, and left
with an empty pack, reporting success. Every number it printed was true.

Ownership is readable: containers opened from our own equipment are
`GItem.ContentsWindow`s flagged `myOwnEquipory`. `Inv.mine()` / `Inv.allCarried()`
are ours; `Inv.foreign()` is the world's. A step that means *take from* wants
`foreign()`; a step that asks *do I have* wants `everywhere()`. Confusing them
is silent in the worst direction.

A closed container is invisible from here, which is not the same as empty —
`Upkeep.openEquippedContainers()` first.

**Count over one set and act over a smaller one and you get a true statement
about nothing.** `Inv.count`/`first` read the main pack; `countEverywhere`/
`countAll`/`everywhere` read the creels and belt too. Deciding there are three
fish with one and then reaching for one with the other produces *"no Asp in the
pack to start a pile with"* from code that had just been told there were three —
a report that is accurate, unhelpful, and points at the wrong half. `Inv.
firstEverywhere` is the partner to `countEverywhere`; pair them deliberately.

### 19. A vehicle's load has no gob id — `Vehicles`

No id — but **they are not in the same place, and the sweep already knows
where**. The lattice is built in the vehicle's own frame, so every probe point
carries how far forward or aft it lies; `Vehicles.loads` groups the hits by mesh
and returns them ordered aft-to-fore, and `unload(vehicle, front)` takes the end
you ask for. Two identical wheelbarrows are therefore distinguishable by
*position*, which is the property they actually have, rather than by identity,
which they do not.

Throwing that away was the bug: `over()` returned bare screen points, so a job
took whichever mesh the probe hit first and eventually carried a full barrow to
a fresh stockpile to fill it twice. The information had been computed and
discarded one line before it was needed.

So each end is a **slot with remembered state** — `Angler` keeps front/back
empty-or-full, asks for the end it wants, and records what went back. With one
slot free a stow can only fill that one, so putting a load back is unambiguous.

The state byte a load wears once it is out (`Cart.lookOf`) is kept as a *cross
check*, learned by demonstration at the two moments the answer is certain:
whatever it wears just before you put something in is empty, just after is full.
When the byte disagrees with the bookkeeping, the byte wins and the slot is
corrected. **An unseen state counts as acceptable**, or the first trip refuses
everything before anything has been learned.


Things on a cart or in a boat are drawn as *meshes of the vehicle*. There is
nothing to address, and a right-click at the vehicle's position takes the
**vehicle** — which, on a boat you are sitting in, is worse than nothing
happening. The only thing that knows which mesh is under a point is the
renderer, so the load is reached through the same hit test a human click goes
through: `probeAt` a sweep of points over the body, then `clickProbed` the one
that reports a mesh.

Sweep in **world coordinates**, projected. A pixel offset from the vehicle's
centre is a statement about the camera: "forty up and twenty left" is over the
deck from one angle and over open water from another, so such a sweep finds
cargo facing north and none facing east. Size it from the vehicle's own
collision outline (`Obstacles.boxOf`), never from a table of hull sizes.

Riding and towing are opposite relationships in the protocol — riding puts a
`Following` on the *character*, towing puts a `Homing` on the *vehicle* — so a
check written for one finds nothing when the other is happening. `Vehicles` is
the first; `movement/Cart` is the second.

**Riding, the vehicle IS the body.** One shape, moving as one thing, with the
character's hitbox inside it. Left in the obstacle field that hitbox gets grown
by the vehicle's radius like anything else — so the boat is charged its own
width against a copy of itself at its own centre, every cell around the start
comes out blocked, and the walker reports being enclosed in open water. So
`MoveProfile.detect` adds the rider's own id to `ignore` **explicitly**, not via
`occupants`: that list is known not to drop people who have got out, so it
cannot be trusted to contain the one who is in.

**Afloat, the body is still the CHARACTER — a boat is not routed at a boat's
size.** The server moves the character and the hull follows, so what has to fit
through a gap is a person. This is the single most expensive thing on this page,
because it looks obviously false: a boat is plainly a big object, so surely a
boat is planned as one. It was tried at the hull's half-diagonal, then at its
half-width, and every symptom that followed looked like a separate bug —

- enclosed the instant the boat launched, because `Nav.clearance` grows
  everything in the raw grid by `radius` and afloat *everything includes the
  land*, so a hull-sized radius swallows every bank a boat is launched from;
- then no safe landing anywhere, because the water close enough to hop ashore
  from is exactly the water a fat radius forbids;
- then good landing spots "the boat could not be brought onto" — the same wall,
  reported from the other side.

One cause, three faces. What afloat genuinely changes is the **ground**, not the
body: water is floor and land is wall. That inversion is real and stays; the
radius does not. Whether a *land* vehicle needs its own width is a separate
question nothing has tested, so land vehicles are left alone.

**But the hull still hits objects.** That is the other half, and leaving it out
stalls the boat just as reliably. Afloat, the ground under the boat is walked at
the character's width — a hull rides up onto the shore quite happily — while a
tree standing on that shore is hit by the *boat*. One number is wrong in both
directions at once: the character's width against objects picks landings the hull
cannot physically reach and then grinds against them; the hull's width against
terrain fences off every shoreline.

So `MoveProfile` carries `radius` (the ground) and `obstacleRadius` (objects),
and `Nav` keeps a second mask of objects alone with its own chamfer pass —
`Nav.hullClearance`. On foot the two radii are equal and that pass does nothing.
`Approach` tests at `obstacleRadius`, since its field is built from gobs.

`extent` is a third thing again: the half-length, for standing back from a click
rather than fitting through a gap.

**A shouldered load is a wall wrapped round the character** for exactly the same
reason — it stands where the character stands, so at zero range every route out
is blocked and the walker reports being enclosed on an empty beach.

Do not keep a list of these by hand. The server *states* what is on the
shoulder: lifting attaches the load to a bone of the lifter, so the **load** gets
a `Following` whose `tgt` is the character (riding is the mirror — a `Following`
on the *character* aimed at the vehicle). `MoveProfile.shouldered` reads that,
and `detect` folds it into `ignore` in every branch. A bot inherits it with no
bookkeeping to forget.

Bookkeeping was the bug. `Carry` records what *it* lifts, which covers everything
picked up mid-run and nothing already held at the start — and a bot handed a boat
at startup is how every trip begins. `Carry.tookOn` and `Steersman.carried`
remain, and are now belt to that braces.

**Getting out of a boat is a ctrl+click, and the click chooses a DIRECTION, not
a destination.** There is no menu option. The character is thrown about one tile
clear of the boat along the bearing of the click and stops there — they are not
walked to what was clicked. So "click a land tile" is *not* the safe rule and
believing it is drowns the character: click a beach across eight tiles of water
and they land in the water, swimming, eight tiles short of it.

What must be dry is the **landing**, and it is a corridor rather than a point,
because the hop distance is not published and is therefore a guess.
`Waters.landingBearing` demands dry ground along the whole run from ¾ of a tile
to 2¼ tiles out, over 32 bearings, and prefers the one with the most land behind
it so a beach beats a sandbar. `Waters.landings` returns only water a boat can
actually be left from — which is a strictly smaller set than water that touches
land.

`Vehicles.leave()` deliberately takes **no argument**: a caller that knew a
better tile than the check is exactly the caller it exists to prevent. It
re-derives the bearing from where the boat is at the moment of the click,
because a walk that stopped a tile short lands the character a tile short.
Unreadable ground counts as water — "not streamed in yet" and "that is the sea"
are indistinguishable from here, and only one is survivable to be wrong about.
Afterwards it reads the ground underfoot and says so loudly if it is water.

### 20. An armed action's target click is a straight run — `Carry.lift`

"Lift" is not something done *to* an object. It arms the cursor, and the next
click names the target — and that click, like every click in this game, makes
the character run at the thing **in a straight line with no routing whatever**.

So the clear run must exist *before* the click is sent. `Carry.lift` takes the
`Bot` and approaches through `Approach` for that reason: it is not optional and
must not be the caller's to remember. Getting it backwards is not a slow lift,
it is a character walking into a fence with an armed cursor and a bot waiting on
a pose that will never arrive.

The wire name is `"carry"` — known, not guessed: it is what the client's own
lift hotkey sends and it has been picking logs up in this tree for months. Wait
on `Act.armed()` before the target click; one sent before the action arms is
swallowed silently.

`Act.disarm()` sends an `act` message with no arguments — the client's own
cancel, the same thing escape does. Worth sending before arming, so a leftover
cursor does not make the target click fire the *previous* action. It is **not**
worth sending before every walk: an armed cursor is the normal state while an
action is in progress, and cancelling it wholesale throws away work in flight.

**A walk that ends exactly where it began is a state problem, not a routing
one.** The server ignores movement in several states, and from the walker's side
they are indistinguishable: clicks go out, the position never changes, the route
is replanned around a character who never left, and it looks like a pathfinding
fault. `Bot.walkTo` notices zero displacement and prints `whyStuck()` — poses,
cursor, busy, hand, placement ghost, profile — because guessing which state it
was costs an evening per guess.

### 21. A live reading must never do a round trip — debug panels

A panel redraws from inside a widget's `tick`, which runs **holding
`synchronized(ui)`**. Anything there that waits on another thread cannot be
answered, because the thread that would answer it takes that same monitor
first. `MapView.probeAt` is delivered under `synchronized(ui)`, so a probe from
a tick blocks for its full timeout and then returns nothing — and a cargo sweep
is a few hundred probes, which is a client that has hung.

That is exactly detectable, so it is refused rather than written down:
`probeAt` returns null when `Thread.holdsLock(ui)`, and `Vehicles.canProbe()`
says the same thing to callers. A panel wants `Vehicles.lastCargo()` — whatever
the last real count found, labelled with its age. **A stale number costs
nothing; a fresh one costs the client.**

The cheaper cousin of the same mistake: `Inv.countEverywhere` enumerates every
window to answer about one name, so asking it about forty names walks that list
forty times, twice a second. `Inv.countAll(names)` is one pass for the whole
set. Where the question is about a set, ask it about the set.

**And the general form, which is not about round trips at all: a reading must
never do work the UI thread has to wait for.** A blocking call is only the
loudest version. `AnglerWindow` computed its rows in `tick`, and one of them
called `nextSample()` — a flood over the water out to `reachTiles`, thousands of
tile reads, twice a second, on the thread that draws the game. Nothing deadlocks;
the client simply stops, and it stops *worse the longer the job runs*, because
the search grows. Which reads as "surveying freezes the game" and sends you
looking at the survey.

So the panel owns a daemon thread that composes finished strings, and `tick`
copies them into labels and does nothing else. Widget reads stay on the UI
thread — `AnglerWindow.tick` captures the bot, the reader only asks it questions.
Half-second-stale text is free; a live panel is not.

### 22. Deep water is a moat, so do not run from the bank — `Safety.sanctuary`

Nothing that walks reaches a boat on deep water. Fleeing from there is not
merely unnecessary, it is harmful: the only route away crosses the shallows the
animal is standing in. A bot that knows it is somewhere unreachable sets
`safe.sanctuary` and the flee step declines to fire. Distance is the wrong
question wherever the ground itself is the defence.

### 21a. An unfamiliar state is not evidence of anything

`Cart` recognises a towed load by the state byte it wears, learned from
sightings. It also had a third rule: *this kind has been seen parked, and this
one looks different, so it must be tilted*. That reads every state nobody has
catalogued as a tow — and a vehicle has more states than parked-and-tilted: a
boat afloat, the same boat on grass, a cart with something in it.

The result was a bot that set its boat down at the hearth, latched onto a
vehicle standing nearby, switched to `TOWING`, and asked for a **haul** route to
the tackle cupboards — `No way through for the cart`, for a cart nobody was
touching, on a walk with nothing to do with carts.

Two things count as evidence and both remain: a state already proven by a
`Homing` sighting, and a gob's own state changing *out of* a known parked look,
which is a lift happening in front of you. Being near something unusual is not
the same as holding it.

### 22a. Solidity is a property of the BODY, not of the world

A hearth fire (`gfx/terobjs/pow`) has a footprint and no collision a person can
hit: you run straight through it on foot, and a cart has to go round. Nothing in
the resource distinguishes those two answers, because they are answers to
different questions.

`Nav.solidWhenNothingIs` force-stamps gobs whose only collision layer is a
non-hitable one — added so hauls would avoid exactly this object, and correct
for that. Applied unconditionally it also fences a person off from something
they can walk through, and a hearth teleport then lands inside a wall of its own
making. So it is gated on `profile.rig`: towing or riding, yes; on foot, no.

`MoveProfile.solid()` is the one place to ask, and `NOT_SOLID` is for things
nothing collides with at all (fishing nets).

### 22b. You cannot be blocked by something you are standing in

A hearth teleport lands the character within the hearth fire's own outline, and
a minehole or doorway can do the same. Every cell the escape search can reach is
then blocked and the walker reports being **enclosed** somewhere it has just
arrived — `room here: 0.0 from terrain, 0.0 from objects`. It looks like a
routing fault and is not one.

Exempting the cell under our feet does not fix it: the outline covers whatever
it covers, so the neighbours are blocked too and A* still has nowhere to go.
`Nav.obstacles` therefore skips **the whole shape** when the player's position
is inside its polygon — tested against the polygon, never against an assumed
size. Nothing is lost: step clear and the test stops passing and it is solid
again.

The same rule, in three places now: the boat's own cargo (`hullClearance`), the
ground underfoot, and any obstacle we are inside. Whatever we are demonstrably
in is not what is holding us.

### 22c. There is a list of what exists, and it is the map icons — `Icons`

"Visit one of every tree" needs a definition of every tree, and nothing in this
client offers one — except the list the **Map Icons settings window** is built
from, which knows every tree, bush, herb and ore it has been told about, carries
the human name for each, and already sorts them into categories. Read it
(`gui.iconconf`) rather than hand-writing a list of species that is out of date
by the next patch.

Identity is the **icon** resource, not the gob resource: the thing in front of
you is `gfx/terobjs/trees/oak` and the catalogue row is
`gfx/terobjs/mm/trees/oak`. The gob *states* which icon it is drawn with
(`GobIcon`), so the translation is read, never inferred from the two names
looking alike. Things with no icon — a felled log — have no identity here and
`Icons.resOf` says null rather than inventing one; their own resource name is
the better key anyway, since what a log can be turned into is a property of the
log and not of the tree it came off.

`GobCategory.categorize` takes a bare resource name now, so a live gob and a
settings row go through **one** reading of "is this a tree". See trap 24.

### 23. Never invent a size

Every extent comes from `Obstacles`, which reads the same layers the client
draws and `Shift+B` outlines — following `RenderLink.MeshMat`, because plenty of
objects carry no collision layer of their own and a reader that forgets the link
finds nothing and calls it unknown. A guessed size is not even wrong in a fixed
direction, and it makes the packer, the router and the parker believe in
different shapes.

### 24. One fact, one reading — stated beats inferred

Two pieces of code answering the same question two ways will eventually disagree,
and the failure is not an error message. It is a loop.

`Vehicles.aboard` said yes while `MoveProfile.detect` said on foot, so the bot
climbed into a rowboat it was already sitting in a few hundred times a second.
Both readings were defensible. Only one was *stated*: riding sets
`occupiedGobID`. The other was **inferred** — `detect` consulted `Cart.towedBy`
first, which decides from a state byte whose meaning it learned by watching, and
a hull afloat wears a different byte from one on grass. So launching a boat
looked exactly like tilting one up behind you.

Two rules fell out of it, and they generalise past boats:

- **Ask the stated thing before the inferred thing.** `detect` now resolves
  riding first and only asks about towing when we are not in anything. Nothing
  is lost: you cannot tow what you are sitting in, and a cart behind a ridden
  horse homes on the *horse*, so `Cart` never claimed it anyway.
- **Do not write the reading twice.** `Vehicles.ridden` delegates to
  `MoveProfile.occupied`. A second implementation of a question is a second
  answer waiting to happen.
- **Which way the attachment points is the answer.** Riding puts a `Following`
  on the CHARACTER aimed at the vehicle — we hang off the boat. Pushing a
  wheelbarrow is the other way round: the barrow hangs off us. Both set
  `occupiedGobID`, and once the barrow is stowed *in* the boat they sit at the
  same spot, so neither the id nor the distance separates them. The direction
  does, and it is stated rather than inferred. `MoveProfile.occupied` reads the
  character's own `Following` first, and never returns anything that is in
  `shouldered()` — a thing hanging off us is one we push, never one that
  carries us.
- **A stated thing can still be stale, so sanity-check it against geometry.**
  Both `occupiedGobID` and `occupants` go stale: taking hold of a wheelbarrow
  marks it occupied and stowing it does not always take that back, so a
  character sitting in a rowboat read as *riding a barrow four tiles away on the
  beach*. Everything downstream then followed correctly from that — the boat
  approached at the barrow's width, `board()` returning "already aboard" without
  boarding, and `afloat` false because a barrow on sand is not on water.
  `MoveProfile.occupied` takes the nearest claim within `RIDE_RANGE` and ignores
  the rest: **a vehicle you are in cannot be somewhere else.** That is not a
  heuristic, it is what riding means, and it settles both claims without having
  to work out which one lied.

Where an inference can be settled by something we did, settle it: `Vehicles.board`
tells `Cart.letGo` that we are aboard, and `Carry.putDown` hands a set-down hull
to `Cart.letGo(gob, before)` so its resting look is learned from a demonstration
instead of guessed at.

And the loop itself is a bug of its own. A step that cannot finish must **stop
with a reason** — `Angler.launch` returned `true` on both its failure paths, and
the round loop's stuck check sits after a fishing step that a failed launch never
reaches. A guard that can only fire downstream of the thing that is stuck is not
a guard.

---

## Writing a new bot

```java
public class MyBot extends Bot {
    private final Anchor work;

    public MyBot(GameUI gui, Anchor work) {
        super(gui, "My Bot");
        this.work = work;
    }

    public void run() {
        rig();
        tell("starting.");
        try {
            while (!stopping()) {
                check();
                if (safe.fleeIfNeeded()) continue;      // always, between actions
                if (!doOneRound()) break;
                if (!progress.saw(shape())) {           // stop with a reason
                    fail("nothing changed for several rounds — " + why());
                    break;
                }
            }
        } catch (InterruptedException e) {
            status("Stopped.");
        }
    }

    private boolean doOneRound() throws InterruptedException {
        Gob target = Gobs.nearest(gui, work, "gfx/terobjs/whatever");
        if (target == null) { fail("nothing in the marked area " + work); return false; }
        if (!walkBeside(target)) { warn("couldn't get to it"); return true; }
        if (!act.pick(target, "Open")) return true;      // by name
        ...
    }
}
```

### Checklist before you call a bot done

- [ ] `check()` in every loop — a loop without it cannot be turned off.
- [ ] `safe.fleeIfNeeded()` between actions, not just at the top.
- [ ] No `Thread.sleep` waiting for the server. Idle cadences only.
- [ ] `walkBeside(gob)`, never `walkTo(gob.rc)`.
- [ ] Every failure path says *why*, with the numbers in it.
- [ ] Every guess (an action name, a petal name, a state bit) is a **public
      field** and its live value is printed somewhere, so correcting it is one
      edit rather than another debugging session.
- [ ] A debug panel showing what the bot can see, not what it concluded.

### On debug panels

Print **what the bot can see**, not what it decided. `fireplace: state 15
0b00001111 -> LIT` is worth a hundred runs of `fireplace: out`. Every guess in
this framework earned its way into a panel by being wrong once, and every one of
them was then settled in a single glance instead of another round trip.

---

## Where the bodies are buried

Things that are still guesses, kept honest as public fields:

| Guess | Where | How to check it |
|---|---|---|
| `litMask = 4` | `GrubStocker` | Panel prints the live byte in binary. |
| `hearthOption = "Open"` | `GrubStocker` | Panel prints every petal with its index. |
| `lightAction = "Light fire"` | `GrubStocker` | `act.actionsLike("fire")` in the panel. |
| `fuelSize = 2×2` | `GrubStocker` | Panel prints `free N/reserve M`. |
| `ticksPerGrub = 2` | `GrubStocker` | Craft loop reports what it consumed. |
| `liftAction = "carry"` | `bot/Carry` | Panel prints the cursor after arming; it changes when it takes. |
| `FISH_WINDOW = "This is bait"` | `Angler` | Panel says whether a window came up at all. |
| `FISH_POSE = "fishidle"` | `Angler` | Panel prints `pose fishing=`. |
| `grabBarrowAfterPlacing` | `Angler` | Panel prints the barrow's live state byte. |
| Daypart boundaries | `bot/Almanac` | Panel prints the clock and the bucket together. |

Known gaps worth doing next:

- **`TreeChopper` has not been migrated onto `Bot`.** It works, and it is 2 300
  lines, so it was left alone deliberately. Its geometry helpers (`overlap`,
  `blockers`, `clearX`, `stackPlan`) are still private and are the next things
  that should move — probably into `movement/Obstacles` and a new
  `bot/Packing`. Its `startPlacing`/`finishPlacing` are superseded by
  `bot/Placing`.
- **`Traveller`'s last leg aims at an area's centre.** That is the root cause of
  "no way through here" when a marked area is full of furniture. It should aim
  at reachable ground near the mark. Fixing it there fixes it for every bot; the
  current per-bot workaround is to treat `goTo` as best-effort and look around
  afterwards.
- **Cart position is not persisted across restarts,** and a cart on another
  level cannot be fetched.
- **A vehicle's cargo can be counted and taken but not identified.** The meshes
  carry no names, so "which of the two wheelbarrows in the boat still has room"
  cannot be asked — only observed, by a dump leaving items behind. If a way to
  read them turns up, `Vehicles.cargo` is where it goes.
- **`TreeChopper` still has its own copy of the mesh-probe trick**
  (`countCartLoad`, `takeFromCart`, `overCart`). `bot/Vehicles` is the general
  version; the chopper was left alone deliberately, and merging them is the next
  thing that should happen to it.
- **`TreeChopper` still has its own copy of the felling wait** (`awaitLogs`,
  `isTree`, `isLog`, `claimFallen`). `bot/Felling` is the general version and
  everything written since goes through it; the chopper was again left alone
  deliberately. Two copies of "do not move while a tree is falling" is exactly
  the duplication this document exists to stop, so this one is on the list
  rather than in the wild.

---

## The bots

| Bot | What it does |
|---|---|
| `TreeChopper` | Fells a marked patch and carts the logs to another. |
| `GrubStocker` | Collects ticks, cooks them, stocks the cupboards. |
| `Angler` | Surveys the water, then works the best spot. |
| `Discoverer` | Meets one of every tree, bush and forageable, takes every option each offers once, and drops the results. |

`Discoverer` is the one to read for a worked example of the newer pieces: it is
the reason `Icons`, `Felling` and `Act.open` exist, and it is short because all
three of them are somewhere else.

Its shape is worth borrowing where a job is *coverage* rather than *throughput*:
the valuable act is the first of each kind and the second is worth nothing, so
it keeps a ledger on disk, represents each unchecked kind by its **nearest**
instance only, and scores bearings by unchecked kinds rather than by objects —
forty oaks in one direction are one tick on the checklist, and a bot that counts
objects walks into the middle of them every time.
