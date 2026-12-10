# TargetCore Tools (VS Code)

Message-level navigation for TargetCore and Msgcore C++ code. It runs beside clangd and answers
only on message IDs (`P2Pmsg_*`):

- **Go to Definition**: the ID's `#define` (or Targetcore's `P2PmsgID` variable).
- **Find All References**: the definition, map entries (handlers), send sites, `==` tests and
  other uses, plus uses of any other ID with the same wire literal.
- **Hover**: the wire literal, the comment, the payload struct or record fields (sent by the
  senders, read by the handlers), the handlers, and site counts.
- **Go to Symbol in Workspace** (Ctrl+T): messages by name or wire literal, hubs by class name.

The extension only starts `java -jar server/targetcore-tools.jar lsp`; all logic is in the jar.

## Build and install

```
cd ..            # repository root
gradlew.bat assemble
cd vscode
npm install
npm run package  # compile, copy the jar into server/, produce targetcore-tools-0.1.0.vsix
code --install-extension targetcore-tools-0.1.0.vsix
```

## Settings

| Setting | Default | Meaning |
| --- | --- | --- |
| `targetcoreTools.java.path` | JAVA_HOME, then PATH | Java 25+ |
| `targetcoreTools.server.jar` | bundled jar | a jar to run instead |
| `targetcoreTools.extraRoots` | `C:\_Dev\_ClaudeCode\MSCS\Targetcore` | folders indexed besides the workspace |

Logs: Output panel, "TargetCore Tools".
