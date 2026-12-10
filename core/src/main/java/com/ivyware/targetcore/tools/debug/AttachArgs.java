package com.ivyware.targetcore.tools.debug;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * How to reach a node's debug hub: the DAP attach configuration (launch.json) and the LSP's
 * {@code targetcore.live.attach} arguments use the same keys.
 */
public record AttachArgs(String host, int port, String address, String nodePublicKey, List<String> sourceRoots,
                         String targetcoreDllDir, String stateDir) {
    public static AttachArgs of(Map<String, Object> m) {
        List<String> roots = new ArrayList<>();
        if (m.get("sourceRoots") instanceof List<?> l) l.forEach(o -> roots.add(String.valueOf(o)));
        Object port = m.get("port");
        if (port == null) throw new IllegalArgumentException("attach needs \"port\", the node's debug hub TCP port");
        return new AttachArgs(str(m, "host", "127.0.0.1"),
                port instanceof Number n ? n.intValue() : (int) Double.parseDouble(String.valueOf(port)),
                str(m, "address", null), str(m, "nodePublicKey", null), roots,
                str(m, "targetcoreDllDir", TargetcoreDebugLink.DEFAULT_DLL_DIR.toString()),
                str(m, "stateDir", TargetcoreDebugLink.Config.defaultStateDir().toString()));
    }

    private static String str(Map<String, Object> m, String k, String def) {
        Object v = m.get(k);
        return v == null || String.valueOf(v).isBlank() ? def : String.valueOf(v);
    }

    /** Opens the real link: TargetCore over TCP. */
    public DebugLink open(Consumer<String> log) throws IOException {
        if (address == null) throw new IOException("attach needs \"address\", the node's debug hub address");
        if (nodePublicKey == null) throw new IOException("attach needs \"nodePublicKey\", the node's debug.key.pub");
        return TargetcoreDebugLink.connect(new TargetcoreDebugLink.Config(host, port, address,
                Path.of(nodePublicKey), Path.of(targetcoreDllDir), Path.of(stateDir)), log);
    }
}
