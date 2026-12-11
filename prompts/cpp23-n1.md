# C++23 phase N1 prompt

Start `claude` in this folder, switch to plan mode (Shift+Tab), and paste the prompt below.
Review the plan it proposes before you accept it.

---

Read PLAN-CPP23.md and the "C++23 line" section of CLAUDE.md, then plan phase N1 only. Don't write
code until I approve the plan.

N1 adds a C++23 dialect to the existing indexer in core/:

1. Dialect detection per file: a file that includes `targetcore/rt.hpp` (directly or through a
   project header) is C++23; one that includes `P2PeerHub.h` is legacy. Show me in the plan how
   you detect it and what happens to a file that matches neither.
2. Index for C++23 files: message constants (`inline constexpr std::string_view` in a namespace
   named `msg`), comparisons against them (`==` and `!=`, either operand order), comparisons of a
   topic against a string literal (`m.topic == "x"`), comparisons against anything else (index as
   dynamic), and send sites (`set_root(msg::X)`, `send(dst, "x", ...)`).
3. One index keyed by wire name across both dialects, so `msg::dispatch`, the literal
   "WebDispatch" and `P2Pmsg_WebDispatch` resolve to one symbol.
4. LSP: definition, references, hover and workspace symbol work on C++23 symbols the same way they
   already do on legacy ones. Hover shows the legacy counterpart when one exists.
5. Gate tests: assert every number in CLAUDE.md's C++23 corpus table (tools/web and Calculator),
   that `m.topic != topic_` is indexed as dynamic, and that the 19 shared web wire names link to
   their P2PeerWeb definitions. The existing legacy corpus tests must still pass unchanged.

Use `.\gradlew.bat` for all builds and tests. When done, run the full test suite and
`index C:\_Dev\_ClaudeCode\MSCS\_NextStep\C++23\tools\web`, and show me the output. Then set N1's
Status in PLAN-CPP23.md.
