# TargetCore Tools (VS Code)

Message-level navigation for TargetCore and Msgcore C++ code. It runs beside clangd and answers
only on message IDs (`P2Pmsg_*`):

- **Go to Definition**: the ID's `#define` (or Targetcore's `P2PmsgID` variable).
- **Find All References**: the definition, map entries (handlers), send sites, `==` tests and
  other uses, plus uses of any other ID with the same wire literal.
- **Hover**: the wire literal, the comment, the payload struct or record fields (sent by the
  senders, read by the handlers), the handlers, and site counts.
- **Go to Symbol in Workspace** (Ctrl+T): messages by name or wire literal, hubs by class name.
- **Problems**: a map entry whose handler has the wrong signature (the entry macro's cast
  compiles anyway), a `P2Pmsg_` ID in a map with no definition, one name defined twice with
  different literals, two names in one project with the same literal; and, as information, an
  ID that is sent but has no handler in the indexed sources.
- **Completion** of message IDs after `P2Pmsg` or in a map entry's first argument.
- **Rename** (F2) of a message ID: its definition and every use, test/ and examples/ folders
  included. IDs with the same wire literal keep their names.
- **Code lens** above each handler: `P2Pmsg_X: 3 senders, 2 handlers`; click for the sites.
- **Live figures**: run **TargetCore: Attach Live Figures to a Node** (it uses your
  "targetcore" launch configuration). Hover then adds how often each message was seen, when
  last, its rate and the hubs that dispatched it with their queue depths; lenses add the count;
  inlay hints after a send show the hubs the message reached (`→ AlexTest.Server`).
  A node takes one adapter at a time: detach (**TargetCore: Detach Live Figures**) before
  starting the debugger on it.

**Debugger:** attach to a running node built with Targetcore's `P2P_DEBUG_HUB` flag.
- *Observe (D1).* Pumps show as threads (with queue depth), and the debug console takes `tree`,
  `pumps`, `queues`, `held`, `watch on` / `watch off` and `help`. While watching, routed traffic
  appears with decoded fields, and each line links to the message's definition.
- *Break and step (D2).* In the Breakpoints view, add a **function breakpoint** named
  `P2Pmsg_X` (or a wire literal), optionally `P2Pmsg_X@Hub.Address` to stop only on that hub's
  pumps. Conditions test fields (`corr == 7 && claim contains "gui"`, nested `hdr/ver >= 2`, and
  `src`, `dst`, `hub`, `topic`), hit counts take `N`, `== N`, `> N` or `% N`. A stop holds the
  message before its handler runs: the call stack shows the handler (from the hub's map chain),
  the hub, the route hops seen while watching and the origin; Variables shows the decoded fields.
  Step over / step into delivers the held message and stops that pump at its next one; step out
  delivers it and lets the pump run; Continue resumes every pump; Pause stops each pump at its
  next message. Disconnecting releases everything held. The node refuses holds when it has an
  RS-232 or DMX512 connection unless started with `P2P_DEBUG_HUB_HOLD=force`
  (docs/debug-hub-v1.md).
- *Change and replay (D3).* On a node started with `P2P_DEBUG_HUB_WRITE=1`: **Set Value** on a
  held message's field changes it before its handler runs (a blob takes `"text"`, sent as UTF-16,
  or hex). In the debug console, `inject <hub> <topic> "text" [from <src>]` (or `hex <bytes>`)
  posts a message; `record <file>` / `record stop` records every delivered message with its
  image; `replay <file> [fast]` posts a recording into the attached node, each message to the hub
  that handled it (docs/debug-hub-v2.md).

The extension only starts `java -jar server/targetcore-tools.jar lsp` (and `... dap` per debug
session); all logic is in the jar.

## Attaching to a node

1. Run `java -jar server\targetcore-tools.jar debug-id` once. It creates this machine's adapter
   key and prints the line for the node's allow-list.
2. Start the node with `P2P_DEBUG_HUB_PORT` (1-32767), `P2P_DEBUG_HUB_SEC` (a folder holding
   `allow.txt` with that line; the node creates `debug.key` there) and, for a remote node,
   `P2P_DEBUG_HUB_BIND=0.0.0.0`. See docs/debug-hub-v0.md in the repository.
3. Add a "TargetCore: Attach to node" configuration (Run and Debug, add configuration) with the
   node's `port`, debug hub `address` (default `<exe>.Debug`) and `nodePublicKey`
   (`debug.key.pub` from the node's folder), then start it.

## Attaching to a C++23 program

A C++23 program that serves `targetcore::attach::agent` (Calculator does) needs no setup: it
listens on `\\.\pipe\kgn-attach-<pid>` (Windows). Add "TargetCore: Attach to C++23 program
(kgn-attach pipe)" and start it; it asks which program to attach to. Use `"pipe"` instead of
`"pid"` for a program started with `KGN_ATTACH=<name>`.

Against today's agent (kgn-attach 1) this is observe only: the program's hubs are the threads,
`watch on` tails what the program publishes, and `follow <topic>` in the debug console shows
one message's hops, e.g. `follow key` after a key press in Calculator.

A program built with libtargetcore's attach-v2 branch (PLAN-CPP23.md A2) answers kgn-attach 2:
the threads show each hub's pending mail and worker, and `watch on` also shows the runtime's own
deliveries (`post`, `handle`, `send`, `refused`) with each message's type and decoded fields. Such
a program serves the agent even without calling `attach::agent::serve()` when started with
`KGN_ATTACH` set (`1` for the default endpoint, or a name or path). On Linux the agent is a
Unix-domain socket: attach with `"socket"` on the same machine, or from Windows forward it with
`ssh -L 127.0.0.1:7791:<socket path> host` and attach with `"tcp": "127.0.0.1:7791"`.
Breakpoints, edit and inject need A3.

## Build and install

```
cd ..            # repository root
gradlew.bat assemble
cd vscode
npm install
npm run package  # compile, copy the jar into server/, produce targetcore-tools-0.3.0.vsix
code --install-extension targetcore-tools-0.3.0.vsix
```

## Settings

| Setting | Default | Meaning |
| --- | --- | --- |
| `targetcoreTools.java.path` | JAVA_HOME, then PATH | Java 25+ |
| `targetcoreTools.server.jar` | bundled jar | a jar to run instead |
| `targetcoreTools.extraRoots` | `C:\_Dev\_ClaudeCode\MSCS\Targetcore` | folders indexed besides the workspace |
| `targetcoreTools.containerCheck` | empty | the `container_check` executable for hub container (`.mki`) checks; empty: the `targetcore.containerCheck` property or `TARGETCORE_CONTAINER_CHECK` |

Logs: Output panel, "TargetCore Tools".
