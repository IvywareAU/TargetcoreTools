# Debug hub protocol, v0

Status: draft for Phase 2 (D1, observe only). This file is the contract between the node-side
debug hub (in the Targetcore repo, behind `P2P_DEBUG_HUB`) and the Java debug adapter (this
repo). A change on either side starts here.

The record grammar is the C++23 attach agent's (`kgn-attach`, v1 in
`_NextStep\C++23\libtargetcore\include\targetcore\attach.hpp`); v0 of the debug hub speaks
`kgn-attach` version 2. Only the carrier differs: v1 runs on a local named pipe, the debug hub
runs on an authenticated TargetCore TCP link, so it can serve remote adapters.

## 1. Carrier

- **The debug hub** is its own root hub inside the node process, with its own pump thread and
  its own TCP service connection. It never posts to, routes through, or pauses application
  hubs. Its address is `P2P_DEBUG_HUB_ADDR`, default `<exe name without extension>.Debug`
  (for `AlexTest.exe`: `AlexTest.Debug`).
- **The adapter** is a hub at `TargetcoreTools.Debugger`. The debug hub's service connection
  is created for that peer address (`P2PeerConWsa::ServiceFactory(L"TargetcoreTools.Debugger",
  port)`), so one adapter is attached at a time in v0. A second adapter is refused at login.
- **Authentication** is TargetCore's own: `RequireAuth` stays on. The debug hub has its own
  identity and allow-list; the adapter has its own identity, created on first use at
  `%LOCALAPPDATA%\targetcore-tools\debug\adapter.key`. Each side's allow-list names the other:
  an allow-list line is `<peer address> <128-hex public point>`, the point taken from the
  peer's `<key>.pub` file (the format `P2PeerHub::ProvisionAuth` writes). The node's
  `allow.txt` gets `TargetcoreTools.Debugger <adapter point>`; the adapter is given the node's
  `debug.key.pub` and writes its own allow-list from it. D1 declares no revocation list on
  either side (`RequireRevocation(false)`). The link is one direct hop, already encrypted and
  authenticated per link, so neither side requires per-message sealing (`RequireSeal(false)`);
  without that declaration a hub with no agreement key refuses to arm. Nothing in this protocol
  adds or weakens security.

### Activation (node side)

Compiled in only when `P2P_DEBUG_HUB` is defined. Release builds without the flag contain no
debug-hub code, symbols or exports. With the flag, it starts at library startup only when
`P2P_DEBUG_HUB_PORT` is set.

| Variable | Default | Meaning |
| --- | --- | --- |
| `P2P_DEBUG_HUB_PORT` | unset = off | TCP port of the debug hub's service connection, 1-32767 (Targetcore's C API takes a signed `short`) |
| `P2P_DEBUG_HUB_BIND` | `127.0.0.1` | bind address; `0.0.0.0` (or an interface address) for remote adapters |
| `P2P_DEBUG_HUB_ADDR` | `<exe>.Debug` | the debug hub's address |
| `P2P_DEBUG_HUB_SEC` | required when on | folder with `debug.key` (created if absent) and `allow.txt` (adapter fingerprints) |

If the port is set but the hub cannot arm (no `allow.txt`, bad key), the node writes one line to
stderr, `P2P_DEBUG_HUB: not started: <reason>`, and runs normally.

## 2. Messages

Every message carries an opaque payload: UTF-8 text, one record per line (`\n`), fields
separated by TAB. In a field, `\` `TAB` `LF` `CR` are written `\\` `\t` `\n` `\r`; any other
`\x` stands for `x`. Readers ignore fields beyond those they know (additive extension) and
ignore unknown record kinds.

| Message ID (wire literal) | Direction | Payload |
| --- | --- | --- |
| `P2Pmsg_DbgHello` (`L"DbgHello"`) | adapter → node | empty |
| `P2Pmsg_DbgTree` (`L"DbgTree"`) | adapter → node | empty |
| `P2Pmsg_DbgPumps` (`L"DbgPumps"`) | adapter → node | empty |
| `P2Pmsg_DbgWatch` (`L"DbgWatch"`) | adapter → node | `1` or `0` |
| `P2Pmsg_DbgBye` (`L"DbgBye"`) | adapter → node | empty |
| `P2Pmsg_DbgReply` (`L"DbgReply"`) | node → adapter | the reply records, first record `re <request wire literal> <part>` |
| `P2Pmsg_DbgTraffic` (`L"DbgTraffic"`) | node → adapter | `msg` and `dropped` records, pushed while watching |

Requests are answered in order. The adapter sends the next request only after the previous
reply's final part (one outstanding request).

### Replies

`re <request> <part>` opens every reply message; `<part>` counts from 1. A reply that does not
fit one message (payload limit 30000 bytes: Targetcore's wire frame is capped at
`MAX_P2Psize` = 32768, envelope included) is split at record boundaries: every part but the last
ends with a `more` record, the last with `end`. Adapters must not assume any part size.

**DbgHello**
```
re      DbgHello  1
hello   kgn-attach  2  <pid>  <exe path>  <root address>
cap     tree  pumps  watch  decode
end
```
`cap` lists what this node serves; an adapter must not send requests for capabilities that are
absent. `decode` means traffic records carry decoded fields.

**DbgTree** (the v1 `tree` reply, one record per hub in the process, root first)
```
re      DbgTree  1
node    <uid>  <address>  <name>  <class>  <hops>
link    <from address>  <to address>
end
```

**DbgPumps**
```
re      DbgPumps  1
hub     <hubId>  <address>  <queDepth>  <accepted>  <throttled>  <pumpsMax>
pump    <pumpId>  <hubId>  <hubAddress>  <name>  <func>  <depth>  <timers>  <dispatched>
end
```
`hubId` and `pumpId` are the Win32 thread IDs Targetcore already uses. `depth` is
`GetP2PmsgCount(pumpId)`, `queDepth` is `GetP2PmsgHubQueCount(hubId)`, `dispatched` is a
monotonic per-pump counter (0 when the build does not count). The debug hub's own hub and pump
are listed, with `<func>` = `P2PeerDebug`.

**DbgWatch**
```
re        DbgWatch  1
watching  1
end
```

**DbgBye**: reply `re DbgBye 1`, `bye`, `end`; then the node stops watching for this adapter
and closes the link. A link that closes without `DbgBye` has the same effect. The close must
apply to that link only: an adapter that attaches again straight after `bye` (a debugger
restart) must not lose its new link.

**Errors**: a request the node does not serve gets `re <request> 1`, `error <code> <text>`,
`end`. Codes: `unknown`, `busy`, `toolarge`, `internal`.

### Traffic

While watching, the node pushes `P2Pmsg_DbgTraffic` messages, each a batch of records (at most
30000 bytes, at most every 50 ms; the v0 node drains every 20 ms):
```
msg      <seq>  <hub>  <action>  <src>  <dst>  <topic>  <fields>  <note>
dropped  <count>
```
- `seq`: global, monotonic, starts at 1 per watch.
- `hub`: the address of the hub whose pump saw the message.
- `action`:
  - `dispatch`: dequeued and dispatched by a pump (`DispatchP2Pmsg`);
  - `inline`: dispatched inline (`TryInlineDispatchP2Pmsg`);
  - `route`: forwarded to another hub (`RouteP2PeerMsg`).
- `src`, `dst`: the message's addresses. `topic`: the wire literal (e.g. `LanHello`).
- `fields`: the payload, decoded in the node by Msgcore. Items are separated by `;` and each is
  `<path>:<type>=<value>`, where `path` is the field name (nested fields joined by `/`), `type`
  is the Msgcore type name (`int32`, `uint64`, `bstr`, `wstr`, `blob`, `bool`, `double`, …),
  and `value` is the value; `;` and `=` inside values are written `\;` and `\=`. These field
  escapes come first and the record escaping of §2 is applied on top, so a value `a;b` is
  `a\\;b` on the wire. A blob is
  `<length> bytes <first 32 bytes as hex>`. A raw (non-Msgcore) payload is
  `@raw:blob=<length> bytes <hex>`. The whole `fields` value is cut at 2048 characters, ending
  with `…`.
- `note`: the next hop for `route`, otherwise empty.
- `dropped <count>`: events lost since the last report because the ring was full. Sent in the
  next batch after a loss; never 0.

Debug-hub messages themselves are never reported.

## 3. Non-disturbance

- Every hook is `if (g_dbgWatchers.load(std::memory_order_relaxed) != 0) { … }` under
  `#ifdef P2P_DEBUG_HUB`: one relaxed load when nobody is watching.
- While watching, a hook copies the event header (addresses, topic, action, hub) and a bounded
  payload snapshot into a lock-free ring (8192 entries). A full ring increments the drop counter
  and returns. Hooks never block, never take a lock a pump can wait on, and never post.
- Decoding, formatting and sending run on the debug hub's own pump.
- D1 never pauses, holds or reorders application messages.

## 4. Versioning

`hello` carries `kgn-attach 2`. Later debug-hub versions add `cap` words (for example `break`,
`step` in D2) and requests; an adapter that sees an unknown `cap` ignores it, a node that gets
an unknown request answers `error unknown`.

## 5. Mapping to kgn-attach v1

| v1 (pipe, line commands) | v0 debug hub (TargetCore messages) |
| --- | --- |
| `hello` on connect | `DbgHello` request, reply adds `cap` |
| `tree` → `node` / `link` / `end` | `DbgTree`, same records |
| `watch 1|0` → `watching` | `DbgWatch`, same reply record |
| `msg seq hub action src dst topic payload note` | same fields; `payload` carries decoded `fields` |
| `bye` | `DbgBye` |
| — | `DbgPumps` (new) |

## 6. The v0 implementation

Targetcore branch `debug-hub-v0` (commit `ce50f05`), with tests in MscsUnitTests
(`p2p_debughub`, `p2p_debughub_refuse`, commit `b318df8`). Its delivery note,
[debug-hub-v0-targetcore-note.md](debug-hub-v0-targetcore-note.md), records how it settles what
this spec leaves open, and these choices are part of v0:

- an inline dispatch is reported once, as `inline`;
- `dispatched` is always 0;
- the definitions of root, `hops`, `link`, `class` and `name`;
- the `fields` rendering of nested items, lists, vects and `@data` / `@raw` / `@trunc`;
- messages above 4 KB are reported as `@trunc:blob=<size> bytes`, not decoded.
