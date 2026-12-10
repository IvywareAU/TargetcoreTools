package com.ivyware.targetcore.tools.index;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Every map macro defined in Targetcore\P2PmsgMaps.h. This is the only place the map grammar
 * lives: the scanner recognises exactly these names.
 */
public final class MapMacros {
    private MapMacros() {}

    /** What a macro does inside a map. */
    public enum Role { DECLARE, BEGIN, END, ENTRY }

    /** Entry kinds, one per entry macro variant. */
    public enum EntryKind {
        NORMAL, MAPCAST, CATCH, CATCH_CATCH, REFLECT, REFLECT_CATCH, ACK, ACK_CATCH,
        TIMER, TIMER_CATCH, NOTIFY, NOTIFY_CATCH, BCAST, PEEK,
        SYS, SNK, SNK_ITEM, SNK_NODE,
        CON_EVENT, CON_SERVER, CON_LEGACY;

        /** True for kinds that match a P2Pmsg_Exception wrapping the named message. */
        public boolean isCatch() {
            return name().endsWith("CATCH");
        }
    }

    /**
     * One macro.
     *
     * @param argCount     the number of macro arguments
     * @param messageArg   index of the message-ID argument, or -1 (Con events, PEEK wildcard)
     * @param addressArg   index of the address-domain argument (Con family), or -1
     * @param handlerArg   index of the handler argument, or -1
     */
    public record Spec(String name, MapFamily family, Role role, EntryKind kind,
                       int argCount, int messageArg, int addressArg, int handlerArg) {
        public boolean takesMessageId() {
            return messageArg >= 0;
        }
    }

    private static final Map<String, Spec> SPECS = new LinkedHashMap<>();

    private static void structural(MapFamily f) {
        put(new Spec("DECLARE_" + f.token() + "_MAP", f, Role.DECLARE, null, 0, -1, -1, -1));
        put(new Spec("BEGIN_" + f.token() + "_MAP", f, Role.BEGIN, null, 2, -1, -1, -1));
        put(new Spec("END_" + f.token() + "_MAP", f, Role.END, null, 0, -1, -1, -1));
    }

    private static void msg(String name, MapFamily f, EntryKind kind) {
        put(new Spec(name, f, Role.ENTRY, kind, 2, 0, -1, 1));
    }

    private static void con(String name, EntryKind kind) {
        put(new Spec(name, MapFamily.CON, Role.ENTRY, kind, 2, -1, 0, 1));
    }

    private static void put(Spec s) {
        if (SPECS.putIfAbsent(s.name(), s) != null) {
            throw new IllegalStateException("duplicate macro " + s.name());
        }
    }

    static {
        for (MapFamily f : MapFamily.values()) {
            structural(f);
        }
        // P2PeerMsg_MAP entries
        msg("ON_P2PeerMsg", MapFamily.MSG, EntryKind.NORMAL);
        msg("ON_P2PeerMsg_MAPCAST", MapFamily.MSG, EntryKind.MAPCAST);
        msg("ON_P2PeerMsg_CATCH", MapFamily.MSG, EntryKind.CATCH);
        msg("ON_P2PeerMsg_CATCH_CATCH", MapFamily.MSG, EntryKind.CATCH_CATCH);
        msg("ON_P2PeerMsg_REFLECT", MapFamily.MSG, EntryKind.REFLECT);
        msg("ON_P2PeerMsg_REFLECT_CATCH", MapFamily.MSG, EntryKind.REFLECT_CATCH);
        msg("ON_P2PeerMsg_ACK", MapFamily.MSG, EntryKind.ACK);
        msg("ON_P2PeerMsg_ACK_CATCH", MapFamily.MSG, EntryKind.ACK_CATCH);
        msg("ON_P2PeerMsg_TIMER", MapFamily.MSG, EntryKind.TIMER);
        msg("ON_P2PeerMsg_TIMER_CATCH", MapFamily.MSG, EntryKind.TIMER_CATCH);
        msg("ON_P2PeerMsg_NOTIFY", MapFamily.MSG, EntryKind.NOTIFY);
        msg("ON_P2PeerMsg_NOTIFY_CATCH", MapFamily.MSG, EntryKind.NOTIFY_CATCH);
        msg("ON_P2PeerMsg_BCAST", MapFamily.MSG, EntryKind.BCAST);
        // PEEK's first argument is a wildcard, not a message ID
        put(new Spec("ON_P2PeerMsg_PEEK", MapFamily.MSG, Role.ENTRY, EntryKind.PEEK, 2, -1, -1, 1));
        // P2PeerSys_MAP / P2PeerSnk_MAP entries
        msg("ON_P2PeerSys", MapFamily.SYS, EntryKind.SYS);
        msg("ON_P2PeerSnk", MapFamily.SNK, EntryKind.SNK);
        msg("ON_SncP2PmsgItem", MapFamily.SNK, EntryKind.SNK_ITEM);
        msg("ON_SncP2PmsgNode", MapFamily.SNK, EntryKind.SNK_NODE);
        // P2PeerCon_MAP entries: first argument is an address domain
        for (String ev : new String[] {"", "_STARTUP", "_CONNECT", "_ACCEPT", "_REJECT", "_LOGIN",
                "_LOGINACK", "_CLOSE", "_SHUTDOWN", "_NOTIFY", "_IDLENOTIFY", "_LISTEN", "_MUTE",
                "_TIMER", "_PKEYXCHANGE", "_PKEYXCHANGEACK", "_CYPHEREX"}) {
            con("ON_P2PeerCon" + ev, EntryKind.CON_EVENT);
        }
        put(new Spec("ON_P2PeerCon_SERVICE", MapFamily.CON, Role.ENTRY, EntryKind.CON_EVENT, 3, -1, 0, 2));
        put(new Spec("ON_P2PeerCon_CLIENT", MapFamily.CON, Role.ENTRY, EntryKind.CON_EVENT, 3, -1, 0, 2));
        for (String ev : new String[] {"_STARTUP", "_ACCEPT", "_CLOSE", "_SHUTDOWN", "_LISTEN", "_TIMER"}) {
            con("ON_P2PeerSVR" + ev, EntryKind.CON_SERVER);
        }
        con("ON_P2PeerOLD_ACCEPT", EntryKind.CON_LEGACY);
    }

    public static Optional<Spec> lookup(String name) {
        return Optional.ofNullable(SPECS.get(name));
    }

    public static boolean isMacro(String name) {
        return SPECS.containsKey(name);
    }

    /** All specs, in declaration order. */
    public static Iterable<Spec> all() {
        return SPECS.values();
    }

    public static int size() {
        return SPECS.size();
    }
}
