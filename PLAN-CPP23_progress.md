# PLAN-CPP23_progress.md — progress on PLAN-CPP23.md (N1, A1–A3, N2/N3, V2)

Progress on `PLAN-CPP23.md` is recorded here; the plan's Milestones table carries only each
phase's Status. Newest phase last.

## Setup (11 Dec 2026)

- **TargetcoreTools:** branch `cpp23-plan` (from `master` at `2d2dbad`). The plan itself is commit
  `703cda8`; N1, A1 and A2 are commit `1a7aa79`, A3's gate and records the commit after `3a5accb`
  (pushed to `origin/cpp23-plan`; not merged into `master`).
- **libtargetcore (A2, A3, N2's container_check):** on _NextStep `master` since 20 Dec 2026
  (`60e42ad4`), in `C:\_Dev\_ClaudeCode\MSCS\_NextStep\C++23`; not pushed. It was built in the git
  worktree `C++23-attach`, on branches from `master` at `18457cef`: A2 is commit `4432deaa`
  (`attach-v2`), A3 `4b269883` (`attach-hold`), container_check `406588ad` (`container-check`). The
  worktree and the three branches are deleted; below, their names say where the work was done.
  See "Merged into _NextStep master".
- **Linux:** the Ubuntu VirtualBox VM (`alex@192.168.1.50`, user's choice, 11 Dec 2026; settles the
  plan's open question "WSL or the VPS?"). Trees go to `~/claude-matrix/<dir>` only.
- **Windows C++ toolchain:** VS 2026 only, through `vswhere -version "[18.0,19.0)"`. Since an update at
  02:03 on 11 Dec 2026 the VS 18 instance reports `isComplete: false, isLaunchable: false`; vswhere
  then needs `-all -prerelease` to see it. Its compiler (cl 19.52) works. The TargetcoreTools
  `buildNatives` task (natives/build-natives.ps1, no `-all`) fails when forced to rerun; it is
  UP-TO-DATE otherwise. **Owed:** a VS Installer repair/resume.

## Decisions

| # | Question | Settled |
|---|---|---|
| 1 | Dialect detection | From the include graph: a file reaching `targetcore/rt.hpp` is C++23, one reaching `P2PeerHub.h` legacy, else NONE. `#include "a/b.hpp"` matches any scanned file ending in `a/b.hpp` (covers Calculator's `src/`-relative includes) |
| 2 | What the dialect gates | Only the ambiguous patterns: `.topic` literal comparisons, `send(dst, "x", …)`, and dynamic comparisons. `msg::` constants and `msg::X` uses count in every file (web.hpp, which holds the constants, includes no rt.hpp) |
| 3 | Send sites | Any `msg::` constant passed as a call argument (tools/web never calls the plan's `set_root(msg::X)`; its sends are `new_message`, `relay`, `tell_view`) |
| 4 | One symbol per wire name | Symbols are `P2Pmsg_X`, `msg::x` or a quoted literal `"x"`; all resolve through the wire name. Definition goes to the symbol's own dialect; references and hover cross both |
| 5 | A1 carrier | `AsynchronousFileChannel` on `\\.\pipe\kgn-attach-<pid>` (a synchronous handle would block writes behind the pending read); a pure translator (`KgnAttach`) maps v1 lines to the adapter's requests |
| 6 | v1 threads | Without `pumps`, a hub is a thread (id = its uid) |
| 7 | A2 negotiation | Every client is still greeted with `hello kgn-attach 1`; a client that sends `hello 2` gets v2. v1 clients need no change |
| 8 | Runtime events | `post` (runtime::deliver), `handle` (hub::drain, before on_message), `send`/`refused` (hub_graph::post), `faulted`. One relaxed load per event point when no v2 client watches; a worker only copies the frame's bytes into a bounded queue; the agent's formatter thread decodes |
| 9 | Observing a program that never calls `serve()` (webd) | `KGN_ATTACH` set (and not `0`) makes `hub_graph` serve an agent for the whole runtime. `1` = default endpoint, else a name or a path. A program calling `serve()` on that graph replaces it. Unset = nothing starts |
| 10 | Linux carrier | AF_UNIX stream socket at `$XDG_RUNTIME_DIR/<endpoint>` (else `/tmp`), or the endpoint itself when absolute; mode 0600 set before `listen()`; a stale socket (connect refused) is replaced, a live one is not |
| 11 | Reaching the VM from the Windows adapter | `ssh -L 127.0.0.1:<port>:<socket path>` and attach with `"tcp"`; no JDK on the VM, and the agent never listens on TCP itself |
| 17 | N2 container checks (user's choice, 11 Dec 2026) | A helper links libtargetcore and runs the real `container::read()`/`validate()`; no Java re-implementation of the rules. A non-container .mki is silent |

## Phases

### N1. C++23 dialect and navigation — Done (11 Dec 2026)

**Built (core/, lsp/):** `Model` (Dialect, Include, TypeConstDef, TypeUse, TypeForm), `CppFileScanner`
(includes, namespaces, `msg::` constants, comparisons either operand order, sends, topic literals,
dynamic tests, pending subjects), `Index` (dialects, TypeSite resolution, wire lookups), `MessageInfo`
(occurrence text, `definitionSites`, cross-dialect references and hover, C++23 workspace symbols),
`IndexCommand` (C++23 section), LSP definition/hover ranges by text, rename refused for C++23 symbols.

**Gate (CLAUDE.md's C++23 table; every number asserted, none changed):**

| | Expected | Indexed |
|---|---|---|
| tools/web .cpp files | 34 | 34 |
| `msg::` constants | 24 | 24 (all `web::msg` in web.hpp) |
| comparisons against them | 29 (22 `==`, 7 `!=`) | 29 (22, 7): web_hubs 11, web_view 6, web_gate 5, web_sess 5, web_acme_hub 1, web_cert 1 |
| distinct types compared | 23; `wt_datagram` never | 23; only `msg::wt_datagram` never |
| Calculator literal topic comparisons | 10 over 9 topics | 10 in src/hub/hubs.cpp over ann, boot, display, error, glyph, key, mem, memval, press |
| Calculator dynamic | 1 (`topic_`) | 1: `m.topic != topic_` in `leaf_hub::handle` |
| shared web wire names | 19 | 19 link to P2PeerWeb's WebMsg.h; the other 5 have none |

Also checked by hand and asserted: tools/web has 0 dynamic comparisons, 0 unresolved `msg::`
references, 0 literal type comparisons (web_view's `u"tree.snapshot"` is JSON, correctly not indexed).
Tests: `Cpp23DialectTest` 9, `Cpp23CorpusGateTest` 4, `LspCpp23GateTest` 7; legacy `CorpusGateTest`
and `LspCorpusGateTest` unchanged and green.

**Known:** 14 tools/web files have tree-sitter syntax errors (C++23 constructs the grammar does not
parse fully); counts are exact here, but a future file could hide a comparison in an ERROR node.

### A1. Pipe carrier — Done (11 Dec 2026)

**Built (core/debug, dap/, vscode/):** `PipeDebugLink`, the translator (`KgnAttach`), session accepts
kgn-attach 1 and 2, v1 actions (`handle` = delivery; `forward`/`up` = hops), a recent-traffic ring and
`follow <topic|seq>` in the debug console, hubs-as-threads from `tree`, attach args `pid`/`pipe`,
a VS Code process picker for `\\.\pipe\kgn-attach-*`.

**Gate (`DapPipeGateTest`, real DAP server, unmodified Calculator `build\windows-msvc-debug\calculator.exe`):**
145 hubs as threads (distinct ids); a `WM_CHAR` key press followed hop by hop, three attach/detach
cycles (keys 7, 8, 9), calculator.exe alive throughout and closed cleanly:

```
key {payload=7} from calc.keyboard.key_7 to calc.alu, 2 hop(s), handled at calc.alu
  #2      calc.keyboard.key_7  send     next calc.keyboard
  #3      calc.keyboard        forward  next calc
  #4      calc                 forward  next calc.alu
  #5      calc.alu             handle
```

`DebugSessionTest` changed on purpose: it asserted that a v1 hello is refused, which A1 reverses; it
now asserts v1 and v2 accepted, v3 and another protocol refused.

### A2. kgn-attach 2, observe — Done (11 Dec 2026)

**Built, libtargetcore (`attach-v2`):** `rt.hpp/.cpp` (tracer hook, `hubs()` snapshot, events in
`deliver` and `drain`), `graph.hpp/.cpp` (`send`/`refused` in `post`, the environment agent),
`attach.hpp/.cpp` (protocol core split from the carriers, v2, `pumps`, the formatter, `decode()` of
image fields, the AF_UNIX carrier, `from_environment`), `tests/test_attach.cpp` (+4 cases on both
platforms, +1 Linux-only), `tests/attach_serve.cpp` (a program serving the agent until stdin closes;
not a ctest test). `options`, `message_event` and `trace_event` members got default initializers
(GCC's `-Wmissing-field-initializers`; MSVC does not warn).

**Built, TargetcoreTools:** `KgnAttach` asks for v2 and falls back to v1, `KgnAttachLink` (shared
stream base), `PipeDebugLink` on it, `SocketDebugLink` (Unix socket and TCP), attach args
`socket`/`tcp`, VS Code schema and README.

**Gate:**

- **webd on Linux, no change to its code** (`DapKgnAttach2GateTest.webdOnLinuxIsTracedWithNoChangeToItsCode`,
  `TARGETCORE_A2_VM=alex@192.168.1.50`): webd from the branch's linux-gcc-debug build, started by
  `~/claude-matrix/a2-webd.sh` with `KGN_ATTACH=~/claude-matrix/a2-run/webd.sock` on 127.0.0.1:18191;
  attached from Windows over `ssh -L`. 14 hubs as threads (`Root pump 4096 [web::root_hub] queue=0`,
  `Root.Web [web::gate_hub]`, `Root.Web.Vhost [web::vhost_hub]`, …). One curl (Host `localhost`; the
  sample site answers only `alpha.example` and `localhost`) gave
  `→ Root.Web.Vhost handle WebRequest {… request/method=GET, request/path=/index.html, request/headers/host=localhost:18191 …}`,
  and `follow WebRequest` showed `alpha.Rate send → alpha.Route post → alpha.Route handle`. webd
  served after detach; the test stopped it and removed nothing it did not create.
- **kademlia-cpp-gui still attaches:** `kgn_gen --attach` (its LiveAttachClient; the Debug build of
  5 Dec 2026 — the Release build of 16 Nov predates `--attach`) read `attach_serve`'s tree and
  messages, exit 0, from the same agent the adapter used at v2 (`DapKgnAttach2GateTest.attachServe…`).
  That test also shows v2 over the Windows pipe: pumps as threads and
  `→ demo.a handle Tick {n=2, note=from attach_serve}`.
- **Unmodified Calculator** still passes the A1 gate: it refuses `hello 2`, the link stays on v1.

**Suites:**

| Suite | Result |
|---|---|
| libtargetcore `windows-msvc-debug`, final tree | 117/117 (web.tls/quic/h3/h2 skipped by design on that leg) |
| libtargetcore `linux-gcc-debug` on the VM, final tree (`~/claude-matrix/a2`) | 142/142 |
| `targetcore.attach` | 8 cases on each platform |
| TargetcoreTools `gradlew build` | 118 tests, 0 failed, 1 skipped (the webd VM gate, run separately with `TARGETCORE_A2_VM`: passed) |

**Not done in A2, owed:** the _NextStep repo's own records (PROGRESS.md, docs/decisions.md) for the
`attach-v2` changes; the other Linux presets (only `linux-gcc-debug` ran, which CLAUDE.md's
"a Linux preset" allows); `follow` reports "0 hop(s)" for a graph `send` (send is not counted as a
hop so Calculator's count stays right — cosmetic); a `this-escape` javac warning in `KgnAttachLink`.

### A3. Break, step, edit, inject — Done (11 Dec 2026)

**Split:** libtargetcore and the gate in this session; the adapter's `core/` side (KgnAttach's control
verbs, C++23 breakpoint names, wire values, `inject again`, watch level 2) in a second session
(`targetcoretools-92`), agreed by message. Both are uncommitted in this repo.

**Built, libtargetcore (`attach-hold`, off `attach-v2`):** `runtime::set_holder`/`resume`/`replace_held`/
`parked`/`holds_compiled`, a hold point in `hub::drain()` that parks the hub (it keeps its strand, its worker
goes on, the message stays first); the agent's `break`, `pause`, `resume`, `held`, `edit`, `inject image`,
`watch 2` and pushed `stop`; CMake `MSCS_ATTACH_HOLD`/`MSCS_ATTACH_WRITE` (off by default); control only for a
program started with `KGN_ATTACH` (+ `KGN_ATTACH_WRITE=1`). `targetcore.attach` 12 cases (+4). The _NextStep
records are written: PROGRESS.md "TA2–TA3", decisions A151 (A2) and A152 (A3).

**Decisions (continuing the table above):**

| # | Question | Settled |
|---|---|---|
| 12 | How a hold stops one hub on a shared worker | Parks it in `drain()`: the hub keeps its strand (so no push reschedules it), `resume()` puts it on its worker's ready queue again. Marked parked before the holder returns, so a concurrent resume always finds it |
| 13 | The topic a breakpoint matches | The image root's `topic` string when it has one (Calculator), else the root name (tools/web). The same rule now names the type in `msg` records |
| 14 | Who may control | Compiled in by build option, and then only for a program started with `KGN_ATTACH` set (edit/inject: also `KGN_ATTACH_WRITE=1`). A program's own `serve()` without the variable stays observe-only |
| 15 | Inject kinds | `image` only (a frame, as `watch 2` records it); legacy's `text`/`hex` are refused `badvalue` |
| 16 | Gate's Calculator | Calculator's committed source (c3e3fa4), `git archive`d into `build/a3-calculator/src` and built there against `attach-hold` with hold and write on. Its CMakeLists gains `src/attach.cpp` (A2's graph links the agent; the committed list predates that). Nothing written in Calculator's folder |

**Gate (`DapHoldGateTest`, real DAP server, the gate calculator with `KGN_ATTACH=1 KGN_ATTACH_WRITE=1`):**
attached at kgn-attach 2 with `tree pumps watch decode image break step edit inject`, 145 hubs as threads;
calc.alu on worker 1 with 71 other hubs.

```
breakpoint key@calc.alu -> stopped: key at calc.alu (breakpoint key@calc.alu), fields {payload=7, topic=key}
key 8 pressed while held: calc.keyboard (worker 1) ran; calc.alu pending 2; calc.alu ran nothing
setVariable payload = 9 -> 9
next -> stopped: key at calc.alu (step), payload=8; calc.alu handled key payload=9
continue -> → calc handle display {topic=display, payload=98}
```

Green 5 times (1.4 s each: the calculator is quick), including once after the final rebuild.

**Suites:**

| Suite | Result |
|---|---|
| libtargetcore `windows-msvc-debug`, hold+write on / options off | 117/117 / 117/117 |
| libtargetcore `linux-gcc-debug` on the VM (`~/claude-matrix/a3`), on / off | 142/142 / 141/142: `tools.hostd_push_smoke`, the known flake (_NextStep PROGRESS.md, H5), then 5/5 alone |
| `targetcore.attach` | 12 cases; 10x MSVC, 5x gcc |
| gate calculator's own ctest | 4/4 |
| TargetcoreTools `gradlew test` (with the other session's core/ changes) | 124 tests, 0 failed, 1 skipped (webd VM gate). Run with `--max-workers=1`: in parallel, the legacy gates and the lsp live gate both start AlexTest on 7777/7790 and collide |

**Owed:** (1, 2 and 3 done after N2/N3; 2 found a release-build break, fix uncommitted; see "Owed items after A3") `follow`/the hop stack still show only the origin for a graph `send` (A2's "0 hop(s)"; in
core/debug, the other session's files this phase); the other Linux legs and a TSan run of the hold paths;
the VS Installer repair.

### N2/N3. Diagnostics, containers, live hover — Done (11 Dec 2026)

Split with the other session (targetcoretools-92) on 11 Dec 2026: this session built N2, the other
session built N3 (live/, query/Editing, the codeLens method of the LSP server).

**N3** (the other session's): `LiveStats` counts kgn-attach `handle` deliveries per topic and per hub,
and the hub instances `tree` reports per class; `LiveLink` polls `pumps`/`tree` only when the node's
`cap` lists them (tree every 10 s on C++23), so a kgn-attach 1 node is no longer dropped by the pumps
poll; `Editing` adds hub-class lenses, C++23 send hints and per-hub delivery counts in the hover
(EditingTest's legacy hover assertion now includes ", N times" when a topic has several hubs). New:
core testFixtures `CalcShell` (the User32 helper, moved out of DapPipeGateTest), `LiveCpp23Test`,
`LspLiveCpp23GateTest`. Gate (`LspLiveCpp23GateTest`: the A3 gate calculator, live attach by pid, keys
`12+3=`), rerun by this session:

```
N3 gate: live: attached to calculator.exe, pid 19140 (\\.\pipe\kgn-attach-19140)
N3 gate: inlay hints in hubs.cpp [26: → calc.keyboard, calc, calc.alu, 68: → calc, calc.indicator, 176: → calc.indicator.digit_11, calc.indicator.digit_10, 207: → ...seg_11_a, ...seg_11_b, ...seg_11_c +13 more]
N3 gate: hub class lenses [0, 2, 29, 1, 1, 1, 12, 99 live hubs of 145 in the tree]   (sum 145)
N3 gate: detached from calculator.exe, pid 19140
```

The other session's run also printed the hover on `"key"`: seen 15, 1.5/s, dispatched 5 times each at
calc.keyboard, calc and calc.alu (C++23 counts a delivery at every router hub on the route: 3 per key).
Its full suite: `gradlew test --rerun --continue` BUILD SUCCESSFUL, 138 tests, 0 failed, 1 skipped
(DapKgnAttach2GateTest's VM leg), with both N2 tests run and passing.

**N2, message rules** (core `query/Diagnostics`; three new codes, each C++23-only):

| Code | Severity | Fires when | Silent when |
| --- | --- | --- | --- |
| `literal-constant` | Warning | a topic literal at a comparison or a `send(dst, "x", …)` spells a `msg::` constant's wire name | any other string (log text, keys, initialisers, other call arguments) |
| `uncompared` | Information | a type is sent and nothing compares against it on either line (a legacy map entry, compare or PEEK counts) | nothing sends it (`msg::wt_datagram`); a send's root has a DYNAMIC comparison (`m.topic != topic_` may receive anything) |
| `unsent` | Information | a type is compared against and nothing sends it on either line | the type has any other use: a stored constant, or a literal call argument spelling it |

The rules were first run on the corpus with two false findings, and the RULES were fixed: Calculator's
`"press"` is built by `make_frame("shell", a, "press", "")` (calc_tree.cpp:119), not by `send`; and
`"seg"` is received by `leaf_hub`, whose test is `m.topic != topic_` (topic set to `"seg"` at
calc_tree.cpp:55). Fix for the first: the scanner records every string literal passed to a call in a
C++23 file as a LITERAL USE candidate, and the Index keeps one only when its value is a known wire
name (a constant, or a literal type compared or sent elsewhere): `Index.isLiteralArg`. 4 survive on
the corpus. Legacy `unhandled` now also counts a C++23 comparison of the same wire name as a receiver.
Corpus counts are unchanged (Cpp23CorpusGateTest; `index` prints the same figures).

**N2, containers** (decision 17 below): _NextStep worktree `C++23-attach`, branch **`container-check`**
off attach-hold, commit `406588ad` (on _NextStep master since 20 Dec 2026): `tools/container_check/` (check.hpp/.cpp,
container_check.cpp, test_container_check.cpp) and 13 lines in tools/CMakeLists.txt. `container_check
<file.mki>...` prints `<file>\t<verdict>` per file: `ok <hubs> <links> <shape>`, `error <code> <detail>
<subject> <text>`, `notcontainer <why>` or `unreadable <why>`. Calculator's committed container reads
`ok 145 288 tree`; tools/corpus/vectors' message images read `notcontainer`. Core `query/ContainerCheck`
runs it and turns `error` into an Error diagnostic `container` on line 1; the LSP checks every .mki
under the roots after `initialized`, and a .mki on open, save or watched change. The helper is named
by the init option `containerCheck`, the system property `targetcore.containerCheck` or the
environment variable `TARGETCORE_CONTAINER_CHECK`; with none, the server logs one line and checks
nothing.

The ctest `tools.container_check` builds 8 containers in code through add_hub/add_link (good, a star
declared chain, a ring declared tree, an address held twice, two bindings in one slot, a pattern
address, two primaries, a config key twice), asserts validate() refuses each but `good`, and asserts
the helper's verdict names validate()'s code and detail; two more faults add_link refuses before
validate() could see them (a dangling and a duplicate link) are appended as bytes to a good image;
then it runs the program and compares every line. It writes the 12 vectors and expected.txt.

**Gate output** (`LspCpp23DiagnosticsGateTest`, real server over JSON-RPC on tools/web and Calculator,
P2PeerWeb and the vectors as extra roots; vectors and helper staged in `build/n2-container-check`):

```
gate: ...\Calculator\design\calculator.container.mki: ok	145	288	tree
gate: ...\vectors\shape_chain.container.mki:1: Error [container] container::validate() refuses this container: shape_mismatch (detail 0): the links do not form the declared shape
gate: ...\vectors\address_taken.container.mki:1: Error [container] ... address_taken (detail 2) at hub 2 "calc.key": ...
gate: ...\vectors\dangling_link.container.mki:1: Error [container] ... dangling_link (detail 4) at link 4 1->99: ...
gate: ...\vectors\duplicate_link.container.mki:1: Error [container] ... duplicate_link (detail 4) at link 4 1->2: ...
gate: ...\vectors\binding_exists.container.mki:1: Error [container] ... binding_exists (detail 0) at hub 0 "calc": ...
gate: ...\vectors\config_key_twice.container.mki:1: Error [container] ... bad_manifest (detail 0): ...
gate: ...\vectors\two_primaries.container.mki:1: Error [container] ... bad_manifest (detail 1): ...
gate: ...\vectors\shape_tree.container.mki:1: Error [container] ... shape_mismatch (detail 3): ...
gate: ...\vectors\bad_address.container.mki:1: Error [container] ... not_routable (detail 1): ...
gate: C++23 type sites: 50 sends, 40 comparisons, 4 literal call arguments spelling a known type; 0 diagnostics over 172 files
```

No diagnostic on tools/web, Calculator (sources and container) or P2PeerWeb; good, plain and junk get
none. `diagnose` on tools/web, Calculator, both, and both plus P2PeerWeb: 0 each.

**Suites:** _NextStep `windows-msvc-debug` 118/118 (117 + tools.container_check; web.tls/quic/h3/h2
skipped by design); VM `linux-gcc-debug` 143/143 (`~/claude-matrix/n2-gcc.sh`, log `n2-gcc.log`).
TargetcoreTools: core 99/99 (`Cpp23DiagnosticsTest` 8 new); lsp, dap, app 40 tests, 0 failed,
1 skipped (DapKgnAttach2GateTest's VM leg); `gradlew test` BUILD SUCCESSFUL, run serially.

### Owed items after A3 (11 Dec 2026)

**1. Hops of a graph send (A2's "0 hop(s)").** Captured from the A3 calculator (kgn-attach 2, key 7):
every hub on a route reports `post` and `handle`, and a router's on_message `send`s it on (note =
next hop): `calc.keyboard post/handle/send→calc`, `calc post/handle/send→calc.alu`,
`calc.alu post/handle`. The key hub posts straight to its parent, so there is no source `send`.
`DebugModel.Traffic` now calls a `handle` whose hub is not the frame's dst a pass-through
(`isPassThrough`), not a delivery, and a `send` by any hub but the source a hop. The hub column is the
hub's canonical address and a frame's dst is always exact (`is_routable()` refuses patterns), so they
compare as text. `follow` anchors on the source's own send and walks back past router sends. Results:
`follow key` = "2 hop(s), handled at calc.alu" (as kgn-attach 1's `forward`s gave in A1); the A3 hop
stack shows `routed by calc to calc.alu`, `routed by calc.keyboard to calc`, origin; N3's hover counts
one delivery per key at calc.alu (was 3: every router), and the send hints name the destination
(`26: → calc.alu`). Record/replay and `inject again` take deliveries only, so they no longer pick a
router's copy. Tests: KgnAttachTest `aKgnAttach2GraphSendIsFollowedThroughEveryRouter` (the captured
records); one synthetic record in `msgLinesBecome…` now has hub = dst (its `isDelivery` check was
incidental); LspLiveCpp23GateTest (the other session's) asserts "Seen 5" at calc.alu and no router.

**3. javac `this-escape` in KgnAttachLink.** Not a real escape: KgnAttach's constructor only stores the
callbacks, and they run from send()/feed() after the subclass has opened its stream. Suppressed on
that constructor, with the reason. All modules compile without it; the two `[restricted]` FFM
warnings left are CalcShell's (test fixture; native access is enabled for tests).

**2. The other Linux presets, and TSan on the hold paths.** VM, `~/claude-matrix/a4` (_NextStep
`container-check` 406588ad), script `owed2.sh`: each preset with `-DMSCS_ATTACH_HOLD=ON
-DMSCS_ATTACH_WRITE=ON`, -j 2, logs `owed2-<preset>.log`.
- linux-gcc-asan 143/143; linux-clang-debug 143/143.
- linux-gcc-tsan 139/143, no ThreadSanitizer report; `targetcore.attach` passed, then 20/20 more
  times alone. The four failures are outside attach: `web.e2e` (Timeout) and `web.h3_gate` q5b,
  the known TSan-load flakes (_NextStep DhtPlan_progress.md, dht2/Z3); `fuzz.chunk` hit my
  `--timeout 600` with other sessions loading the VM (load 7.6 on 4 cores); `web.acme_hub`
  `a_site_removed_while_its_order_is_in_flight…` line 1113, `withdrawals() >= 1` read right after
  the map's `live()` reached 0 (a test-order race in tools/web, kin to the one PROGRESS.md fixed;
  not ours to fix from here). Not rerun alone: the TSan build was removed after its log.
  `fuzz.chunk` rerun alone on 12 Dec 2026 (`a4/fuzzchunk.sh`: same preset and flags, only the
  `mscs_fuzz` target, `build/tsan-fuzz`, `--timeout 3600`; log `a4/fuzzchunk.log`): **Passed in
  648.7 s**, no ThreadSanitizer report, with another session's TSan suite loading the VM (load
  about 7.5 on 4 cores). So the earlier failure was the 600 s limit, not a fault in the test.
- linux-gcc-release **did not build**: GCC 15 `-Werror=null-dereference` at -O2 in
  `agent::impl::reap()` (attach.cpp:1532, `gone.assign(it, clients.end())` of
  `shared_ptr<client>`), a false positive inside shared_ptr's operator=. It fails with the flags
  OFF too; master 18457cef compiles the same file clean, so A2 (4432deaa) brought it in and no
  release leg had run since. Fix (commit `0a3171ce`): move the
  finished clients out one by one (`push_back(std::move(*it)); it = clients.erase(it)`).
  With it: attach.cpp.o builds ON and OFF; the release leg (ON) 143/143 (`owed2-rel2.log`);
  Windows `windows-msvc-debug` and `windows-msvc-debug-hold` 118/118 each.

TargetcoreTools `gradlew test --continue --rerun-tasks` (serial): 139 tests, 0 failed, 1 skipped
(DapKgnAttach2GateTest's VM leg); DapHoldGateTest, DapPipeGateTest, LspLiveCpp23GateTest pass.

### V2. Visual Studio for C++23 — Done (12 Dec 2026)

Split with the other session by the user (11 Dec 2026): this session the attach part, the editor
part after Phase 6 step 2 (the native editor extension) exists.

**Attach part** (on Phase 6 step 1, 9d9bb41). The command refused a folder with no
`.vscode\launch.json` (Calculator is read-only and has none) and VS Code's
`${command:targetcoreTools.pickKgnAttachProcess}`. Now `KgnAttachProcesses.cs` lists
`\\.\pipe\kgn-attach-*` (FindFirstFile: .NET Framework refuses device paths) as the VS Code picker
does: `kgn-attach-<pid>` as "image (pid N)", any other `kgn-attach-x` as a pipe. A `KGN_ATTACH`
name without the prefix (`tc-gate`) is not listed and still needs a `"pipe"` configuration.
`AttachCommand` offers the launch.json configurations, then those programs, in one list; a program
becomes `pid` (or `pipe`) with the open folder as `sourceRoots`; a configuration whose `pid` is the
picker variable gets the program list. No change to the jar.
Checked: the VSIX builds with VS 2026 MSBuild, no warnings (a scratch copy of HEAD's vsix plus
these files, since the other session's step 2 files were mid-edit); the listing, from PowerShell
over the same .cs, found a `kgn-attach-<pid>` pipe as "pwsh.exe (pid 4700)", `kgn-attach-v2probe`
as a pipe and left out `tc-v2probe`; the gate calculator started with `KGN_ATTACH=1` was listed as
"calculator.exe (pid 11864)".

**Attach part, gate in VS 2026 (11 Dec 2026, run by this session over DTE at the user's request).**
A VS 2026 experimental instance (devenv /rootSuffix Exp, the working-tree VSIX) on
`build\a3-calculator\src` as an Open Folder workspace; the gate calculator started with
`KGN_ATTACH=1 KGN_ATTACH_WRITE=1` (pid 14356); DTE found by PID in the ROT; the picker answered
by UI Automation; keys posted as WM_CHAR. Scripts: scratchpad `v2gate\*.ps1`. Results:
- Debug > Attach to TargetCore Node...: the picker listed "Calculator (A3 gate build, pipe tc-gate)"
  (the folder's launch.json) and "calculator.exe (pid 14356)"; choosing the latter attached.
  The message debugger's program has 145 threads (the hubs).
- Function breakpoint `key@calc.alu`, key 7: stopped on "calc.alu pump 32"; Call Stack
  `alu_hub::handle [m.topic == "key"]`, `key held at calc.alu (handle, pump 32)`,
  `calc.keyboard.key_7 (origin)`; Locals `topic = key`, `payload = 7`, Message group.
  `watch on` through Debugger.ExecuteStatement (the Immediate window's path) at the stop; it is
  refused while running, so the first stop has no route frames.
- Locals edit `payload` 7 -> 9; key 8 queued behind it (still held); F10 ran the 9 and stopped at
  the 8 with the full hop stack (`routed by calc to calc.alu`, `routed by calc.keyboard to calc`,
  `calc.keyboard.key_8 (origin)`); F5 ran on, and a stop on `display@calc.indicator` after `+`
  showed `payload = 98`: the edit was delivered.
- Native debugger on the same process (Debug > Attach to Process, automatic engine: 17 OS
  threads beside the 145 hub threads). With VS's default **Debugging > General > "Break all
  processes when one process breaks" on, a message stop also stops the native process**
  (calculator "Not Responding"; a native breakpoint in `key_hub::handle`, hubs.cpp:26, hit only
  after Continue). With it off before attaching, the program keeps running during a hold, and the
  native breakpoint hit on thread 17748 for key 8 (`symbol_="8"`, `m.dst = calc.keyboard.key_8`)
  while the message debugger still held key 7 at calc.alu. VS does not switch to that thread by
  itself (the UI thread stays current). The setting was put back on afterwards.
So the attach part's gate passes, given that option off; the side-by-side claim in PLAN-CPP23.md
(V2 specifics) holds only with it, which vsix/README.md's step 6 should say.

**Editor part** (on Phase 6 step 2, 1168e00). The jar already answered C++23 symbols: the client sends
any position, `targetcore/sites` counts topic tests (`==`/`!=`) as handlers, and diagnostics are
published workspace-wide. What V2 changed:
- **Root.** `LanguageService.RootOf` took the nearest .sln/.slnx/.git, so a CMake folder copy with
  none (build\a3-calculator\src) would index the whole TargetcoreTools repo. Now `ProjectRoot.Of`
  (a VS-free file): the first .sln/.slnx/.git going up bounds the search, and the OUTERMOST
  CMakePresets.json folder within it wins (a vendored sub-project with presets does not narrow it,
  as the other session pointed out). Checked from PowerShell on real paths: Calculator, the copy,
  tools/web (-> _NextStep\C++23), P2PeerWeb, DspChain, P2PeerLan each root where expected.
- **Two bugs in step 2's client, found in the VS run.** (1) `Changed`/`Closed` notified the current
  server whatever the file's root: after web_view.cpp moved the server to _NextStep\C++23, edits to
  hubs.cpp went there. (2) When a request (hover, Find) restarted the server on another root, the
  re-sent didOpens skipped the requesting file and nothing else opened it, so its later edits were
  ignored. Now an edit goes only to the server of its root (else the text is kept; an edit never
  starts a server, so typing in two projects in turn does not restart the JVM: the other session's
  preference), and a server started on a root is sent every open document of that root with its
  current text, the triggering one included.

Gate test `LspCpp23SitesGateTest` (lsp, JSON-RPC as the VSIX sends it, the real corpora), 4 tests:
- Calculator: every literal topic test in hubs.cpp found from the source (10, over the 9 topics
  of the table); Find Handlers on each topic lists exactly its test lines; the dynamic
  `m.topic != topic_` (hubs.cpp:217) is never listed; handlers and senders never share a site
  and are all among VS Code's references (by line AND column: hubs.cpp:17 holds `m.topic ==
  "boot"` and `send(.., "boot", ..)`). Hover on `"key"`: compared in alu_hub::handle (hubs.cpp:72),
  sent from key_hub::handle (26), the dynamic test listed as such; Find Senders on `"key"` = hubs.cpp:26.
- tools/web: all 24 `msg::` constants of web.hpp asked; their own comparisons sum to the 29, per
  file web_hubs 11, web_view 6, web_gate 5, web_sess 5, web_acme_hub 1, web_cert 1; 23 constants
  compared; `wt_datagram` none; `msg::dispatch` lists the legacy map entries as twins.
- Error List: hubs.cpp opened with `if (m.topic == "v2probe") return;` typed in (in memory)
  publishes `unsent: "v2probe" ...` (Information) on that line, and nothing once undone. A send
  would not do: N2 silences `uncompared` in Calculator, since leaf_hub's dynamic test may match
  any topic.

In VS 2026 (experimental instance, this session's, over DTE + UI Automation; scratchpad
`v2gate\e5..e8*.ps1`): the copy opened with Open Folder indexed whole (24 files); web_view.cpp opened
as a loose file roots at _NextStep\C++23 (239 files; no folder opened in the read-only corpus).
QuickInfo on `"key"` and on `msg::dispatch` shows the jar's text under IntelliSense's, identical to
the protocol hover. Find Handlers / Senders (counts from the extension's log, its Output pane is not
reachable over this DTE): "key" 1/1, "boot" 2/1, "press" 1/0, msg::dispatch 1/1 (no twins: P2PeerWeb
is outside that root). Error List: the probe's `unsent` row at hubs.cpp:27, gone on undo, also when
typed while the server served _NextStep and brought back by a Find in hubs.cpp (the fix above).
Notes: VS's Error List hides Messages by default (N2's Information findings are Messages; turned on
for the check, then off again). After a VSIX reinstall the experimental instance needed
`devenv /rootSuffix Exp /updateconfiguration` (else "TargetcoreToolsPackage did not load": a stale
path to the previous install folder).
Gap: a topic only built into a frame (`make_frame("shell", .., "press", ..)`, calc_tree.cpp:119)
was indexed as a literal argument (USE), not a SEND, so Find Senders on `"press"` listed nothing.
Fixed 12 Dec 2026 in the scanner: `TOPIC_SEND_CALLS` maps a callee to its topic argument
(`send` 1, `make_frame` 2, per Calculator's src/hub/message.hpp). Find Senders: "press" =
calc_tree.cpp:119, "boot" = calc_tree.cpp:108 + hubs.cpp:17. C++23 sends on the corpus go from 50
to 52 (14 literal `send` + 2 `make_frame`); comparisons and every CLAUDE.md figure are unchanged.

**A1's DapPipeGateTest timing out (found in the full run, fixed in the test harness).** `disconnect`
timed out (15 s) after a detach cycle in about half the runs (5 of 10), though nothing here touches
Java and the test had passed at 22:58. Thread dumps taken during the hang (jstack every 1.5 s,
scratchpad `a1hang\`) showed no thread in `disconnect` and one JSON-RPC listener where two should
run, and the run's stderr had `IOException: Write end dead` from `PipedInputStream.read` in lsp4j's
`StreamMessageProducer`. java.io's PipedInputStream throws that when its buffer is empty and the
thread that last wrote has ended: the adapter's last output event at a detach ("kgn-attach ...
closed") is written by the kgn-attach reader thread, which then ends; if the client read it before
the disconnect reply was written, the client's listener died and the reply was never read. A test
harness race only (the adapter runs on stdio). `DapAttachGateTest.Adapter` (shared by the DAP
attach gates) now uses java.nio `Pipe`s; DapPipeGateTest then passed 6 runs of 6. The same java.io
pipes remain in LspHarness, LspCorpusGateTest and DapProtocolTest (no failure seen there yet).

Full suite (`gradlew test --continue --rerun-tasks`, serial): 149 tests, 0 failed, 1 skipped
(DapKgnAttach2GateTest's VM leg). The VSIX builds with VS 2026 (only step 2's existing VSTHRD/VSSDK
warnings).

### Merged into _NextStep master (20 Dec 2026)

`container-check`, which held `attach-v2` and `attach-hold` too, was merged with master (one conflict,
in `hub::drain()`, with the new per-hub metrics) and master fast-forwarded to `60e42ad4`. Two changes
from `docs/attach-security.md` went in with it (_NextStep decision A153): the Windows pipe admits only
the user the program runs as, and `KGN_ATTACH`/`KGN_ATTACH_WRITE` are removed from the environment once
read, so programs started later do not inherit them.

| Suite | Result |
|---|---|
| libtargetcore, MSVC: debug with hold+write on and off, ASan with them on | 179 each, 0 failed, 4 skipped |
| libtargetcore, the VM: gcc-debug, gcc-release, clang-debug, gcc-asan, gcc-tsan, each with hold+write off and on | 212 each; two of the ten rounds had one failure, neither from this work (_NextStep PROGRESS.md "TA2-TA3") |
| `DapKgnAttach2GateTest`, Windows half, against master | passed; its worktree path is now `C++23` |

**Not run against the merged tree:** DapHoldGateTest; the A2 gate's webd leg; the v1 client (`kgn_gen`
was not built). **Owed:** Calculator's committed CMakeLists.txt does not list `src/attach.cpp`, so a
clean checkout does not link against _NextStep master; its uncommitted working copy has the line.

## How to rerun the gates

libtargetcore is `C:\_Dev\_ClaudeCode\MSCS\_NextStep\C++23`, on `master`. The A2 gate looks for `attach_serve` in
`build\windows-msvc-debug` there: build with that preset.

- N1: `.\gradlew.bat :core:test --tests "*Cpp23*"` and `:lsp:test --tests "*LspCpp23*"`;
  `java -jar app\build\libs\targetcore-tools.jar index C:\_Dev\_ClaudeCode\MSCS\_NextStep\C++23\tools\web`.
- A1: `.\gradlew.bat :dap:test --tests "*DapPipeGateTest"` (opens a calculator window for a few seconds).
- A2, Windows: build `attach_serve` in _NextStep (`build\windows-msvc-debug`), then
  `.\gradlew.bat :dap:test --tests "*DapKgnAttach2GateTest"`.
- A2, Linux: the VM must hold a linux-gcc-debug build in `~/claude-matrix/a2` and
  `~/claude-matrix/a2-webd.sh` (neither is on the VM that replaced the first one on 16 Dec 2026); then `TARGETCORE_A2_VM=alex@192.168.1.50` with the same Gradle command.
- A3: build the gate calculator (Decision 16; `build/a3-calculator/src`, windows-msvc-debug with
  `-DMSCS_CPP23_DIR=<_NextStep C++23>` and `CMAKE_CXX_FLAGS` adding `/DTARGETCORE_ATTACH_HOLD=1
  /DTARGETCORE_ATTACH_WRITE=1`), then `.\gradlew.bat :dap:test --tests "*DapHoldGateTest"`.
- N2: `.\gradlew.bat :core:test --tests com.ivyware.targetcore.tools.query.Cpp23DiagnosticsTest`; for the
  gate, build `container_check` and `test_container_check` in _NextStep
  (`build\windows-msvc-debug`), run `ctest -R tools.container_check`, copy `tools\container_check.exe`
  to `build\n2-container-check\` and `tools\container-check\*` to `build\n2-container-check\vectors\`,
  then `.\gradlew.bat :lsp:test --tests com.ivyware.targetcore.tools.lsp.LspCpp23DiagnosticsGateTest`.
- libtargetcore suites: `ctest --preset windows-msvc-debug` in _NextStep (VS 2026 environment);
  on the VM `~/claude-matrix/gate-att.sh` (the tree in `att-stage`, results in `logs-att/summary.txt`).
