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

## Building

```
./Build-Dev.bat        # -> build/hafen.jar
```

`BUILD SUCCESSFUL` appears more than once in the output; check for
`.java:NNN: error` before believing it. Verifying a change means confirming it in
the source **and** in the compiled class — an edit script that silently failed
its assertions will still produce a successful build of the old code.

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
