# Hurricane — working notes

A custom fork of the Haven & Hearth client. The part under active development is
the **botting framework** in `src/haven/automated/`.

## Read this first

**[`src/haven/automated/FRAMEWORK.md`](src/haven/automated/FRAMEWORK.md)** — the
framework, its rules, and a catalogue of the traps in this client's protocol.
Read it before writing or changing any bot. It is not optional background; most
of it is written down precisely because it was learned the expensive way.

The single rule it exists to enforce:

> **If a second bot could conceivably need it, it does not belong inside a bot.**

Walking up to an object, counting inventory, answering a flower menu, waiting on
the server, noticing an animal — none of that is about any particular job. It
goes in `automated/movement/`, `automated/world/` or `automated/bot/`. A bot file
should read as a description of a job and contain nothing else.

## This tree, and the stale copy of it

The live project is **`%USERPROFILE%\Desktop\Hurricane\`**. There is a second,
months-old copy at `%USERPROFILE%\Hurricane\` that looks identical and
compiles perfectly well — editing it changes nothing you run. Tell them apart by
`.git`, this file, `.vscode/` and `Release/`, which only the real one has. A
whole round of work has already been lost to it.

## Building

```
./Build-Dev.bat        # -> build/hafen.jar
./Run-Tests.bat        # -> the checks in src/haven/checks
./Merge-Update.bat     # -> fetch, merge origin/master, build, deploy
./Deploy.bat           # -> copy the build to the game folder
```

`BUILD SUCCESSFUL` appears more than once in the output; check for
`.java:NNN: error` before believing it. Verifying a change means confirming it in
the source **and** in the compiled class — an edit script that silently failed
its assertions will still produce a successful build of the old code.

## Checks

`src/haven/checks/` holds plain-`main` checks over the logic that can be
exercised without a client — geometry, arithmetic, precedence rules. No JUnit,
nothing to fetch. `Run-Tests.bat` runs them all against the last build; add one
by subclassing `Check` and putting it in `Check.ALL`.

They exist because the next person here is likely an AI with no memory of why a
number is what it is, and a failing check is the cheapest way to say "that
mattered". They do **not** cover bot behaviour, which is only really provable in
game.

## Much of the UI is not in this tree

Windows like Land Survey arrive from the server as Java bytecode inside a
`.res`, so there is no source here to edit and no type to compile against.
`etc/unres.py` unpacks one:

```
python etc/unres.py <file.res> <outdir>
```

Preloaded resources are in `lib/ext/hafen-res.jar`; everything else is in the
runtime cache under `%APPDATA%\Haven and Hearth\data\` with hashed filenames, so
find one by content (`grep -rl "urvey" .`). A `src` layer is readable Java, a
`code` layer is a class file, and `codeentry` names the entry point. Run `javap`
over the result before reflecting against it — the source dump tells you what a
field is called, the bytecode proves it.

Two ways to change one. A file in this tree's `res/` shadows the server's copy,
because `Resource.remote()` chains to `Resource.local()` whose first source is
the client's own `res/` folder — but that pins private copies of *every* class
in that resource against all future revisions of it. Usually better: leave the
resource alone and patch the live widget from outside, as `LandSurveyTools`
does, hooking `UI.NewWidget.run`/`UI.AddWidget.run` and matching on the class
name. Fail soft; a fork does not get to insist on the shape of a server
resource.

Related trap, and it has two halves that each cost a character:

`Gob.Overlay.spr` is built lazily from its `Sprite.Mill`, so it is null for the
first moments after an overlay arrives — exactly when anything reacting to a new
overlay looks at it. Read the identity from the mill, not the sprite.

But **there are two mills of identical shape and no common supertype**:
`OCache.OlSprite` for overlays the *server* puts on a gob (cave dust, most of
what a bot watches), and `Sprite.Mill.FromRes` for ones the *client* adds via
`Gob.addol(res, sdt)`. Checking for one silently never matches the other. The
mining bot handled only `FromRes`, so every real dust overlay fell through to
the null sprite, read as "no dust", and marked eight walls safe that were not.

Always go through **`haven.Overlays`** (`res`, `sdt`, `name`), which knows both.
Never write `instanceof Sprite.Mill.FromRes` in new code.

One more of the same shape, in the shader layer:

`ValBlock.cons` sets `lock = true` and *then* runs every value modifier, so a
`Homo3D.frageyen`/`fragedir` reached for the first time from inside a `.mod(...)`
lambda throws `value-block is locked for construction` and kills the UI thread
while the program is being built. Touch the value eagerly in `modify()` and only
*refer* to it inside the lambda, as `BumpMap` and `WaterTile` do. It hides well:
only the per-fragment `Phong` constructor creates `eyen`, so anything that gets
away with it is being rescued by whatever else is in that program.

## House rules

- **Never invent a size or a name.** Extents come from `Obstacles` (the same
  layers `Shift+B` draws). Resource names, item names, flower-menu petal names
  and state bytes can all be checked against what is on screen; action strings
  and petal indices cannot. Where something must be guessed, make it a public
  field and print its live value in a debug panel.
- **Never sleep waiting for the server.** Wait on the condition and return
  whether it happened. A fixed pause cannot distinguish "it worked" from "it
  did not", which is how failures get misdiagnosed as the *next* step's problem.
- **Never touch the mouse.** Every interaction is a widget message addressed by
  gob id.
- **Stop with a reason rather than looping.** The reason is the bug report.
- **Do not touch the on-foot movement logic in `Steersman` without cause.** It
  is load-bearing for every bot and has been stable for a long time.
- `TreeChopper` works and has not been migrated onto `Bot`. Leave it working;
  migrate deliberately, not incidentally.

## Debugging a misbehaving bot

Read the **status lines**, not the symptom. They identify the code path exactly:
`Walking to 'x' (~N tiles)` is `Traveller`/`goTo` (an *area* route),
`Walking — N tiles to go` is `Steersman`/`walkTo` (a *point* route). Fixing code
that the log shows was never reached is the most expensive mistake available
here, and it has been made repeatedly.
