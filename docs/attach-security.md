# Debug access: the legacy debug hub and the C++23 attach agent

Written 12 Dec 2026 after a review of both from their sources; updated 20 Dec 2026. This compares
how each one lets a tool into a running program, lists where the C++23 attach agent is weak, and
proposes changes. The changes belong in libtargetcore (the _NextStep repo).

**Status, 20 Dec 2026.** kgn-attach 2 and the holds are on _NextStep master (60e42ad4). Two of the
proposed changes went in with them (_NextStep decision A153): the Windows pipe admits only the user
the program runs as (change 1), and `KGN_ATTACH` is not passed on to child processes (change 3).
Changes 2, 4, 5 and 6 are not built and wait for a decision.

## Summary

The legacy line's **debug hub** treats the debugger as a peer that has to prove who it is. It is
compiled out of release builds, starts only when asked, and authenticates both sides with keys.

The C++23 line's **attach agent** (kgn-attach) trusts anyone the operating system lets open its
pipe or socket. It began as a read-only feed for design tools. It then
grew break, step, edit and inject for the message debugger (PLAN-CPP23.md A2 and A3), but it did
not gain the debug hub's authentication.

It is not a back door in the strict sense: it is documented, local only, and its control verbs
are opt-in. But it still has weak spots (listed below) that should be closed before it is
used in anything beyond development.

## The legacy debug hub (Targetcore, PLAN.md Phases 2, 3 and 5)

Specified in docs/debug-hub-v0.md, v1.md and v2.md.

- **Compiled out of release builds.** The code exists only when Targetcore is built with
  `P2P_DEBUG_HUB`. A build without the flag has no debug-hub code, symbols or exports.
- **Off unless asked.** Even in a flagged build it starts only when `P2P_DEBUG_HUB_PORT` is set.
- **Needs a security folder.** `P2P_DEBUG_HUB_SEC` holds the node's key (`debug.key`, created if
  absent) and `allow.txt`. Without `allow.txt` the hub does not start and the node prints
  `P2P_DEBUG_HUB: not started: <reason>`.
- **Mutual authentication with TargetCore's own peer auth.** The adapter has its own key
  (`%LOCALAPPDATA%\targetcore-tools\debug\adapter.key`), and the node's `allow.txt` must name its
  public point. The adapter is given the node's `debug.key.pub` and checks it in turn. The link is
  encrypted and authenticated per connection. One adapter is attached at a time.
- **Its own hub.** The debug hub is a separate root hub with its own pump thread and connection. It
  never routes through or pauses application hubs itself.
- **Network.** Binds 127.0.0.1 by default; `P2P_DEBUG_HUB_BIND` allows a remote adapter, which is
  still authenticated.
- **Layered permissions.**
  - Holds (break, step): `P2P_DEBUG_HUB_HOLD`. `safe` (default) refuses a hold while the process
    has an RS-232 or DMX512 connection, `force` allows it, `off` disables holds.
  - Edit and inject: `P2P_DEBUG_HUB_WRITE=1`.

## The C++23 attach agent (libtargetcore `src/attach.cpp`)

### kgn-attach version 1

Added 2 Dec 2026 (7850a0df, "the attach agent -- a design tool reads a running program's hub
graph"), for kademlia-cpp-gui and `kgn_gen`.

- Part of libtargetcore: `src/attach.cpp` is in its CMakeLists.txt, so every build has it.
- At that time: Windows named pipe only, observe only (hub tree and route traces).
- Serves only in a program that calls `attach::agent::serve()` itself (Calculator does, in
  `src/shell/main_win.cpp`). In such a program it listens on every run, as
  `\\.\pipe\kgn-attach-<pid>`; `KGN_ATTACH=<name>` renames the pipe and `KGN_ATTACH=0` turns it off.

### kgn-attach version 2 and holds (on _NextStep master since 20 Dec 2026)

Three commits from 11 Dec 2026 (about 1,800 lines added across `attach.cpp`, `attach.hpp` and
`graph.cpp`):

- **4432deaa, kgn-attach 2:** pumps, the runtime's own decoded events, an AF_UNIX socket on POSIX,
  and `KGN_ATTACH` starting an agent in any program. With `KGN_ATTACH` set to anything but `0`,
  every `hub_graph` serves an agent for the program's whole run, even in a program that never
  calls `serve()` (webd).
- **4b269883, holds:** break, pause, step, edit and inject. Behind the build options
  `MSCS_ATTACH_HOLD` and `MSCS_ATTACH_WRITE` (both OFF by default). Even when built in, control
  needs the program started with `KGN_ATTACH` set, and write also needs `KGN_ATTACH_WRITE=1`.
- **0a3171ce:** the GCC 15 release-build fix.

And one from 20 Dec 2026, made when the work was merged:

- **60e42ad4:** the owner-only pipe, and the two variables taken out of the environment.

### `KGN_ATTACH`: who reads it, where and when

Only libtargetcore reads it, through `take_attach_env()` in `attach.cpp`: `GetEnvironmentVariableW` on
Windows (a value of 256 characters or more counts as unset), `getenv` on POSIX.
`KGN_ATTACH_WRITE` is read beside it.

| When | Where | What the value decides |
| --- | --- | --- |
| A `hub_graph` is constructed | `graph.cpp`, the constructor calls `agent::from_environment()` | Unset or `0`: nothing starts. Anything else: an agent for the whole run |
| An agent starts, from the environment or `serve()` | `attach.cpp`, `resolve_endpoint()` in `start()` | The endpoint: `0` off, unset or `1` `kgn-attach-<pid>`, else the name itself. A program's explicit option wins |
| The same `start()` | `attach.cpp`, `start()` | Control allowed: set, not `0`, and built with `MSCS_ATTACH_HOLD`. Write: also `KGN_ATTACH_WRITE=1` and `MSCS_ATTACH_WRITE` |

It is read whenever a hub graph is created or `serve()` is called, in practice at startup.
Changing it later does nothing to a running agent.
The first read remembers both variables for the process and removes them from its environment; later
reads use the remembered values, unless the program has set new ones itself. `KGN_ATTACH=0` is left
in place, because it only turns agents off. When a program calls `serve()`, the agent the
environment started for that graph is dropped first, so only one listens.

Nothing in TargetcoreTools reads it. The gate tests set it when they start the calculator
(`KGN_ATTACH=1`, `KGN_ATTACH_WRITE=1`); DebugConsole, DebugSession, SocketDebugLink and the VS
extension mention it in messages; the VS extension finds programs by their `kgn-attach-*` pipes.

### Who can connect

- **Windows:** the named pipe refuses remote clients (`PIPE_REJECT_REMOTE_CLIENTS`), and its access
  list names one user, the one the program runs as. If that list cannot be built, the agent does not
  serve. Until 20 Dec 2026 the pipe had the default security descriptor, which also gives SYSTEM and
  administrators full control and Everyone read access; whether that read access leaked anything was
  never checked.
- **POSIX:** an AF_UNIX socket at `$XDG_RUNTIME_DIR/<endpoint>` (else `/tmp/<endpoint>`),
  mode 0600: the same user and root only.
- There is no authentication of its own. Whoever the OS lets open the endpoint is trusted.

## Side by side

| | Legacy debug hub | C++23 attach agent |
| --- | --- | --- |
| In release builds | No code at all (`P2P_DEBUG_HUB`) | The agent is always compiled in; only control and write are build options |
| On by default | No: needs a port and a key folder with an allow-list | Yes, in programs that call `serve()` (observe only). Any other program: only when started with `KGN_ATTACH` |
| Who may connect | Only an adapter whose key is in `allow.txt`; mutual keys; encrypted | Any process of the user the program runs as (on POSIX, root too) |
| Remote | Possible, still authenticated | Never: local only |
| Safety switches | Holds refused on serial and DMX links unless forced; write separate | Write separate; no transport check |

## Weak spots of the attach agent

1. **Windows pipe security. Closed 20 Dec 2026** (60e42ad4): the pipe admits only the user the program
   runs as. A libtargetcore test reads the list back from three instances of the pipe.
2. **On by default in `serve()` programs.** Calculator listens on every run unless started with
   `KGN_ATTACH=0`; the user never opted in.
3. **Child processes inherit it. Closed 20 Dec 2026** (60e42ad4) for every program started after the
   first hub graph is created or `serve()` is called. One started before that still inherits the
   variables.
4. **No authentication of its own.** Only OS permissions, unlike the debug hub's keys.
5. **No guard on production builds.** Nothing stops a release build with `MSCS_ATTACH_HOLD` and
   `MSCS_ATTACH_WRITE` on. With them on, any process of that user can stall the program or inject
   messages.
6. **Observing exposes data.** `watch` decodes every message's fields. In a program that carries
   user traffic (webd), even the observe level shows that traffic to whoever can connect.

What limits it today: local only; the same user only (on POSIX, root too); control and write compiled out by
default and, when compiled in, needing `KGN_ATTACH` at startup. Whoever can connect as the same
user could also attach a native debugger to the process.

## Proposed changes (libtargetcore)

To bring the attach agent to the debug hub's level:

1. **An owner-only security descriptor** on the Windows pipe. **Done** (60e42ad4).
2. **`serve()` off unless the program is started with `KGN_ATTACH`.** Calculator and the design
   tools would set it when they want the agent.
3. **Clear `KGN_ATTACH` and `KGN_ATTACH_WRITE`** from the process environment once read, so child
   processes do not inherit them. **Done** (60e42ad4).
4. **Refuse `MSCS_ATTACH_HOLD` and `MSCS_ATTACH_WRITE` in release builds** (a CMake check).
5. **A key and allow-list before any control verb**, like the debug hub's, at least for control
   and write; observe could stay keyless for the design tools.
6. **Per-program policy for production** (the open question in PLAN-CPP23.md): desktop programs
   may observe; daemons that carry user data (webd) keep the agent off unless an operator sets
   `KGN_ATTACH`; no production build compiles control or write in.

Changes 2 and 4 are small and local to `attach.cpp`, `graph.cpp` and CMakeLists.txt. Change 5 needs
a protocol addition (kgn-attach version 3, or a login step) and a matching change in this repo's
`KgnAttachLink`, and the existing v1 clients (kademlia-cpp-gui, `kgn_gen`) must keep working.

## Open decisions

- Should the message debugger keep riding on the attach agent, or should C++23 get a debug hub
  of its own, like the legacy line?
- Which of the remaining changes (2, 4 and 5) to make. Changes 1 and 3 landed with the merge.
- The production policy per program (change 6).
