# TargetcoreTools

Message-level editor tooling for TargetCore and Msgcore: an LSP server and a DAP adapter.
PLAN.md is the design and the phase list. Read it before starting any work.

## Stack

- Java 22+ (the FFM API, same as the Panama bindings), Gradle.
- Eclipse LSP4J for both protocols: `org.eclipse.lsp4j` (LSP) and `org.eclipse.lsp4j.debug` (DAP).
- tree-sitter with the C++ grammar, through the jtreesitter Java binding.
- VS Code extension in `vscode/` (TypeScript, Node.js). It only launches the jar.

## Layout

```
core/    shared: indexer, index model, Msgcore decoder. All logic lives here.
lsp/     thin LSP4J front end over core (entry point `lsp`)
dap/     thin LSP4J-debug front end over core (entry point `dap`)
vscode/  extension that starts `java -jar targetcore-tools.jar lsp|dap`
```

One jar, two entry points. lsp/ and dap/ must not depend on each other.

## Ground truth for the map grammar

`C:\_Dev\_ClaudeCode\MSCS\Targetcore\P2PmsgMaps.h` defines every map macro. Read it; do not guess.
It has four map families, each with DECLARE_/BEGIN_/END_ macros:
P2PeerMsg, P2PeerSnk, P2PeerSys, P2PeerCon. BEGIN_ and END_ have `#ifdef _MSC_VER` variants.
Entry macros include ON_P2PeerMsg and its variants (_MAPCAST, _CATCH, _CATCH_CATCH, _REFLECT,
_REFLECT_CATCH, _ACK, _ACK_CATCH, _TIMER, _TIMER_CATCH, _NOTIFY, _NOTIFY_CATCH, _BCAST, _PEEK),
plus ON_P2PeerSys, ON_P2PeerSnk and the ON_P2PeerCon_* / ON_P2PeerSVR_* connection events.
The indexer must recognise the whole set, even though the corpus uses only two of them.

Facts about how the maps are written (checked on 10 Dec 2026):

- A map is `BEGIN_P2PeerMsg_MAP(Class, BaseClass)` ... `END_P2PeerMsg_MAP()` in a .cpp,
  with `DECLARE_P2PeerMsg_MAP()` in the class's header. The second BEGIN argument is the base
  class whose map is searched next: "who handles X" must follow that chain up to P2PeerHub.
- An entry is `ON_P2PeerMsg(P2Pmsg_X, Handler)`; handlers are `msgRESULT Handler(P2PeerMsg*)`.
- `ON_P2PeerMsg_CATCH(P2Pmsg_X, Handler)` matches a P2Pmsg_Exception whose WRAPPED message
  is X. Index it as a handler of X, marked as a catch.
- Message IDs are `#define P2Pmsg_X L"WireName"`. The wire identity is the string literal, not
  the macro name: duplicate detection compares literals.
- Each project has one vocabulary header (WebMsg.h, LanMsg.h, DspMsg.h), but IDs can also be
  defined elsewhere: `P2Pmsg_WebSessionData_Lan` is used in P2PeerLan\LanWebHub.cpp and is not
  in LanMsg.h. Index #defines from every header, not only the vocabulary files.
- No map entry in the corpus sits inside an `#if` block and no ID is computed.
- Targetcore's own IDs are not #defines: they are `[static] [const] P2PmsgID P2Pmsg_X = L"Wire";`
  variables (P2PeerMsg.h, P2PeerCon.h). The indexer reads both forms. P2PeerTarget.cpp's root
  tables are hand-written (no BEGIN/END), so their entries are reported as outside any map.
- Payloads come in two styles: packed structs (DspChain, e.g. DspCreditMsg) and named LanRec
  fields whose names are `#define LANF_X "name"` constants (P2PeerLan).

## Test corpus (read-only: never edit, build or commit in these folders)

| Project | Path | Maps | Entries | P2Pmsg_ IDs in vocabulary header |
| --- | --- | --- | --- | --- |
| DspChain | C:\_Dev\_ClaudeCode\MSCS\DspChain | 3 | 8 | 10 (DspMsg.h) |
| P2PeerWeb | C:\_Dev\_ClaudeCode\MSCS\P2PeerWeb | 13 | 45 (44 ON_P2PeerMsg + 1 _CATCH) | 26 (WebMsg.h) |
| P2PeerLan | C:\_Dev\_ClaudeCode\_MSCS_UseCases\P2PeerLan | 17 | 105 | 53 (LanMsg.h) |
| Total | | 33 | 158 | |

Distinct IDs used in maps: DspChain 7, P2PeerWeb 25, P2PeerLan 54.
Counts cover each project's own sources: test/, examples/ and build-output folders are excluded
(P2PeerWeb\test has 2 more maps, P2PeerLan\examples\LanJoinSample 2 more maps and 2 IDs).
P2PeerLan was corrected from 16/102 to 17/105 on 10 Dec 2026: all 13 map files are in both
P2PeerLan(2026).vcxproj and CMakeLists.txt, no map sits inside an #if, and the first count had
missed one 3-entry map (LanWebClient.cpp:173 or LanWebHub.cpp:462).
A corpus test must assert every number in this table. If a number disagrees, stop and report
which file differs. Do not change the expected value to make a test pass.

The C++23 line has its own plan (PLAN-CPP23.md) and corpus: see "C++23 line" below.

## Related code to read before Phase 2 (modify only as the Rules section allows)

- TargetCore sources: C:\_Dev\_ClaudeCode\MSCS\Targetcore (P2PeerHub.h, P2PeerMsg.h, P2PmsgMaps.h).
- The C++23 attach agent, `targetcore::attach::agent`: it already serves a hub tree and a per-hop
  route trace on `\\.\pipe\kgn-attach-<pid>` (see Calculator's src\shell\main_win.cpp). Checked
  11 Dec 2026: the debug hub reuses its record grammar (as kgn-attach version 2) but not its
  carrier (a local pipe with no auth); see docs/debug-hub-v0.md.
- The Java adapter attaches through MSCS_JavaBindings\Targetcore (Panama), installed to ~/.m2 with
  `mvn -q install -DskipTests` in MSCS_JavaBindings\Targetcore\java. Targetcore_c.h takes TCP
  ports as a signed `short`: ports above 32767 assert in Debug builds.

## C++23 line (PLAN-CPP23.md)

PLAN-CPP23.md adds the _NextStep C++23 line to this repo as a second dialect. Same core, lsp, dap
and vscode modules; no second jar. Work its phases the same way as PLAN.md's.

Source: C:\_Dev\_ClaudeCode\MSCS\_NextStep\C++23 (its own git repo; libtargetcore, libmsgkernel,
libmsgcore, tools). Read README.md and C++23_vs_Legacy.md there before N1.

How the C++23 line writes messages (checked 11 Dec 2026):

- A hub derives from `targetcore::hub` (libtargetcore/include/targetcore/rt.hpp) and overrides
  one `on_message(envelope)`. There are no message maps.
- A message body is a msgkernel image; its type is the image root's name.
- tools/web names its types as `inline constexpr std::string_view` in `namespace msg`
  (tools/web/web.hpp) and its field names in `namespace env_field`. Dispatch is
  `if (type == msg::X)` / `else if` chains, plus `!=` early returns.
- Calculator (C:\_Dev\_ClaudeCode\_MSCS_UseCases\Calculator) derives `calc::calc_hub`, whose
  `handle(const message&)` compares `m.topic` against bare string literals and sends with
  `send(dst, "topic", payload)`. One comparison, `m.topic != topic_` in leaf_hub::handle
  (src/hub/hubs.cpp), is against a member set at construction: index it as DYNAMIC, never guess.
- The wire identity is the string. 19 of tools/web's 26 names also exist in legacy P2PeerWeb's
  WebMsg.h (e.g. `msg::dispatch` = "WebDispatch" = `P2Pmsg_WebDispatch`): one index entry each.

C++23 corpus (read-only, like the legacy one). A corpus test asserts every number here; if one
disagrees, stop and report which file differs:

| Corpus | Path | Facts |
| --- | --- | --- |
| tools/web | C:\_Dev\_ClaudeCode\MSCS\_NextStep\C++23\tools\web | 35 .cpp files; 26 `msg::` constants in web.hpp; 30 comparisons against `msg::` constants (22 `==`, 8 `!=`) in 7 files (web_hubs.cpp 11, web_view.cpp 6, web_gate.cpp 5, web_sess.cpp 5, web_acme_hub.cpp 1, web_cert.cpp 1, web_status_hub.cpp 1), covering 24 distinct types; `msg::wt_datagram` is never compared (declared for future use: N2 must not warn about it as an error), nor is `msg::status_page` (`.Status` sends it to programs outside tools/web, which also send `msg::status_query`: one Information each). Recounted 20 Dec 2026, after the `.Status` hub |
| Calculator | C:\_Dev\_ClaudeCode\_MSCS_UseCases\Calculator | src/hub/hubs.cpp: 10 literal topic comparisons covering 9 topics (ann, boot, display, error, glyph, key, mem, memval, press) and 1 dynamic comparison (`topic_`); 145 hubs at run time (README) |

The attach agent (kgn-attach v1): libtargetcore/include/targetcore/attach.hpp and src/attach.cpp,
tests in libtargetcore/tests/test_attach.cpp. Today: Windows named pipe only (`serve()` answers
"unsupported" elsewhere), observe-only, and it publishes only what the program calls `publish()`
for. Calculator serves it (src/shell/main_win.cpp); webd does not. kademlia-cpp-gui and `kgn_gen`
are existing v1 clients and must keep working.

C++23 rules, in addition to the Rules below:
- Changes to libtargetcore (A2, A3) happen in the _NextStep repo, on a branch, never merged or
  pushed from here. Follow its own conventions (CMake presets; `ctest --preset ...`), and run
  both the Windows (`windows-msvc-debug`) and a Linux preset before calling a gate passed.
- A C++23 hold parks the hub (stop draining, release the strand, keep the message first in the
  mailbox). Never block a worker thread: workers are shared by many hubs.
- When a C++23 phase's gate passes, set its Status in PLAN-CPP23.md, not PLAN.md.

## Rules

- Work one phase of PLAN.md at a time. Plan first, then build. Don't start the next phase until
  the current phase's gate test passes.
- Finish every task by running the tests and showing the output. Never report a test as passing
  without running it.
- When a phase's gate passes, set its Status in PLAN.md's Milestones table to "Done (date)".
- Changes to TargetCore (Phase 2's debug hub) happen in the Targetcore repo (and its tests in
  MscsUnitTests), on a branch, never merged or pushed from here. They may be made from this
  session (relaxed 11 Dec 2026; it used to require a separate session). Follow those repos' own
  CLAUDE.md, build with VS 2026 only, and run their flagged and unflagged test suites. With the
  build flag off, release builds must be unaffected.
- Keep lsp/ and dap/ thin: if a front end needs logic, it belongs in core/.
