# TargetCore Tools (VS Code)

Message-level navigation for TargetCore and Msgcore C++ code. It runs beside clangd and answers
only on message IDs (`P2Pmsg_*`):

- **Go to Definition**: the ID's `#define` (or Targetcore's `P2PmsgID` variable).
- **Find All References**: the definition, map entries (handlers), send sites, `==` tests and
  other uses, plus uses of any other ID with the same wire literal.
- **Hover**: the wire literal, the comment, the payload struct or record fields (sent by the
  senders, read by the handlers), the handlers, and site counts.
- **Go to Symbol in Workspace** (Ctrl+T): messages by name or wire literal, hubs by class name.

**Debugger (D1, observe only):** attach to a running node built with Targetcore's
`P2P_DEBUG_HUB` flag. Pumps show as threads (with queue depth), and the debug console takes
`tree`, `pumps`, `queues`, `watch on` / `watch off` and `help`. While watching, routed traffic
appears with decoded fields, and each line links to the message's definition. Pause, step and
breakpoints arrive in D2.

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
