# TargetCore Tools for Visual Studio 2026 (PLAN.md Phase 6)

A VSIX over the same `targetcore-tools.jar` the VS Code extension runs. Step 1 of Phase 6, the
message debugger, is here; step 2 (the native editor extension: QuickInfo, Error List, Find
Handlers / Find Senders) is not built yet. Visual Studio gets no LSP: an LSP client never starts on
C/C++ files there (PLAN.md, "Spike result").

## Build

Visual Studio 2026 (18.x) only. Java 22+ on the machine, as for VS Code.

```
"C:\Program Files\Microsoft Visual Studio\18\Community\MSBuild\Current\Bin\MSBuild.exe" ^
    -restore -p:Configuration=Release vsix\TargetcoreTools.Vsix\TargetcoreTools.Vsix.csproj
```

The build first runs `gradlew :app:fatJar` and packs `app\build\libs\targetcore-tools.jar` into
the VSIX as `server\targetcore-tools.jar` (`-p:SkipJarBuild=true` packs the jar as it is). The
package is `vsix\TargetcoreTools.Vsix\bin\Release\net48\TargetcoreTools.Vsix.vsix`; double-click
it to install, or use `VSIXInstaller.exe /rootSuffix:Exp` for the experimental instance.

Java is found as `TARGETCORE_JAVA`, then `%JAVA_HOME%\bin\java.exe`, then `java.exe` on PATH;
`TARGETCORE_JAR` replaces the packed jar (for trying a fresh build without reinstalling).

## Attach

**Debug > Attach to TargetCore Node...** reads the `"type": "targetcore"` configurations of the
nearest `.vscode\launch.json` at or above the open solution or folder: the same file VS Code uses.
With several, it asks which. `${workspaceFolder}` is the folder holding `.vscode`; no other
variable is expanded.

C++23 programs need no `launch.json` (PLAN-CPP23.md V2): the same list also offers every running
program serving `\\.\pipe\kgn-attach-*`, as "calculator.exe (pid 19140)" for its own
`kgn-attach-<pid>` pipe or "pipe kgn-attach-x" for one started with `KGN_ATTACH=kgn-attach-x`
(a `KGN_ATTACH` name without that prefix, such as `tc-gate`, still needs a `"pipe"`
configuration). Choosing one attaches by `pid` (or `pipe`), with the open folder as the source
root, so a CMake folder opened with Open Folder (Calculator) works as it is. A configuration whose `pid` is VS Code's
`${command:targetcoreTools.pickKgnAttachProcess}` gets the same list of programs instead.

```jsonc
{
  "version": "0.2.0",
  "configurations": [
    // A legacy node built with P2P_DEBUG_HUB (see vscode\README.md, "Attaching to a node").
    {
      "type": "targetcore", "request": "attach", "name": "AlexTest",
      "port": 7790, "address": "AlexTest.Debug",
      "nodePublicKey": "${workspaceFolder}\\debug-sec\\debug.key.pub",
      "sourceRoots": ["${workspaceFolder}"]
    },
    // A C++23 program serving kgn-attach: its process id, or "pipe" for KGN_ATTACH=<name>.
    { "type": "targetcore", "request": "attach", "name": "calculator", "pid": 12345 }
  ]
}
```

## In the debugger

| VS Code | Visual Studio |
| --- | --- |
| Threads (one per pump or hub) | Threads window |
| Hop stack of the held message | Call Stack |
| Fields / Message scopes | Locals (Fields at the top level), Message as a group |
| Set Value on a field | Edit the value in Locals |
| Function breakpoint `P2Pmsg_X`, `msg::x`, `key@calc.alu` | Debug > New Breakpoint > Function Breakpoint |
| Debug console commands (`watch on`, `inject ...`, `record`, `replay`) | Immediate window |
| Watch on a field | Watch window: a field path such as `payload` or `h.ver`; its value can be edited |

A Watch or a hover only ever reads a field of the held message; console commands run only from the
console context (`repl`), because Visual Studio re-evaluates watches at every stop.

When something does nothing, turn on the Debug Adapter Host's log in the Command Window:
`DebugAdapterHost.Logging /On /OutputWindow` (an Output pane "Debug Adapter Host Log" with every
DAP message). The extension's own log is `%TEMP%\TargetcoreTools.Vsix.log`.

## Phase 6 gate, step 1 (by hand)

On a test node (AlexTest with a flagged Targetcore.dll, or the A3 calculator):

1. Debug > Attach to TargetCore Node...: the threads appear.
2. A function breakpoint on a message stops on it; the Call Stack shows the hop stack. The route
   frames come from the traffic tail, so type `watch on` in the Immediate window first.
3. Locals shows its fields; editing one changes it (the node must serve edits).
4. Step (F10) delivers it and stops at the next message on that pump/hub; Continue (F5) runs on.
5. The Immediate window runs `watch on` and `inject ...`.
6. With VS's native debugger attached to the same process too (C++23: calculator.exe), a native
   breakpoint in a handler still hits while a message is held elsewhere. Turn off Tools > Options >
   Debugging > General > "Break all processes when one process breaks" before attaching: with it
   on (the default), a message stop also stops the native process, so the program hangs and the
   native breakpoint hits only after Continue. Visual Studio does not switch to that native
   thread by itself; pick it in the Threads window or the process list.

## In the editor (Phase 6 step 2)

Visual Studio does not start a language server on C++ files, so the extension is the jar's
client itself: opening a C/C++ file starts `java -jar targetcore-tools.jar lsp` on that file's
project root (the nearest folder up with a .sln, .slnx or .git, or the outermost folder below it
with a CMakePresets.json; opening a file of another project restarts it there). Edits are sent as
you type; an edit to a file of another project than the current one is kept and sent when that
project's server starts again.

| VS Code | Visual Studio |
| --- | --- |
| Hover on a message ID | QuickInfo (hover, or Ctrl+K, Ctrl+I): a TargetCore section below IntelliSense's |
| Problems | Error List (and squiggles) |
| References, split by the code lens | Right-click > Find TargetCore Handlers / Find TargetCore Senders: the "TargetCore" Output pane, one `file(line,col)` line per site (double-click jumps; a single site opens directly) |
| Go to Definition | F12 (IntelliSense) |

Code lenses, inlay hints, rename and completion have no place in Visual Studio's editor here.

**C++23 programs** (PLAN-CPP23.md V2) work the same way: a `msg::` constant (tools/web) or a bare
topic literal such as `"key"` in `m.topic == "key"` (Calculator) has a QuickInfo; Find Handlers
lists its `==`/`!=` topic tests and Find Senders its `send(...)` calls; N2's findings go to the Error
List. Open the program's CMake folder with Open Folder: its CMakePresets.json makes it the root,
even inside another repository. The Error List hides Messages by default; turn on "Messages" to see
N2's Information findings (`unsent`, `uncompared`). A topic that a program only builds into a frame
(Calculator's `make_frame("shell", ..., "press", ...)`) is not a `send(...)`, so Find Senders lists
nothing for it; VS Code's References shows that line.

## Phase 6 gate, step 2

`LspSitesGateTest` checks the handlers/senders request over the corpus. By hand in VS 2026, on a
corpus project: hover on a `P2Pmsg_` ID, the Error List, and Find TargetCore Handlers / Senders
give the same answers as VS Code.
