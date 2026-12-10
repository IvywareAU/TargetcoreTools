# Debug hub protocol, v1 (D2: break and step)

Status: Phase 3 contract. v1 is v0 ([debug-hub-v0.md](debug-hub-v0.md)) plus what this file adds.
Everything in v0 still holds unless a section below says otherwise. `hello` still reads
`kgn-attach 2`; a node that serves v1 adds `break` and `step` to its `cap` record.

## 1. What a hold is

A **hold** stops one pump thread just before it dispatches one application message. It happens at
the entry of `DispatchP2Pmsg`, which is where the v0 `dispatch` and `inline` taps already sit and
where the message's handler would run next. A held pump is in the same state as one running a
slow handler, so a hold adds no lock and no lock order that a handler could not already cause.
The held thread is the pump's own thread (for `inline`, the thread whose recv completion is
dispatching), and its ID is the `pumpId` that `DbgPumps` reports.

A hold never happens:
- on the debug hub's own pump;
- for a debug-hub topic (`Dbg…`), or a message whose src or dst is the debug hub or
  `TargetcoreTools.Debugger`;
- at a `route` (v1 holds dispatches only; routing is shown as hops, §5).

While a pump is held, the messages behind it wait in its queue as they would behind a slow
handler. Other pumps keep running unless they are held too.

Everything else a slow handler implies applies as well. Two examples:
- An application that closes a hub whose pump is held (`CloseHub` waits for the hub's thread)
  waits until the adapter resumes that pump or detaches.
- A peer that times out a reply sees the held message as late.
That is why holds are a test-node feature and `P2P_DEBUG_HUB_HOLD=off` exists.

## 2. Activation and safety

`cap break step` is served when the node was built with `P2P_DEBUG_HUB` and the debug hub is on
(v0 §1). One more variable:

| Variable | Default | Meaning |
| --- | --- | --- |
| `P2P_DEBUG_HUB_HOLD` | unset = `safe` | `safe`: holds allowed unless the process has an RS-232 or DMX512 connection; `force`: holds allowed on any transport; `off`: no holds, `cap` omits `break` and `step` |

In `safe` mode, `DbgBreak` (with a non-empty set) and `DbgPause` check the process's connections
at the time of the request, and refuse with `error unsafe <text>` naming the first serial or DMX
connection found. A connection opened later is not checked again; that is the operator's call.

Holds end, all at once and without dispatching anything twice, when:
- the adapter sends `DbgBye`, or its link closes (v0 §2): breakpoints are cleared, pause and
  pending steps are cancelled, and every held pump resumes;
- the library shuts down (`CleanupP2Pmsg`): the same, before the debug hub stops.

## 3. Requests

| Message ID (wire literal) | Direction | Payload |
| --- | --- | --- |
| `P2Pmsg_DbgBreak` (`L"DbgBreak"`) | adapter → node | `bp <topic>` records, one per topic (wire literal); empty clears |
| `P2Pmsg_DbgPause` (`L"DbgPause"`) | adapter → node | empty |
| `P2Pmsg_DbgResume` (`L"DbgResume"`) | adapter → node | one record: `continue all`, `continue <thread>`, or `step <thread>` |
| `P2Pmsg_DbgHeld` (`L"DbgHeld"`) | adapter → node | empty |
| `P2Pmsg_DbgStop` (`L"DbgStop"`) | node → adapter | `stop` records, pushed as pumps stop |

Requests keep v0's rules: one outstanding at a time, replies in `DbgReply` with the
`re`/`more`/`end` framing, `error` records on refusal.

**DbgBreak** replaces the node's whole breakpoint set (DAP's `setFunctionBreakpoints` model).
Matching is on the topic's wire literal only, exact and case-sensitive. A pump whose next message
has a topic in the set stops with reason `break`.
```
re     DbgBreak  1
armed  <number of topics>
end
```

**DbgPause** sets pause: every pump that may be held (§1) stops at its next dispatch with reason
`pause`. An idle pump stops when its next message arrives, not before.
```
re       DbgPause  1
pausing  1
end
```

**DbgResume**
- `continue all`: clears pause and every pending step, and resumes every held pump. The
  breakpoint set stays.
- `continue <thread>`: resumes that pump only. If pause is still set it stops again at its next
  dispatch.
- `step <thread>`: resumes that pump to dispatch its held message, and stops it again at its next
  dispatch with reason `step`. The other pumps stay as they are.

A `<thread>` that is not held answers `error unknown <text>` for `step` and is a no-op for
`continue`.
```
re       DbgResume  1
resumed  <number of pumps resumed>
end
```

**DbgHeld** lists the held pumps and whether pause is set, so an adapter that attaches to a node
that is already holding (it should not be, §2) or that missed a `DbgStop` can recover.
```
re       DbgHeld  1
pausing  0|1
held     <hold>  <thread>  <hub>  <action>  <reason>  <src>  <dst>  <topic>  <fields>
end
```

## 4. Stops

The node pushes one `DbgStop` message per batch of new stops (it checks every 20 ms while any
breakpoint, pause, step or hold exists):
```
stop  <hold>  <thread>  <hub>  <action>  <reason>  <src>  <dst>  <topic>  <fields>
```
- `hold`: per process, monotonic, starts at 1; it names this stop until the pump resumes.
- `thread`: the held pump's ID (Win32 thread ID).
- `hub`: the address of the hub whose pump it is, as in v0 `msg`.
- `action`: `dispatch` or `inline` (v0 §2).
- `reason`: `break`, `pause` or `step`. A stop that matches a breakpoint while pause or a step is
  also pending reports `break`.
- `src`, `dst`, `topic`: as in v0 `msg`.
- `fields`: the held message decoded as in v0 §2, but cut at 8192 characters instead of 2048,
  and not subject to v0's 4 KB image limit (the holding thread copies the whole image, up to
  64 KB; above that `fields` is `@trunc:blob=<size> bytes`).

A `held` record in `DbgHeld` has the same fields.

The node does not tell the adapter when a hold ends: it ends exactly when the adapter's
`DbgResume` (or detach) says so.

## 5. What the adapter does (not the node)

The node matches topics. Everything else about a breakpoint is the adapter's:
- **Hub filters** (`P2Pmsg_X@Hub.Address`), **conditions** on fields and **hit counts** are
  evaluated in the adapter when a `break` stop arrives. A stop that does not qualify is resumed
  at once with `continue <thread>`. A hold therefore costs one round trip for every dispatch of a
  breakpoint topic, qualifying or not; that is acceptable on a test node and is why conditions
  are not a v1 node feature.
- **The hop stack** is built from the stop, the hub tree and the source index: the handler (the
  hub's class and its map chain, from the index), the hub, each `route` record seen for the same
  topic, src and dst in the traffic tail before the stop (only while watching), and the origin
  (`src`).

## 6. Versioning

A node without `break`/`step` in `cap` gets no v1 request. A v0 adapter never sends one, and the
gate (`g_dbgWatchers`) keeps v0's one-relaxed-load cost when nobody watches and nothing is held.

## 7. The v1 implementation

Targetcore branch `debug-hub-v1` (off `debug-hub-v0`), tests in MscsUnitTests branch
`debug-hub-v1` (`p2p_debughub_hold`, port 7866). Both are committed, not merged and not pushed.
How it settles what this spec leaves open:

- **The gate.** `g_dbgWatchers` became a bit set: `P2PdbgGate_Watch` (v0 watching) and
  `P2PdbgGate_Hold` (any breakpoint, pause, pending step or held pump). Every hook still reads it
  once, relaxed, and does nothing more when it is 0. The hook sites in `P2Pwin32.cpp` and
  `P2PeerHub.cpp` did not change; `P2PdbgTap` copies into the ring for the watch bit and calls
  the hold point for the hold bit.
- **Locking.** One mutex and one condition variable guard the whole hold state. Pumps take the
  mutex only while the hold bit is set, and a held pump waits on the condition variable without
  holding it. The debug hub never does anything under the mutex that could wait on a pump.
- **The image.** The holding thread copies its message's image (up to 64 KB) before it waits.
  The debug hub decodes that copy and never touches the live message.
- **The decision is made twice.** It is taken once before the image copy and once again after it,
  under the mutex. A resume or detach that lands in between therefore never leaves a stale hold.
- **Shutdown.** `CleanupP2Pmsg` releases every hold, refuses new ones, and waits up to 2 s for
  held pumps to leave before it stops the debug hub.
- **Safety.** The serial/DMX check is a `dynamic_cast` to `P2PeerCon232` / `P2PeerConDmx` over
  every hub's connections, taken from the same registry snapshot as `DbgTree`.
- **Release builds.** Release exports (1119 names) are identical before and after the change,
  and ReleaseLib has no debug-hub symbols.
