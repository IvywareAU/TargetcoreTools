# TargetCore Tools (VS Code)

Message-level navigation for TargetCore and Msgcore C++ code. It runs beside clangd and answers
only on message IDs (`P2Pmsg_*`):

- **Go to Definition**: the ID's `#define` (or Targetcore's `P2PmsgID` variable).
- **Find All References**: the definition, map entries (handlers), send sites, `==` tests and
  other uses, plus uses of any other ID with the same wire literal.
- **Hover**: the wire literal, the comment, the payload struct or record fields (sent by the
  senders, read by the handlers), the handlers, and site counts.
- **Go to Symbol in Workspace** (Ctrl+T): messages by name or wire literal, hubs by class name.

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

## Build and install

```
cd ..            # repository root
gradlew.bat assemble
cd vscode
npm install
npm run package  # compile, copy the jar into server/, produce targetcore-tools-0.2.0.vsix
code --install-extension targetcore-tools-0.2.0.vsix
```

## Settings

| Setting | Default | Meaning |
| --- | --- | --- |
| `targetcoreTools.java.path` | JAVA_HOME, then PATH | Java 25+ |
| `targetcoreTools.server.jar` | bundled jar | a jar to run instead |
| `targetcoreTools.extraRoots` | `C:\_Dev\_ClaudeCode\MSCS\Targetcore` | folders indexed besides the workspace |

Logs: Output panel, "TargetCore Tools".
