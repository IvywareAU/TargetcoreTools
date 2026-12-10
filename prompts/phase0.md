# Phase 0 prompt

Start `claude` in this folder, switch to plan mode (Shift+Tab), and paste the prompt below.
Review the plan it proposes before you accept it.

---

Read PLAN.md and CLAUDE.md, then plan Phase 0 only. Don't write code until I approve the plan.

Phase 0 has three parts:

1. Project skeleton: a Gradle multi-module build with core/, lsp/ and dap/, Java 22+, LSP4J and
   jtreesitter as dependencies. lsp/ and dap/ need only a main class that starts and exits
   cleanly for now.

2. The indexer in core/:
   - Read Targetcore\P2PmsgMaps.h first and list every map and entry macro it defines.
     Show me that list in the plan.
   - Parse C++ sources with tree-sitter and build an index of: maps (class, base class,
     family, file, line), entries (macro, message ID, handler, file, line), and message ID
     definitions (macro name, wire literal, file, line) from every header.
   - Resolve each entry's ID to its definition, and each map's base class to its map.
   - Report unresolved IDs and duplicate wire literals, but don't fail on them.

3. The gate test: index the three corpus projects listed in CLAUDE.md and assert every number
   in its corpus table (maps, entries, vocabulary IDs, distinct IDs used), including that the
   one ON_P2PeerMsg_CATCH in P2PeerWeb\WebStages.cpp is indexed as a catch handler of
   P2Pmsg_WebDispatch, and that P2Pmsg_WebSessionData_Lan resolves to a definition outside
   LanMsg.h.

Also add a small command-line entry, `index <folder>`, that prints a summary of the index.
I'll use it to sanity-check other projects by hand.

When the build is done, run the tests and the `index` command on all three corpus folders,
and show me the output.
