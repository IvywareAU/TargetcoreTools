# Phase 4 plan: LSP diagnostics and live link (L2, L3)

Written 11 Dec 2026, before the build. Gate (PLAN.md): **no false warnings on either library**.
Here that means: the server's diagnostics over the three corpus projects, Targetcore and Msgcore
are each checked by hand, and the gate test asserts the exact reviewed list. Any warning that is
not a real defect is a gate failure, and is fixed in the rule, not by editing the expected list.

All logic goes in core (`query/Diagnostics`, `query/Completion`, `query/Rename`, `query/Lenses`,
`live/LiveStats`); lsp/ only converts to LSP types.

## L2: diagnostics

Each rule reports only what the index can prove. When it can't tell, it stays silent.

| Code | Severity | Fires when | Silent when |
| --- | --- | --- | --- |
| `unhandled` | Information | A `P2Pmsg_` ID has send sites but no map entry, no hand-written table entry and no receive-side test (`==`, `Map_MatchName`…), counting every macro with the same wire literal | It has no send sites (nothing to deliver); it is a Targetcore `P2PmsgID` variable (framework vocabulary, handled by applications); a `PEEK` wildcard may match it |
| `unresolved` | Error | A map entry names a `P2Pmsg_` identifier that has no definition in the index | The name has another prefix (Targetcore's `MSG_P2Pexp*` are `P2PmsgID` constants the index does not collect) |
| `conflict` | Error | One macro name is defined with two different values | |
| `duplicate` | Warning | Two macro names in the same project root have the same wire literal | They sit in different roots: that is a deliberate cross-project twin (`P2Pmsg_WebSessionData_Lan`), shown in hover instead |
| `signature` | Warning | The handler a map entry names is found (in the map's class, else up its base chain; the first class declaring the name hides the rest) and none of its overloads has the parameter list the entry macro casts to, or its return type is not one of the `mapRESULT` (BOOL) typedefs | The handler is not found in the index |

`unhandled` was planned as a Warning. The first run over the corpus and both libraries found
exactly three, all false: the debug hub's `DbgReply`, `DbgTraffic` and `DbgStop` are sent by the
node and handled by the Java adapter. A receiver can always live outside the indexed sources
(another process or language), so the rule can't prove a defect: it is Information, worded
"has no handler in the indexed sources; a peer outside them may handle it".

Expected signatures are taken from the `P2P_MEMFN_CAST<...>` in each entry macro of
P2PmsgMaps.h and kept in `MapMacros`; a test re-reads the header so the two can't drift.
`P2P_MEMFN_CAST` is a `static_cast`/`reinterpret_cast`, so a wrong signature compiles: that is
why this check exists.

**Hub addresses: not checked in this phase.** In the corpus, addresses are built at run time
(`m_self.c_str()`, `dest.c_str()`, `(P2PaddrSTR)LAN_ROOT`), so a static "doesn't resolve" rule
would guess. Hub-address completion is left out for the same reason. L3's live link shows the
hubs a message actually reached instead.

Diagnostics are pushed for every indexed file under the workspace folders and extra roots, and
re-pushed (only for files whose set changed) after each re-index.

## L2: editing

- **Completion** of message IDs. It answers only when the word at the cursor starts with
  `P2Pmsg` (or is empty inside a map entry's first argument), so it never competes with clangd.
  Each item shows the wire literal and the handler count.
- **Rename** of a message ID: `prepareRename` on a known ID, then one `WorkspaceEdit` over the
  definition and every use of that macro name. Wire twins are not renamed (they are separate
  names). The new name must be an identifier and must not already be a message ID. Java is not
  touched: the Java bindings carry topic strings, never `P2Pmsg_` constants (settled 11 Dec 2026),
  so "C++ and Java together" is C++ only.
- **Code lens** above each handler function a map entry resolves to: one lens per message it
  handles, `P2Pmsg_X: 3 senders, 2 handlers`, plus live figures when a node is attached.

## L3: live link

- Commands `targetcore.live.attach` (same arguments as the DAP attach: host, port, node address,
  node public key, DLL folder) and `targetcore.live.detach`. The LSP opens its own
  `DebugSession` and turns `DbgWatch` on. A node takes one adapter at a time (debug-hub v0 §1),
  so the LSP can't be attached while the debugger is.
- `LiveStats` counts traffic per wire topic: total, last seen, rate over the last 10 s, and the
  hubs it was dispatched at (`dispatch`/`inline`) with each hub's queue depth from `DbgPumps`
  (polled every 2 s while attached).
- Hover on a message ID adds a **Live** section. Inlay hints at send sites show the hubs that
  message was seen dispatched at (`→ AlexTest.Server`), only once it has been seen.
- The client is asked to refresh hovers, lenses and inlay hints when figures change (at most
  once a second).

## Tests

- Unit: each diagnostic rule on snippets (fires, and stays silent in the cases above);
  completion, rename edits, lenses; `LiveStats` over the fake debug link.
- Gate (automated): the real server over JSON-RPC on DspChain, P2PeerWeb, P2PeerLan, Targetcore
  and Msgcore; collect every published diagnostic and assert the reviewed list.
- Live gate: AlexTest on the flagged DLL; the LSP attaches, messages are sent, hover shows a
  count equal to the number sent, inlay hints name `AlexTest.Server`, then detach.

## Results (11 Dec 2026)

- Gate: `LspDiagnosticsGateTest`, the server over JSON-RPC on DspChain, P2PeerWeb and P2PeerLan
  with Targetcore and Msgcore as extra roots: 698 files, no warnings or errors; three
  Information diagnostics, the reviewed debug-hub ones above. The signature rule found 180 of
  181 handlers and all 180 match their macro's cast. The one it can't find is Targetcore's
  `P2PeerTarget::On_ConStartup` (P2PeerEvents.cpp:387): `class Targetcore_EXT P2PeerTarget` and
  a `DECLARE_P2PeerCon_MAP()` with no semicolon defeat tree-sitter there, so the rule stays silent.
- Live gate: `LspLiveGateTest` on AlexTest with the flagged DLL: attach, 5 messages, hover
  "Seen 5 … dispatched at `AlexTest.Server`, queue depth 0", an inlay hint
  `→ AlexTest.Server` on AlexTest.cpp's send of `P2Pmsg_BCast`, detach, the node keeps working.
- `targetcore-tools diagnose <folder>...` prints the same diagnostics for a hand check.
