# Debug hub protocol, v2 (D3: change and replay)

Status: Phase 5 contract. v2 is v1 ([debug-hub-v1.md](debug-hub-v1.md)) plus what this file adds.
Everything in v0 and v1 still holds unless a section below says otherwise. `hello` still reads
`kgn-attach 2`. A node that serves v2 adds words to its `cap` record:

- `image`: `DbgWatch 2` (§3), traffic records that carry the message image. Read-only, so it is
  served whenever `watch` is.
- `edit` and `inject`: `DbgEdit` and `DbgInject` (§4, §5). They change what the node does, so
  they are served only when the node opts in (§2).

## 1. What D3 adds

- **Edit**: change the fields of a held message before its handler runs.
- **Inject**: post a message into the node, as if one of its own hubs had sent it.
- **Record and replay**: the adapter records traffic with each message's image (`DbgWatch 2`)
  and replays the file into a node with `DbgInject`. Both ends are the adapter's; the node only
  serves the image and the inject.

## 2. Activation and safety

| Variable | Default | Meaning |
| --- | --- | --- |
| `P2P_DEBUG_HUB_WRITE` | unset = off | `1`: serve `DbgEdit` and `DbgInject` and add `edit inject` to `cap`. Anything else: not served (`error unknown`) |

Writing is off by default because it is a control channel into the process: an attached adapter
could post any message to any hub. It is meant for test nodes, like holds. `edit` also needs
holds (`P2P_DEBUG_HUB_HOLD` not `off`): only a held message can be edited.

Injected messages are ordinary messages from then on: they are routed, traced (`DbgWatch`) and
can stop at breakpoints like any other.

## 3. Traffic with images

`DbgWatch 2` is `DbgWatch 1` plus one more field at the end of each `msg` record:
```
msg  <seq>  <hub>  <action>  <src>  <dst>  <topic>  <fields>  <note>  <image>
```
`image` is the message's serialized image in lower-case hex, exactly the bytes the node's
`P2Peerio` would send. It is empty when the image is larger than the 4 KB the ring keeps per
event (v0 §3); such a message is still reported, but can't be replayed. `DbgWatch 1` and
`DbgWatch 0` are unchanged, and the reply to `DbgWatch 2` is `watching 2`.

## 4. DbgEdit

| Message ID (wire literal) | Direction | Payload |
| --- | --- | --- |
| `P2Pmsg_DbgEdit` (`L"DbgEdit"`) | adapter → node | `set <hold> <path> <value>` records, applied in order |

- `hold`: a hold from `stop`/`held` (v1 §4) that is still held.
- `path`: a field path as `fields` shows it (`hdr/ver`), or `@data` for the message's own data
  cell, or `@raw` for the raw payload blob.
- `value`: text, parsed by the cell's Msgcore type:
  - integers (`int8`, `int16`, `int32`, `int64`, `uint32`, `uint64`, `time32`, `time64`): decimal,
    or `0x` hex; out of range is refused;
  - `bool`: `true`, `false`, `1`, `0`;
  - `float`, `double`: a decimal number;
  - `wstr`, `wchar`: the text itself (UTF-8 on the wire);
  - `blob`: hex bytes, any length Msgcore can store.
  - `uint8`, `uint16` and `bstr` are refused (`badvalue`): Msgcore has no writer for them. So are
    `guid`, lists, vects and items without data.

All records are applied, or none: the node applies them to a copy of the held image first. On
success the reply carries the edited message's fields:
```
re      DbgEdit  1
edited  <hold>  <fields>
end
```
Errors: `notheld` (no such hold, or it was resumed), `nofield` (no cell at that path),
`badvalue` (the text does not parse as the cell's type, or the type can't be edited), `toolarge`
(Msgcore refused the size, or the held image was over 64 KB and was not copied, v1 §4).

Edits accumulate on a hold until it is resumed; later `stop`/`held` records for it show the
edited fields. The held pump applies them to its own message when it resumes, before the
handler runs (§7).

## 5. DbgInject

| Message ID (wire literal) | Direction | Payload |
| --- | --- | --- |
| `P2Pmsg_DbgInject` (`L"DbgInject"`) | adapter → node | `inject <kind> <hub> <src> <dst> <topic> <data>` records, posted in order |

- `kind`:
  - `image`: `data` is a message image in hex (from `DbgWatch 2`). The message is rebuilt with
    the same bounds checks as a received frame. `src` and `dst`, when not empty, replace the
    image's own; `topic` must be empty (or the image's own).
  - `text`: `data` is text; the payload is that text as UTF-16 with its terminating NUL, the
    form `P2PeerMsg(src, dst, topic, const void*, size)` senders such as AlexTest use.
  - `hex`: `data` is the raw payload in hex.
- `hub`: the address of the in-process hub whose pump the message is posted to. Empty means the
  message's destination (`dst`, or the image's own). It can't be the debug hub.
- `src`: the message's source; empty means the image's own, or the debug hub's address
  (`text`, `hex`).
- `dst`: the message's destination; empty means the image's own, or `hub` (`text`, `hex`).
- `topic`: the wire literal. Required for `text` and `hex`.

The message is put on the hub's own pump queue, as if it had arrived there: the hub dispatches
it, and routes it on if it is not the destination. Injected messages are held at breakpoints
like any other, except those whose src or dst is the debug hub (v1 §1). Reply:
```
re        DbgInject  1
injected  <number posted>
end
```
Errors: `badvalue` (bad hex, an image that fails the bounds checks, no hub, topic or data, a hub
that is not in the process), `internal` (the hub refused the post: queue full or closing),
`toolarge` (the request is over the 30000-byte payload cap; send fewer records per request).
A record that fails stops the request; the ones before it were posted, and the error text says
how many.

## 6. What the adapter does

- **Edit**: DAP `setVariable` on a field of a held message sends one `DbgEdit`. For a blob, the
  adapter also accepts a quoted string and sends it as UTF-16 with a terminating NUL.
- **Record**: `record <file>` in the debug console turns on `DbgWatch 2` and appends one record
  per `dispatch` or `inline` record (one per delivered message; `route` hops are not delivered
  messages) to a trace file: `msg <ms since start> <hub> <action> <src> <dst> <topic> <fields>
  <image>`, after a `trace kgn-attach-2 <start> <exe>` header, in the debug hub's own record
  grammar. `record stop` ends it and says how many messages had an image. Recording and
  `watch on` share the one watch: the level is 2 while recording, 1 while only watching.
- **Replay**: `replay <file> [fast]` sends every recorded message that has an image, in order, as
  `inject image <hub>` with no other overrides, to the hub that dispatched it. It keeps the
  recorded gaps (at most 5 s each) unless `fast`. Messages without an image are counted as
  skipped.

## 7. The v2 implementation

How it settles what this spec leaves open (Targetcore branch `debug-hub-v2`):

- **Edits never touch the live message from the debug hub.** v1's rule stands: the debug hub
  rebuilds a message from the held image copy, applies the accumulated edits to it, and keeps
  the edited image (for later `stop`/`held` records) and the edit list. The held pump, woken by
  the resume, applies the same edit list to its own message on its own thread before it returns
  to `DispatchP2Pmsg`. Applying a list that already succeeded on an identical copy can still fail
  only if the live message differs from its image; then the pump logs to stderr and dispatches
  the message as it is.
- **Inject** builds the message on the debug hub's pump and posts it with `PostP2Pmsg(pMsg,
  hubID)` (a hub's own pump has the hub's ID). `PostP2Pmsg` refuses a post from one hub's pump to
  another hub's, so the post runs on a short-lived worker thread that the debug hub joins; the
  worker only enqueues and never waits on a pump.
- **Tests**: MscsUnitTests `p2p_debughub_write` (port 7867): edit, inject (to a hub that
  overrides `On_P2PeerMsg` and to one that dispatches through its map, with sealing on), images,
  refusals, and the node with writing off. TargetcoreTools `DapChangeReplayGateTest` on AlexTest.
- **Observing an injected message in AlexTest.** AlexTest prints with `wprintf` into a piped,
  buffered stdout that only its connection log lines flush. An injected message arrives with no
  connection, so its line appears with the next client's, or when the node exits. The gate reads
  it at those points; the node itself handles the message at once.
