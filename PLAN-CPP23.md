# LSP and DAP plan for _NextStep C++23

Exported from the Claude doc "LSP and DAP plan for _NextStep C++23", 11 Dec 2026.
This file is the working copy: update the Status column in "Milestones" as phases finish.
PLAN.md is the legacy (TargetCore/Msgcore) plan; this one extends the same repo.

## Goal and scope

The C++23 line gets the same two tools as the legacy line, built as a second dialect inside
TargetcoreTools rather than a separate product. Three facts make this plan different:

1. **No message maps.** Each hub overrides one `on_message(envelope)` and branches on the message
   type, so handlers are found by pattern, not by reading a table.
2. **A debug channel already exists.** `targetcore::attach::agent` (kgn-attach v1) serves the live
   hub tree and a per-hop message trace. It is observe-only and Windows-only today. The legacy
   debug hub already adopted its record grammar as kgn-attach version 2.
3. **Deployments are documents.** Hub containers (hub specs plus link specs, with a declared
   shape) are data files an editor can check; the legacy line has no equivalent.

- **In scope:** libtargetcore, the C++23 programs built on it (tools/web's `webd`, the Calculator
  use case), hub container documents, and running programs reached through kgn-attach.
- **Out of scope:** C++ language features and stepping inside a handler (clangd, gdb, lldb,
  cppdbg keep those).
- **Order:** PLAN.md Phases 0 to 5 were done by 11 Dec 2026, so this plan can start now. It reuses
  the Java core, LSP server, DAP adapter and VS Code extension. PLAN.md Phase 6 (Visual Studio)
  builds the VSIX that launches the same jar; V2 below adds what C++23 needs on top of it.

## What the tooling reads and inspects

| Artifact | How the C++23 line writes it | LSP adds | DAP adds |
| --- | --- | --- | --- |
| Message types | The root name of a msgkernel image. tools/web names its 24 types as `inline constexpr std::string_view` in `namespace msg` (web.hpp); Calculator uses bare literals such as `"key"` | Definition and references on `msg::request`; flag a bare literal that duplicates a constant | Type of each message in flight |
| Dispatch | One `on_message(envelope)` per hub, then `type == msg::X` branches (29 in tools/web: 22 `==`, 7 `!=`, in 6 files, covering 23 of its 24 types) or `m.topic == "x"` in a `handle()` | Which hubs handle a type; code lens per branch | Break when a hub receives a type |
| Fields | Field names as constants (`namespace env_field`) or `MSGK_FIELD(name, type)` structs from fields.hpp | Hover lists a type's known fields | Decoded fields of the held message |
| Hub containers | hub_spec and link_spec records with a declared shape (chain, tree, graph), e.g. Calculator's calculator.container.mki | Validate shape and links as you edit; go from a hub spec to its C++ class | The design to compare the live tree against |
| Running program | kgn-attach v1: `tree` returns node and link lines; `watch 1` streams one `msg` line per published event | Live figures in hover (N3) | Threads, hop trace, then pause and step |

The runtime gives the debugger one seam: each hub has a mailbox and a strand, and `hub::drain()` is
the only place a message reaches `on_message`. A breakpoint is a check there.

## Architecture

The C++23 line adds a dialect to the TargetcoreTools core, not a second toolchain. Its debugger
talks to the attach agent already in libtargetcore.

| Component | Role | Talks to |
| --- | --- | --- |
| Editor (VS Code; Helix, Neovim, Zed; Visual Studio after PLAN.md Phase 6) | Hosts all servers (Visual Studio: the debug adapter, and a native editor extension in place of the LSP) | targetcore-lsp, targetcore-dap, clangd / gdb / lldb |
| targetcore-lsp | Legacy and C++23 dialects: navigation, diagnostics | Shared core |
| targetcore-dap | Speaks kgn-attach; hubs as threads, hop stack | Shared core |
| Shared core (Java, LSP4J) | One index keyed by wire name (legacy maps and C++23 constants); kgn-attach client | Source and design files (indexes); running program (attaches) |
| Running C++23 program | kgn-attach agent in libtargetcore | Named pipe now; Unix socket from A2 |

- The only new C++ is in libtargetcore (A2, A3), behind build options. Everything else is Java here.
- Field decoding happens in the node (the agent sends decoded fields), as the legacy debug hub does.

## LSP server: features by phase

The same `targetcore-lsp` serves both lines. A file's includes decide its dialect:
`targetcore/rt.hpp` means C++23, `P2PeerHub.h` means legacy. Both feed one index keyed by wire
name, so `WebDispatch` is one symbol whether written `P2Pmsg_WebDispatch` or `msg::dispatch`.
19 of tools/web's 24 wire names also exist in the legacy P2PeerWeb.

**N1: Index and navigate**
- C++23 dialect in the tree-sitter indexer: message constants (`inline constexpr std::string_view`
  in a `msg` namespace), dispatch comparisons (`type == msg::X`, `topic == "x"`, `!=` too), send
  sites (`set_root(msg::X)`, `send(dst, "x", ...)`).
- Definition, references, hover and workspace symbol, as on the legacy line.
- Hover shows the legacy counterpart of a wire name when one exists.

**N2: Diagnostics**
- A bare string literal that spells an existing constant.
- A type compared against that nothing sends, and a type sent that no hub compares against.
- Hub container checks while editing: declared shape against actual links, links to unknown hub
  IDs; the messages should match what `container::validate()` returns.

**N3: Live link**
- Hover over a type shows its rate and last-seen time from the `watch` stream.
- Code lens on a hub class shows how many live instances `tree` reports.

## DAP adapter: features by phase

The adapter already exists (PLAN.md D1 to D3) and speaks kgn-attach version 2: the C++23 agent's
record grammar extended by debug-hub v0 to v2 (docs/debug-hub-v0.md, v1.md, v2.md). Most of the
work is on the node side: teach libtargetcore's attach agent the same records.

| kgn-attach 2 records (debug-hub v0 to v2) | C++23 agent today (kgn-attach 1) | Work |
| --- | --- | --- |
| `hello`, `cap` | `hello` only, version 1, sent on connect | Answer version 2 with `cap` when the client asks |
| `tree` | Served | None |
| `pumps` | Not served | Each hub's pending mail and its worker |
| `watch`, `decode` | Program-published events only, payload as text | Runtime-published traces; fields decoded from the msgkernel image |
| `break`, `step` (v1) | Not served | Hold by parking a hub |
| `image`, `edit`, `inject` (v2) | Not served | Behind a write build option |

**One design difference.** A legacy hold blocks a pump thread, which belongs to one hub. C++23
workers are shared, so blocking one would stall every hub on it. A C++23 hold parks the hub:
`drain()` stops before `on_message` and releases the strand, and the message stays first in the
mailbox. DAP therefore shows hubs, not OS threads, as threads.

**A1: Pipe carrier (Java only).** `PipeDebugLink` beside `TargetcoreDebugLink`, connecting to
`\\.\pipe\kgn-attach-<pid>`. It accepts a version-1 hello and offers only what v1 serves: hubs as
threads and the program's own events in the console.

**A2: kgn-attach 2, observe (libtargetcore).** The agent answers version 2 with `cap`, serves
`pumps`, publishes handle, forward and refused events itself from `drain()` and `post()` while a
client watches, and decodes image fields. Unix-domain-socket carrier for Linux. Version-1 clients
(kademlia-cpp-gui, `kgn_gen`) keep working: they never ask for version 2.

**A3: Break, step, edit and inject (libtargetcore).** Holds by parking, then `edit` and `inject`
behind a write option. Each compiled in only by a build option, mirroring `P2P_DEBUG_HUB_HOLD`
and `P2P_DEBUG_HUB_WRITE`. Record and replay are the adapter's and are reused as they are.

## Milestones

About 12 weeks of full-time work for one developer; rough estimates. PLAN.md finished in two days
against 15 estimated weeks, so treat these as a ceiling. Navigation after 2 weeks, break and step
after 9, Visual Studio after 12.

| Phase | Weeks | Work | Gate | Status |
| --- | --- | --- | --- | --- |
| N1. C++23 dialect and navigation | 2 | msg:: constants, dispatch comparisons and send sites in the shared index; definition, references, hover | tools/web: 24 constants, 29 comparisons; Calculator: 9 literal topics and 1 dynamic comparison reported as dynamic (see CLAUDE.md) | Done (11 Dec 2026) |
| A1. Pipe carrier | 1 | PipeDebugLink beside TargetcoreDebugLink; kgn-attach 1 against an unmodified agent | Attach to Calculator as built today, see its 145 hubs, follow one key press hop by hop | Done (11 Dec 2026) |
| A2. kgn-attach 2, observe | 3 | cap, pumps, runtime-published traces, decoded image fields; Unix socket for Linux; v1 clients unchanged | Trace webd on Linux with no change to webd's code; kademlia-cpp-gui still attaches | Done (11 Dec 2026) |
| A3. Break, step, edit, inject | 3 | Holds by parking a hub in drain(); edit and inject behind a write option | Break on `key` at calc.alu, edit it, step it; hubs sharing that worker keep running | Done (11 Dec 2026) |
| N2/N3. Diagnostics, containers, live hover | 2 | Literal-vs-constant and sent-but-unhandled warnings; container shape checks; live rates | No false warnings on tools/web or Calculator; container errors match `container::validate()` | Done (11 Dec 2026) |
| V2. Visual Studio for C++23 | 1 | Needs PLAN.md Phase 6 (the VSIX), in its order: debugger first, then the native editor extension (no LSP in Visual Studio). "Attach to TargetCore Node..." gains the C++23 configurations (`pid`, `pipe`) and the list of processes serving `kgn-attach-<pid>`; the editor extension's hover, Error List and Find Handlers / Find Senders cover `msg::` constants and topic literals, for CMake folder projects (Open Folder, CMakePresets.json) | In VS 2026, on the Calculator folder (windows-msvc-debug preset): attach to a running calculator.exe, break on `key` at calc.alu, inspect, edit and step it, with VS's native debugger attached to the same process; then hover, the Error List and Find Handlers / Find Senders on topics give the same answers as VS Code. Confirmed by hand, as Phase 6's gate is | Done (12 Dec 2026) |

A1 comes before A2 on purpose: it proves the adapter against an unmodified Calculator before any
library change. A2 and A3 change libtargetcore, so they run in the _NextStep repo on a branch.
V2 is last because it needs PLAN.md Phase 6; if Phase 6 lands earlier, V2 can follow A1 and grow
with each later phase.

**Visual Studio specifics (V2).** V2 is PLAN.md Phase 6 applied to the C++23 line, in the same
two steps and with nothing that exists only for C++23:

1. **Debugger.** Phase 6's engine and its "Attach to TargetCore Node..." command, reading the same
   `"type": "targetcore"` configurations as VS Code: the C++23 ones attach by `pid` or `pipe`, and
   the command lists running processes serving `\\.\pipe\kgn-attach-<pid>` as the VS Code picker
   does. Breakpoints, the held message's fields (Set Value), step and the console commands come
   through Visual Studio's own debug windows, as for legacy.
2. **Editor.** No LSP: Phase 6's spike showed an LSP client never starts on C/C++ files in Visual
   Studio. Phase 6's native extension asks the jar, so the C++23 dialect comes with the index: hover
   (QuickInfo) on `msg::` constants and topic literals, N2's diagnostics in the Error List, and
   Find Handlers / Find Senders by wire name. F12 on a `msg::` constant already works through
   IntelliSense; on a bare topic literal (Calculator) only Find Handlers / Find Senders reach it.

VS opens Calculator and _NextStep as CMake folders, not .sln solutions, so the editor extension
must also start its private client for Open Folder workspaces, with the folder as the index
root. Message debugging and native debugging attach to the same process side by side: the
message debugger holds a hub by parking it, so a native breakpoint inside a handler still works
while the message debugger is attached. As on the legacy line, the reverse does not hold: when
the native debugger breaks, every thread stops, the attach agent's too, and the message session
stalls until it resumes. Linux gates (A2) stay outside VS.

## Risks and open questions

**Open questions**
- Settled (12 Dec 2026): every C++23 program names its message types in a `msg` namespace, as
  tools/web does (`inline constexpr std::string_view` constants), so N1 finds them exactly. Programs
  written before the convention keep working: Calculator (read-only corpus) still uses bare
  literals, so N1's pattern matching of topic literals and its DYNAMIC comparisons stay.
- Is a `.mki` container a binary image? If so, the editor checks the authoring JSON (e.g.
  calculator.kgn.json) as you type and runs `container::validate()` on save through a helper. Does
  the C API expose `validate()`, or does the helper link libtargetcore directly?
- Which programs should serve kgn-attach in production? Only Calculator turns it on today; webd
  does not, and runs as a Linux daemon.
- Settled (11 Dec 2026): Claude Code runs the Linux gates (A2) in the Ubuntu VM (VirtualBox),
  not WSL or the VPS; trees go to `~/claude-matrix/<dir>` only (PLAN-CPP23_progress.md, Setup).

**Risks**

| Risk | Effect | Mitigation |
| --- | --- | --- |
| Dispatch written another way (a `switch` on a hashed name, a lookup table, a helper function, a member such as Calculator's `topic_`) | N1 misses handlers silently | Corpus test with exact counts; report any `on_message`/`handle` body with no recognised branch, and dynamic comparisons as dynamic |
| Pausing one hub while others keep running | Deadlines and credit windows expire downstream | Offer "pause all" as well as per-hub; mark expired deadlines in the console |
| Runtime-published traces | Cost on every delivery | Publish only while a client watches: one atomic check per delivery otherwise |
| Control verbs on a live pipe | Anyone local can stall a running program | Build options off by default; local-only pipe; control needs `KGN_ATTACH` set explicitly |
| Breaking kgn-attach 1 clients | kademlia-cpp-gui and `kgn_gen` stop attaching | v2 only when the client asks; a v1 regression test in libtargetcore's test_attach |
| Two dialects drift apart | The same wire name means different things on each line | One index keyed by wire name; N2 checks the 19 shared web names agree |
