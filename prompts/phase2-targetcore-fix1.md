# Debug hub v0, fix 1: a reattach straight after DbgBye loses its link

For a session in `C:\_Dev\_ClaudeCode\MSCS\Targetcore`, on the existing `debug-hub-v0` branch
(and MscsUnitTests on its `debug-hub-v0` branch). Plan first, then build. Commit on those
branches; do not push or merge.

**Done 11 Dec 2026 from the TargetcoreTools session:** Targetcore 6f368c4 and MscsUnitTests
4b8ca24 on their `debug-hub-v0` branches, not pushed.

## What happens

Found by TargetcoreTools' Phase 2 gate (`dap/src/test/…/DapAttachGateTest`). The gate runs
AlexTest with the flagged DLL (`out\x64\DebugHub`, MD5 `adfb5d4f…8c38`) and attaches and
detaches the real adapter 10 times while messages flow.

1. Cycle 1 passes: hello, pumps, `DbgWatch 1`, decoded traffic, `DbgWatch 0`, `DbgBye` → `bye`.
2. Cycle 2 dials 33 ms after cycle 1's `bye`. Its hello, pumps and `DbgWatch 1` are answered.
3. About 2 s later the adapter's connection drops: "Conection dropped out" in the adapter
   process, with no traffic since `watching 1`.
4. The node takes the drop as a detach (`Detached` → `StopWatch`) and stops watching. The client
   reconnects some seconds later, but the node no longer watches, so the session shows no
   traffic.

With a 500 ms pause between cycles all 10 cycles pass, and all messages reach the node. The node
itself is never disturbed: only the debug link is.

## Cause (P2PeerDebug.cpp)

- `OnBye` sets `m_nCloseCon = m_nAdapterCon` and arms a 200 ms timer (`kKeyClose`).
- `On_PITimer(kKeyClose)` then calls `ConSignal(m_nCloseCon, P2PsigCon_CLOSE)`.
- Nothing cancels that pending close when the old link goes away first. `Detached` doesn't, and
  neither does a new `On_ConLogin`.
- The new adapter's connection is therefore closed. Most likely the accepted connection has the
  same `P2PconID` as the old one (the service accepts one at a time). Please confirm this.

## Required behaviour

The spec's `DbgBye` paragraph now says the close must apply to the link that said `bye` only. An
adapter that attaches again straight after `bye`, as a debugger restart does, must keep its new
link.

For example:
- clear `m_nCloseCon` in `Detached` when that connection closes;
- clear it in `On_ConLogin` when a new adapter logs in;
- or close by something that cannot match the next connection.

## Test (MscsUnitTests, `p2p_debughub`)

Add a reattach case:
1. `DbgBye`, then reconnect and log in again within 50 ms of the `bye` reply.
2. `DbgWatch 1`, then pump messages for at least 1 s.
3. Check that they arrive as `msg` records, and that the link is still up 500 ms after the old
   close would have fired.

Run the full flagged and unflagged suites again.

## Deliverable

- The rebuilt `out\x64\DebugHub\Targetcore.dll` and its MD5.
- The two commits.
- A line added to `docs/debug-hub-v0-targetcore-note.md` in TargetcoreTools, under item 10.
