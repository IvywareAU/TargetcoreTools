package com.ivyware.targetcore.tools.debug;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * How to reach a node's debug hub: the DAP attach configuration (launch.json) and the LSP's
 * {@code targetcore.live.attach} arguments use the same keys. A C++23 program's attach agent is
 * reached by {@code pid} or {@code pipe} (its Windows named pipe, {@link PipeDebugLink}), by
 * {@code socket} (its Unix-domain socket) or by {@code tcp} (host:port forwarded to that socket,
 * {@link SocketDebugLink}). Otherwise {@code port} (with {@code address} and
 * {@code nodePublicKey}) attaches to a legacy node's debug hub over TCP.
 *
 * @param pipe   the pipe name without {@code \\.\pipe\}, or null
 * @param socket the agent's Unix-domain socket path, or null
 * @param tcp    host:port of a forward to an agent's socket, or null
 */
public record AttachArgs(String host, int port, String address, String nodePublicKey, List<String> sourceRoots,
                         String targetcoreDllDir, String stateDir, String pipe, String socket, String tcp) {
    public static AttachArgs of(Map<String, Object> m) {
        List<String> roots = new ArrayList<>();
        if (m.get("sourceRoots") instanceof List<?> l) l.forEach(o -> roots.add(String.valueOf(o)));
        String pipe = str(m, "pipe", null);
        Object pid = m.get("pid");
        if (pipe == null && pid != null && !String.valueOf(pid).isBlank()) {
            pipe = PipeDebugLink.endpointOf(number(pid, "pid"));
        }
        String socket = str(m, "socket", null);
        String tcp = str(m, "tcp", null);
        Object port = m.get("port");
        if (port == null && pipe == null && socket == null && tcp == null) {
            throw new IllegalArgumentException("attach needs \"port\" (a legacy node's debug hub TCP port), "
                    + "or for a C++23 program \"pid\" or \"pipe\" (Windows), \"socket\" (Linux) or \"tcp\" "
                    + "(host:port forwarded to its socket)");
        }
        return new AttachArgs(str(m, "host", "127.0.0.1"), port == null ? 0 : (int) number(port, "port"),
                str(m, "address", null), str(m, "nodePublicKey", null), roots,
                str(m, "targetcoreDllDir", TargetcoreDebugLink.DEFAULT_DLL_DIR.toString()),
                str(m, "stateDir", TargetcoreDebugLink.Config.defaultStateDir().toString()), pipe, socket, tcp);
    }

    private static long number(Object o, String key) {
        try {
            return o instanceof Number n ? n.longValue() : (long) Double.parseDouble(String.valueOf(o));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("\"" + key + "\" is not a number: " + o);
        }
    }

    /** True when this attaches to a C++23 program's kgn-attach agent (pipe, socket or tcp). */
    public boolean isKgnAttach() {
        return pipe != null || socket != null || tcp != null;
    }

    /** Where this attaches, for messages. */
    public String target() {
        if (pipe != null) return PipeDebugLink.PIPE_PREFIX + pipe;
        if (socket != null) return socket;
        if (tcp != null) return "tcp " + tcp;
        return host + ":" + port;
    }

    private static String str(Map<String, Object> m, String k, String def) {
        Object v = m.get(k);
        return v == null || String.valueOf(v).isBlank() ? def : String.valueOf(v);
    }

    /** Opens the real link: the kgn-attach pipe, or TargetCore over TCP. */
    public DebugLink open(Consumer<String> log) throws IOException {
        if (pipe != null) return PipeDebugLink.connect(pipe, PipeDebugLink.CONNECT_TIMEOUT, log);
        if (socket != null) return SocketDebugLink.unix(Path.of(socket), SocketDebugLink.CONNECT_TIMEOUT, log);
        if (tcp != null) return SocketDebugLink.tcp(tcp, SocketDebugLink.CONNECT_TIMEOUT, log);
        if (address == null) throw new IOException("attach needs \"address\", the node's debug hub address");
        if (nodePublicKey == null) throw new IOException("attach needs \"nodePublicKey\", the node's debug.key.pub");
        return TargetcoreDebugLink.connect(new TargetcoreDebugLink.Config(host, port, address,
                Path.of(nodePublicKey), Path.of(targetcoreDllDir), Path.of(stateDir)), log);
    }
}
