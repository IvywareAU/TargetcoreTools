# Debug hub v0: Targetcore-side delivery note

From the Targetcore session, 11 Dec 2026, answering `prompts/phase2-targetcore.md`. This note does
not change `debug-hub-v0.md`. Every point below that touches the spec is for this repo to decide.

## Delivered

| What | Where |
| --- | --- |
| Targetcore branch | `debug-hub-v0`, commit `ce50f05` (committed, not merged, not pushed) |
| Test branch | MscsUnitTests `debug-hub-v0`, commit `b318df8` |
| Flagged DLLs | `C:\_Dev\_ClaudeCode\MSCS\Targetcore\out\x64\DebugHub\Targetcore.dll` and `Msgcore.dll` (also published to `C:\_Dev\_ClaudeCode\MSCS\bin\DebugHub64\`) |
| Build flag | vcxproj `DebugHub|x64` (Debug plus `P2P_DEBUG_HUB`); CMake `-DP2P_DEBUG_HUB=ON` |

**About `Msgcore.dll`:**
- A DebugHub-only post-build step copies the Debug `Msgcore.dll` into `out\x64\DebugHub`.
- It is byte-identical to `bin\Debug64\Msgcore.dll` (MD5 `c020ca84ca73dd038988238a4e78f2ec`).
- The flagged `Targetcore.dll` has MD5 `adfb5d4f0729f810e68f17667bfd8c38`. Before running the
  AlexTest gate, check the hash of the DLL the harness actually loads.

## Tests

**`p2p_debughub`** (port 7843) passed. It does everything in one process:
- **Startup.** The debug hub starts inside `StartupP2Pmsg` from `P2P_DEBUG_HUB_PORT` and `_SEC`.
- **Login.** An adapter hub, `TargetcoreTools.Debugger`, logs in with RequireAuth on both ends.
- **Requests.**
  - `DbgHello` returns `hello kgn-attach 2 <pid>` with root `DbgTest.Node`, and `cap tree pumps watch decode`.
  - `DbgTree` returns the root first at 0 hops, and the debug hub listed with class `P2PeerDebug`.
  - `DbgPumps` has a pump record for the node hub's pump, and the debug hub's pump as `P2PeerDebug`.
- **Traffic.** After `DbgWatch 1`, 10,000 Msgcore messages go through the node hub:
  - 10,000 distinct `msg` records arrived, with no drops and no duplicates.
  - Every record's `fields` read `i:int32=<k>;s:wstr=v<k>`, matching what was sent.
  - `seq` was monotonic, and the largest payload was about 16 KB.
- **Detach.**
  - `DbgWatch 0` returns `watching 0`, and an unknown request gets `error unknown`.
  - `DbgBye` returns `bye` and the node closes the link.
  - The node hub keeps working after detach.

**`p2p_debughub_refuse`** (port 7861, moved to 7865 with fix 1: 7861-7864 are
`perf_fanout_chain`'s) passed:
- An adapter key that is not on `allow.txt` is refused at the auth gate ("signature does not
  verify") and gets no answer to `DbgHello`.
- With `P2P_DEBUG_HUB_PORT` unset there is no debug hub and nothing listens.
- With no `allow.txt`, `StartupP2Pmsg` still succeeds and the node prints
  `P2P_DEBUG_HUB: not started: …\allow.txt: file not found`.

**Full suites** (CMake + ctest, Debug):
- With the flag: 120/120 passed.
- Without the flag: 118/118 passed; the two tests above exist only with the flag.
- The unflagged suite ran before the final change, which stops the empty `P2PeerDebug.cpp` from
  being compiled at all without the flag. After that change only the builds and the two
  debug-hub tests were rerun.

**The delivered pair itself:** running `p2p_debughub.exe` against exactly the
`out\x64\DebugHub` DLLs above also passed.

## Release check (prompt item 5)

- Release `dumpbin /exports Targetcore.dll` is identical to master (1134 lines).
- ReleaseLib `dumpbin /symbols Targetcore.lib` is identical to master (81,421 symbols). It contains
  no `P2PeerDebug`, `P2Pdbg` or `g_dbg` names. The existing `Dbg` substring matches (CRT debug
  names) are the same set as before.
- DebugLib has no debug-hub symbols.
- The flagged DLL exports the same 1119 names as Debug.

## Differences from the spec, with reasons

1. **Messages are capped at 30,000 bytes, not 60,000.**
   - Targetcore's wire frame is capped at `MAX_P2Psize = 32768`, and a larger send is refused
     (`kSendRefusedFrame`).
   - 30,000 still meets "at most 60000", and replies split at record boundaries as specified.
   - The spec's 60000 should probably become 30000, or "below 32768 including the envelope".
2. **An inline message is reported once, as `inline`.**
   - `TryInlineDispatchP2Pmsg` ends in `DispatchP2Pmsg`. Tapping both would report every inline
     message twice, once as `inline` and once as `dispatch`.
   - The inline path sets a thread-local flag, and the single tap in `DispatchP2Pmsg` reads it.
3. **The explorer queries are reused for their registry walk, not called.**
   - `QueryP2PmsgExp_Hub/_Pmp/_Con` run only on an explorer pump and answer by posting messages.
   - A new internal `P2PdbgSnapshot` uses their walk and lock order (hub registry, then pump
     registry) and copies the result out as values.
   - The counters come from `GetP2PmsgHubQueCount`, `GetP2PmsgHubAcceptedCount`,
     `GetP2PmsgHubHeldCount` (reported as `throttled`) and `m_nPumpsMax`.
   - Pump `depth` is the pump's own FIFO count.
4. **`dispatched` is always 0 in v0.** This was a deliberate choice: counting would add a store on
   every dispatch, beyond the single relaxed load §3 allows.
5. **Definitions the spec leaves open.**
   - `uid`, `hubId` and `pumpId` are Win32 thread IDs, so they are not stable across runs.
   - **Root** (in `hello` and first in `DbgTree`) is the shallowest in-process hub address,
     excluding the debug hub and `TargetcoreTools.Debugger`. Ties go to the lowest hub ID.
   - **`hops`** is the breadth-first distance from the root over `link`s between listed hubs. A
     hub the links do not reach gets its address depth, the count of `.` and `:`.
   - **`link`** is emitted once per pair of listed hubs joined by a connection.
   - **`class`** is the C++ type name, and the debug hub reports `P2PeerDebug`.
   - **`name`** is the address leaf.
6. **`fields` details the spec does not cover.**
   - A `\` inside a value is written `\\` as well as `\;` and `\=`, so "any other `\x` is `x`"
     round-trips. Field escaping still comes before record escaping, as §2 says.
   - Nested items are joined with `/`. A Msgcore list or vect is shown as
     `<path>:list=<n> items` or `<path>:vect=<n> items`, without its elements.
   - A value on the message's data item itself that is not a blob is shown as
     `@data:<type>=<value>`. A blob there is `@raw:blob=<n> bytes <hex>`, with hex up to 1024
     bytes before the 2048-character cut.
   - Type names are lowercase: `int8`…`uint64`, `float`, `double`, `time32`, `time64`, `bool`,
     `wchar`, `bstr`, `wstr`, `blob`, `guid`, or `unknown`.
7. **Large messages are not decoded.**
   - A hook copies at most 4 KB of a message's serialized image into its ring slot.
   - A bigger message becomes `@trunc:blob=<size> bytes`, with the topic kept and src/dst empty.
   - Typical small messages are well under 4 KB once trimmed.
8. **How a hook copies the message.**
   - It trims, prepares, copies and releases the image, exactly as the send path does. Content is
     unchanged, but the hook does touch the message object, which is a small side effect.
   - It never takes a lock, posts, or blocks. If the ring is full it counts a drop.
   - The hooks are skipped on the debug hub's own pump, and debug-hub topics are filtered inside
     the hook. Without that filter, an adapter hub in the same process would see its own
     `DbgTraffic` reported, endlessly.
   - Records whose src or dst is the debug hub are also dropped when the ring is drained.
9. **Watch and batching.**
   - The ring has 8192 slots, about 36 MB, allocated on the first `DbgWatch 1` and kept for the
     life of the process.
   - The debug hub drains the ring every 20 ms and sends a `DbgTraffic` message whenever a batch
     reaches 30,000 bytes or a tick ends.
   - `seq` restarts at 1 for each watch. `dropped` is sent only when it is non-zero.
10. **One adapter at a time.**
    - Enforced by `SetMaxAccepted(1)` on the service and a login refusal while another adapter is
      attached. No test covers the second-adapter case.
    - After `DbgBye`, the node closes the adapter's connection by its ID 200 ms after the reply.
      Closing by address would also close the listener.
    - **Fix 1 (11 Dec 2026, from the TargetcoreTools session).** If the adapter left first and
      another attached inside those 200 ms, the pending close hit the new link, because the
      accepted connection can carry the same ID. The node took that as a detach and stopped
      watching. The fix: a new login, or the old connection closing, cancels the pending close.
      `p2p_debughub` gained a reattach phase that reattaches 15 ms after `bye`; it failed before
      the fix (20 of 120 messages, then the link closed) and passes after it (120 of 120). The
      rebuilt flagged `Targetcore.dll` has MD5 `7b038396d6c3cb30efdde1fc8d3f1d57`.
11. **Activation.**
    - `StartupP2Pmsg` holds the hub-registry lock until it returns, so the debug hub starts right
      after that body.
    - It uses one of the `nMaxHubs` slots.
    - It calls `WSAStartup` and `WSACleanup` itself.
    - It is stopped first thing in `CleanupP2Pmsg`.
    - Any failure prints one stderr line and the node runs on.
12. **Bind and platform.**
    - `P2P_DEBUG_HUB_BIND`: `127.0.0.1`, `::1` or `localhost` bind to loopback; `0.0.0.0` binds to
      all interfaces; anything else is treated as a local interface address.
    - The debug hub is Windows-only in v0: CMake refuses `P2P_DEBUG_HUB` on other platforms.

## Separate change (not in this branch)

`p2peerconwsa_client_factory` and `p2peerconwsa_service_factory` take the port as `short`
(`P2PeerConWsa::ClientFactory` / `ServiceFactory` do too). They should take `unsigned short`. The
debug hub accepts only ports 1-32767, and the tests use ports below 32768.
