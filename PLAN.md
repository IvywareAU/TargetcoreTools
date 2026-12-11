# LSP and DAP plan for TargetCore and Msgcore

Exported from the Claude doc "LSP and DAP plan for TargetCore and Msgcore", 10 Dec 2026.
This file is the working copy: update the Status column in "Milestones" as phases finish.

## Goal and scope

The plan adds message-level tooling to TargetCore and Msgcore: an LSP server that understands messages, handlers and hubs, and a DAP adapter that debugs a running node one message at a time. Neither library is a language, so neither protocol applies directly. Both apply to the layer above the code: the messages, hubs and routes that clangd and a C++ debugger cannot see.

- **In scope:** Msgcore message definitions, TargetCore MAP dispatch tables, hub addresses and routes, and live nodes reached over the existing transports.
- **Out of scope:** C++ and Java language features (clangd and jdtls already cover them) and source-level stepping (cppdbg, lldb and the Java debugger cover it). The new tools run beside these, not in place of them.
- **Target:** the current production libraries, not the _NextStep C++23 rewrite. The debug channel is specified as a protocol so _NextStep can implement it later.

## What the tooling reads and inspects

| Artifact | Where it lives | LSP adds | DAP adds |
| --- | --- | --- | --- |
| Message definitions | Msgcore types and fields, C++ headers, Java Panama bindings | Hover shows the field layout; find every use of a message ID | Decoded field values for each message in flight |
| MAP dispatch entries | TargetCore handler maps in C++ | Go from a message ID to its handlers and back; warn on unhandled IDs | Break when a given entry fires |
| Hubs and routes | Hub addresses in code and configuration | Complete and validate hub addresses | Show each hop a message took as a stack |
| Pump threads and queues | Runtime only | None | Threads, queue depth, pause and single-step delivery |

Transports (TCP, named pipes, RS-232, DMX512) stay invisible to the editor. They matter only as the channel the debug adapter attaches through and as a constraint on pausing (see Risks).

## Architecture

Build one Java core and put two thin front ends on it. The index and the Msgcore decoder are needed by both tools, so they are written once.

| Component | Role | Talks to |
| --- | --- | --- |
| Editor (VS Code first, then Visual Studio 2026; Helix, Neovim, Zed) | Hosts all servers | targetcore-lsp (LSP), targetcore-dap (DAP), clangd/cppdbg |
| targetcore-lsp | Go to handler, find senders, diagnostics, completion | Shared core |
| targetcore-dap | Message breakpoints, pump threads, decoded fields | Shared core |
| Shared core (Java, LSP4J) | Message index (IDs, handlers, hubs, routes); Msgcore decoder | Source tree (indexes), running node (attaches) |
| clangd, cppdbg (existing, unchanged) | C++ code and stepping | Running node (native attach) |
| Running node | Debug hub, off by default | TCP or named-pipe transport |

- **Language:** Java with Eclipse LSP4J, which implements both LSP and DAP. TargetCore and Msgcore are reached through the existing Panama bindings, so the decoder reuses production code instead of re-implementing the wire format.
- **Packaging:** one executable jar with two entry points, `lsp` and `dap`, wrapped in a single VS Code extension and, from Phase 6, a Visual Studio extension (VSIX). Other editors launch the same jar.
- **Debug channel:** debug-hub messages on an authenticated TargetCore TCP link, so remote nodes can be debugged; the payloads use the C++23 attach agent's kgn-attach record grammar (version 2), so _NextStep already speaks most of it. Contract: [docs/debug-hub-v0.md](docs/debug-hub-v0.md), plus [docs/debug-hub-v1.md](docs/debug-hub-v1.md) for break and step (D2) and [docs/debug-hub-v2.md](docs/debug-hub-v2.md) for change and replay (D3). The Java adapter reaches the link through the Panama bindings of Targetcore.dll (MSCS_JavaBindings).

## LSP server: features by phase

The server runs as a second language server on the same C++ and Java files, beside clangd and jdtls. It answers only questions about messages, so it never competes with the native servers.

**L1: Index and navigate (read-only)**

- Build an index of message IDs, MAP entries, handlers, send sites and hub addresses with tree-sitter. MAP tables are literal BEGIN_P2PeerMsg_MAP / ON_P2PeerMsg macro calls and IDs are `#define P2Pmsg_X L"..."` lines, so no compiler front end is needed.
- `textDocument/definition` on a message ID jumps to its definition; `references` lists every handler and send site.
- `hover` shows the message's field layout and its handler count.
- `workspace/symbol` finds any message or hub by name.

**L2: Diagnostics and editing** (as built: [docs/lsp-l2-l3.md](docs/lsp-l2-l3.md))

- Warnings: a message ID with no handler, a duplicate ID, a handler signature that doesn't match the message, a hub address that doesn't resolve. (As built: "no handler" is Information, since a receiver may live outside the index; hub addresses are not checked, since the corpus builds them at run time.)
- Completion for message IDs and hub addresses.
- `rename` of a message across C++ and the Java bindings together. (Built for C++ only: the Java bindings carry topic strings, never `P2Pmsg_` constants.)
- Code lens above each handler: "3 senders, 2 routes".

**L3: Live link**

- With a node attached through the debug channel, hover adds live figures: last seen, rate, and current queue depth.
- Inlay hints show which hub a send call resolves to at run time.
- The language server attaches itself (`targetcore.live.attach`); a node takes one adapter at a time, so not while the debugger is attached.

## DAP adapter: features by phase

The adapter debugs messages, not instructions. It maps DAP's concepts onto TargetCore's runtime, so any DAP editor shows a node's message flow in its normal debug panes. A native debugger can run alongside it in a compound launch when you need to step into the C++.

| DAP concept | TargetCore meaning |
| --- | --- |
| Thread | A pump thread |
| Stack frames | The hops a message took: origin, each hub, then the handler |
| Variables | The message's fields, decoded through Msgcore |
| Function breakpoint | Break when a message ID reaches a handler or hub |
| Conditional breakpoint | The same, filtered on a field value |
| Pause and step | Hold the pumps, then deliver one message |
| Evaluate | Inject a message, or read a hub's queue |
| Output events | A live tail of routed traffic |

The node side needs a **debug hub**: an instrumented pump, compiled in by a build flag, that exposes this state as TargetCore messages. The adapter reaches it through TargetCore's own TCP or named-pipe transport, so no new wire protocol is needed.

**D1: Attach and observe.** Attach to a node, list pump threads and queues, and tail traffic in the debug console with decoded fields. Read-only, so safe on a live system.

**D2: Break and step.** Message breakpoints, pause and single-message stepping, and the hop stack and variables for the held message.

**D3: Change and replay.** Edit a held message's fields before delivery, inject messages from the console, and record a traffic trace to replay into a test node. (As built: the node serves edit and inject only when started with `P2P_DEBUG_HUB_WRITE=1`; a trace keeps each message's image, and messages over 4 KB are recorded but can't be replayed.)

## Visual Studio (Phase 6)

The corpus is Visual Studio solutions, so Visual Studio is where most of the C++ is written. Phase 6 brings both tools there without a second implementation: a VSIX starts the same jar, and lsp/, dap/ and core/ change only where Visual Studio needs something VS Code didn't.

**V1: one extension, both protocols**

- **LSP:** register `java -jar targetcore-tools.jar lsp` as a language server for C++ files, beside Visual Studio's own C++ IntelliSense (as it runs beside clangd in VS Code).
- **DAP:** register `java -jar targetcore-tools.jar dap` as a debug adapter through Visual Studio's Debug Adapter Host, with an attach configuration like the VS Code one (host, port, identity).
- **Commands:** menu entries for what VS Code reaches through its command palette: live attach and detach (`targetcore.live.attach`) and the debug-console commands.
- **Packaging:** a VSIX, built with VS 2026 only, in a new `vsix/` folder beside `vscode/`. It carries the jar; Java 22+ comes from the machine, as for VS Code.

**What Visual Studio offers (checked 11 Dec 2026, from Microsoft's docs; [I] marks an inference)**

- **Extension model: the in-process VSSDK `ILanguageClient`**, .NET Framework 4.8. It is documented for VS 2026 and is not a preview, and one VSIX can carry it and the debug engine's pkgdef. The out-of-process `LanguageServerProvider` is still a preview API and has no `workspace/configuration`.
- **The main risk:** both models' docs say LSP is not meant for languages Visual Studio already serves, naming C++, and that beside an existing language service "not all features will work properly". An `ILanguageClient` activates on a content type that "must derive from" the LSP base type; whether it activates on the existing "C/C++" content type is not documented.
- **LSP features Visual Studio's client shows:** hover, definition, references, diagnostics (pushed only), completion, rename, workspace symbols, executeCommand. **Not shown:** code lens, document links, dynamic registration; inlay hints, semantic tokens and pulled diagnostics are not documented. So Phase 4's code lenses and inlay hints have no Visual Studio equivalent in V1.
- **Workspace root:** documented only for Open Folder ("the root folder location of the folder currently being opened"); nothing for a solution. The VSIX passes the roots itself in `initializationOptions.extraRoots`, which the server already reads.
- **Debugger:** the Debug Adapter Host still ships. A pkgdef registers an engine whose adapter is `java -jar targetcore-tools.jar dap`, and a menu command starts an attach with `IVsDebugger4.LaunchDebugTargets4`, passing the attach settings as JSON.
- **Beside the native C++ debugger:** two debug sessions on one process may coexist, since our adapter talks TCP [I]; but when the native debugger breaks, every thread stops, including the node's debug hub, so our session stalls until it resumes.
- **Build:** the `Microsoft.VSSDK.BuildTools` package builds a VSIX without the extension-development workload (not installed here); to be confirmed by the spike.

**Spike result (11 Dec 2026): an LSP client does not start on C++ files.** A minimal `ILanguageClient` on the "C/C++" content type was installed in the experimental instance and DspChain's sources were opened: MEF loaded it without error, but it never activated (no log, no server process), and hover and F12 came from Visual Studio's own IntelliSense. Re-registering `.cpp` as our own content type would switch IntelliSense off, so LSP is dropped for Visual Studio. Decided with the user: the debugger first, then a native editor extension.

**Steps**

1. **Debugger (first).** Register `java -jar targetcore-tools.jar dap` as a Debug Adapter Host engine (pkgdef); a Debug menu command "Attach to TargetCore Node..." reads the same `"type": "targetcore"` attach configurations as VS Code (`.vscode/launch.json` beside the folder or solution) and starts the session with `IVsDebugger4.LaunchDebugTargets4`. Message breakpoints, the held message's fields (with Set Value), step, and the console commands (inject, record, replay) through Visual Studio's own debug windows.
2. **Native editor extension.** Visual Studio's editor APIs instead of LSP, asking the same jar over JSON-RPC (the jar's `lsp` entry point, driven by the extension as a private client), so all logic stays in core/: hover text on `P2Pmsg_` IDs (a QuickInfo source), diagnostics in the Error List, and "Find Handlers" / "Find Senders" commands. F12 already works through IntelliSense.
3. **Packaging and docs:** `vsix/` with its own README; the jar is copied in at build time.

**Gate.** In VS 2026: attach to a test node, break on a message, inspect and edit its fields, and step it through; then, on a corpus project, hover, the Error List and Find Handlers / Find Senders on message IDs give the same answers as VS Code. Confirmed by hand in Visual Studio, as Phase 2's VS Code attach was.

## Milestones

About 15 weeks of full-time work for one developer; rough estimates, to be revised after Phase 0. Usable navigation after 5 weeks, message debugging after 12.

| Phase | Weeks | Work | Gate | Status |
| --- | --- | --- | --- | --- |
| 0. Foundations | 2 | Tree-sitter index of P2PeerMsg_MAP tables and P2Pmsg_ vocabulary headers (debug-hub message set v0 moved to Phase 2) | The index finds all 158 map entries in DspChain, P2PeerWeb and P2PeerLan | Done (10 Dec 2026) |
| 1. LSP navigation (L1) | 3 | Definition, references, hover and symbol search; first VS Code extension | Used daily on TargetCore and Msgcore without wrong references | Done (11 Dec 2026) |
| 2. DAP observe (D1) | 3 | Debug-hub message set v0 (after reading the kgn-attach agent protocol); debug hub behind a build flag; attach, list pump threads and queues, tail decoded traffic | Attaches to and detaches from a running TCP node without disturbing it | Done (11 Dec 2026) |
| 3. DAP break and step (D2) | 4 | Message and conditional breakpoints, pause, single-message step, hop stack and field variables | Break on a message, inspect it and step it through on a test node | Done (11 Dec 2026) |
| 4. LSP diagnostics and live link (L2, L3) | 3 | Warnings, completion, cross-language rename, code lens; live figures in hover when a node is attached | No false warnings on either library | Done (11 Dec 2026) |
| 5. DAP change and replay (D3) | 3 | Debug-hub v2 (edit, inject, message images, behind `P2P_DEBUG_HUB_WRITE`); set a held message's fields; inject, record and replay from the debug console | Edit a held message and its handler gets the edit; inject a message; record traffic from one node and replay it into a fresh test node, which handles the same messages in the same order | Done (11 Dec 2026) |
| 6. Visual Studio (V1) | 5 | A VS 2026 extension (VSIX) over the same jar: the DAP adapter as a debug engine, then a native editor extension (hover, Error List, find handlers and senders); LSP does not start on C++ files in Visual Studio | Attach to a test node, break on a message, inspect and edit its fields, step it through; on a corpus project, hover, Error List and find handlers/senders match VS Code | Done (12 Dec 2026) |

Navigation comes first because it pays off daily and validates the index the DAP adapter also needs. D3 (edit, inject and replay) was left out of the first estimate; it became Phase 5. Visual Studio was an open question; it became Phase 6.

## Risks and open questions

**Open questions**

- Settled: each project keeps its IDs as `#define P2Pmsg_X L"..."` in one vocabulary header (WebMsg.h, LanMsg.h, DspMsg.h), and all 158 map entries across DspChain, P2PeerWeb and P2PeerLan are literal and outside `#if` blocks. Tree-sitter is enough; libclang is dropped.
- Settled (11 Dec 2026): message IDs appear only in C++. The Java bindings (hand-written FFI in AST\java and PanamaJavaExamples) carry topic strings, never `P2Pmsg_` constants, so the index covers C++ only.
- Settled (11 Dec 2026): references follow the wire literal, not only the macro name. Two macros with the same literal are one message on the wire (e.g. P2PeerLan's `P2Pmsg_WebSessionData_Lan` and P2PeerWeb's `P2Pmsg_WebSessionData`, both `L"WebSessionData"`), so each lists the other's sites, marked as the same wire.
- Settled (11 Dec 2026): Visual Studio is wanted as well as VS Code, since the corpus is built as VS 2026 solutions. It is Phase 6 (see "Visual Studio" below).

**Risks**

| Risk | Effect | Mitigation |
| --- | --- | --- |
| Pausing pumps on RS-232 or DMX512 links | Peers time out or devices misbehave | Holds only when a breakpoint or pause is set; the node refuses them while the process has an RS-232 or DMX512 connection unless `P2P_DEBUG_HUB_HOLD=force`, and `P2P_DEBUG_HUB_HOLD=off` disables them (debug-hub-v1 §2) |
| Debug hub left on in production | An open control port into a live system | Off unless the build flag is set and `P2P_DEBUG_HUB_PORT` is given; its own TargetCore identity and allow-list (the adapter authenticates like any peer); binds 127.0.0.1 unless `P2P_DEBUG_HUB_BIND` says otherwise; edit and inject (D3) only with `P2P_DEBUG_HUB_WRITE=1` |
| Instrumentation overhead | Slower pumps even when nobody is attached | Compile-time flag, so release builds pay nothing |
| The C++23 line has no MAP tables | Calculator-style hubs compare topic strings inside handle(), so a tree-sitter rule finds them only by pattern | Scope v1 to the macro-map line; for C++23, add topic constants or read the topic catalogue the design export already produces |
| Running beside clangd | Duplicate hovers or diagnostics | Answer only on message symbols; return nothing elsewhere |
