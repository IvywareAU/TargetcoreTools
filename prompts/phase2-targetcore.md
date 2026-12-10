# Phase 2, Targetcore side: the debug hub (prompt for a separate session)

Start `claude` in `C:\_Dev\_ClaudeCode\MSCS\Targetcore`, switch to plan mode, and paste the
prompt below. Review the plan before accepting it.

---

Read `C:\_Dev\_ClaudeCode\MSCS\TargetcoreTools\docs\debug-hub-v0.md` first. It is the contract;
implement it exactly. If something in it cannot be done as written, stop and tell me what and
why. Do not change the spec from this session: spec changes go through the TargetcoreTools repo.

Work on a new branch `debug-hub-v0`. Plan first, then build. Toolchain: Visual Studio 2026 only
(v145, `vswhere -version "[18.0,19.0)"`), no fallback.

## What to build

1. **Build flag `P2P_DEBUG_HUB`**, off by default.
   - vcxproj: a new configuration `DebugHub|x64` (Debug settings plus the define) whose output is
     `out\x64\DebugHub\Targetcore.dll` (and `Msgcore.dll` next to it if the project copies it).
   - CMake: `option(P2P_DEBUG_HUB "..." OFF)` adding the define.
   - With the flag off, nothing changes: no new code, symbols or exports in Debug, Release,
     DebugLib or ReleaseLib.

2. **`P2PeerDebug.h` / `P2PeerDebug.cpp`** (compiled only with the flag): the debug hub.
   - Message IDs as `#define P2Pmsg_DbgHello L"DbgHello"` etc., exactly as in the spec.
   - Activation at library startup (`StartupP2Pmsg` or the nearest equivalent) from the env vars
     in spec §1. One stderr line on failure; the node keeps running.
   - Its own root hub, own pump thread (spawned like any hub), service connection for peer
     `TargetcoreTools.Debugger` on `P2P_DEBUG_HUB_BIND:P2P_DEBUG_HUB_PORT`, identity
     `debug.key`, allow-list `allow.txt`, `RequireAuth` on.
   - Requests and replies per spec §2: `DbgHello`, `DbgTree`, `DbgPumps`, `DbgWatch`, `DbgBye`,
     replies as `P2Pmsg_DbgReply` with `re`/`more`/`end`, payload ≤ 30000 bytes per message
     (the wire frame limit is `MAX_P2Psize` = 32768).
   - Snapshots: reuse the P2PeerExplorer queries (`QueryP2PmsgExp_Hub/_Pmp/_Con`,
     `P2Pwin32.cpp` around 2166-2460) and `GetP2PmsgCount` / `GetP2PmsgHubQueCount`; the hub
     tree as in the C++23 agent's `describe()` (`_NextStep\C++23\libtargetcore\src\attach.cpp`
     119-172) adapted to the production hub manager.
   - Traffic: a lock-free ring (8192 entries) filled by hooks, drained on the debug hub's pump,
     decoded with Msgcore into the `fields` text of spec §2 (bounded, 2048 chars), batched into
     `P2Pmsg_DbgTraffic` messages every ≤50 ms, `dropped` records after losses.

3. **Hooks**, each under `#ifdef P2P_DEBUG_HUB` and each a single relaxed atomic load when
   nobody watches (spec §3):
   - `DispatchP2Pmsg` entry (`P2Pwin32.cpp` ~4548): action `dispatch`.
   - `TryInlineDispatchP2Pmsg` (~4120): action `inline`.
   - `P2PeerHub::RouteP2PeerMsg` just before the send to the chosen connection
     (`P2PeerHub.cpp` ~1244): action `route`, note = next hop.
   - Skip messages to or from the debug hub itself.
   Hooks copy a bounded snapshot; they never block, lock, allocate unboundedly, or post.

4. **Tests** in the sibling MscsUnitTests repo, where Targetcore's ctest suite lives, on its own
   `debug-hub-v0` branch, registered only when Targetcore is configured with the flag:
   - An in-process test: start a node hub and the debug hub (env vars set by the test), a client
     hub `TargetcoreTools.Debugger` with its own key on the allow-list, connect, then
     `DbgHello` (check `hello`/`cap`), `DbgTree` (the node hub is listed), `DbgPumps` (a `pump`
     record for the node hub's pump), `DbgWatch 1`, pump 10,000 messages through the node hub:
     every one appears as a `msg` record or is counted in `dropped`, and their decoded `fields`
     match what was sent; `DbgWatch 0`; `DbgBye`; the node hub keeps working after detach.
   - Refusals: an adapter key not on the allow-list cannot attach; with `P2P_DEBUG_HUB_PORT`
     unset, nothing listens.
   - The existing Targetcore test suite passes in the flagged and unflagged builds.

5. **Release check**: build Release with the flag off before and after your change and show
   `dumpbin /exports` and `dumpbin /symbols` (for the static lib) diffs: no new exports, no
   `Dbg`/`P2PeerDebug` symbols.

## Known C API issue (found from the Java side, 11 Dec 2026)

`p2peerconwsa_client_factory` / `_service_factory` take the port as `short`. A port above 32767
(every Windows ephemeral port) arrives negative and the Debug build asserts (exit 0x80000003);
the Java binding casts `(short) port`. Choose debug-hub test ports below 32768. Fixing the C API
to `unsigned short` is a separate change: mention it in your note, do not fold it into this branch.

## Deliverable

- Branch `debug-hub-v0`, committed (not merged, not pushed).
- The path to the flagged `Targetcore.dll` (and `Msgcore.dll`) and the test output.
- A short note listing anything that differs from the spec, with the reason. I will bring it back
  to the TargetcoreTools session, which owns the spec and runs the attach/detach gate against
  `_Targetcore_UseExamples\DirectExamples` AlexTest with the flagged DLL.
