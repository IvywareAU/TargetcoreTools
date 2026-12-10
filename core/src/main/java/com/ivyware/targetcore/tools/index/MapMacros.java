package com.ivyware.targetcore.tools.index;

import java.util.LinkedHashMap;
import java.util.List;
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

    /**
     * The handler type an entry macro casts its member to: {@code P2P_MEMFN_CAST<R (P2PeerTarget::*)(params)>}
     * in P2PmsgMaps.h. The cast is a static_cast (MSVC) or reinterpret_cast, so a handler with
     * another signature still compiles; checking it is the index's job.
     */
    public record HandlerType(String returnType, List<String> params) {
        public String text() {
            return returnType + " (" + String.join(", ", params) + ")";
        }
    }

    private static final Map<String, HandlerType> HANDLER_TYPES = new LinkedHashMap<>();

    private static void handler(String returnType, String params, String... macros) {
        List<String> p = params.isEmpty() ? List.of() : List.of(params.split(","));
        for (String m : macros) {
            if (!SPECS.containsKey(m) || HANDLER_TYPES.putIfAbsent(m, new HandlerType(returnType, p)) != null) {
                throw new IllegalStateException("bad handler type entry " + m);
            }
        }
    }

    static {
        String[] msg = {"ON_P2PeerMsg", "ON_P2PeerMsg_MAPCAST", "ON_P2PeerMsg_CATCH", "ON_P2PeerMsg_CATCH_CATCH",
                "ON_P2PeerMsg_REFLECT", "ON_P2PeerMsg_REFLECT_CATCH", "ON_P2PeerMsg_ACK", "ON_P2PeerMsg_ACK_CATCH",
                "ON_P2PeerMsg_TIMER", "ON_P2PeerMsg_TIMER_CATCH", "ON_P2PeerMsg_NOTIFY", "ON_P2PeerMsg_NOTIFY_CATCH",
                "ON_P2PeerMsg_PEEK"};
        handler("msgRESULT", "P2PeerMsg*", msg);
        handler("msgRESULT", "P2PeerMsg*,P2PeerMsg**", "ON_P2PeerMsg_BCAST");
        handler("msgRESULT", "WPARAM,LPARAM", "ON_P2PeerSys");
        handler("sncRESULT", "WPARAM,LPARAM", "ON_P2PeerSnk");
        handler("sncRESULT", "P3PmsgItem*,WPARAM,LPARAM", "ON_SncP2PmsgItem");
        handler("sncRESULT", "P3PmsgNode*,WPARAM,LPARAM", "ON_SncP2PmsgNode");
        handler("BOOL", "P2PeerCon*", "ON_P2PeerCon", "ON_P2PeerCon_STARTUP", "ON_P2PeerCon_CONNECT",
                "ON_P2PeerCon_ACCEPT", "ON_P2PeerCon_REJECT", "ON_P2PeerCon_CLOSE", "ON_P2PeerCon_SHUTDOWN",
                "ON_P2PeerCon_NOTIFY", "ON_P2PeerCon_IDLENOTIFY", "ON_P2PeerCon_LISTEN", "ON_P2PeerCon_MUTE",
                "ON_P2PeerCon_TIMER", "ON_P2PeerCon_SERVICE", "ON_P2PeerCon_CLIENT", "ON_P2PeerSVR_STARTUP",
                "ON_P2PeerSVR_ACCEPT", "ON_P2PeerSVR_CLOSE", "ON_P2PeerSVR_SHUTDOWN", "ON_P2PeerSVR_LISTEN",
                "ON_P2PeerSVR_TIMER", "ON_P2PeerOLD_ACCEPT");
        handler("BOOL", "P2PeerCon*,P2PeerMsg*", "ON_P2PeerCon_CYPHEREX");
        handler("BOOL", "P2PeerCon*,P2PaddrSTR,const void*,P2Psize_t", "ON_P2PeerCon_LOGIN");
        handler("BOOL", "P2PeerCon*,P2PaddrSTR,P2PaddrSTR,const void*,P2Psize_t", "ON_P2PeerCon_LOGINACK");
        handler("BOOL", "P2PeerCon*,const void*,P2Psize_t", "ON_P2PeerCon_PKEYXCHANGE", "ON_P2PeerCon_PKEYXCHANGEACK");
        for (Spec s : SPECS.values()) {
            if (s.role() == Role.ENTRY && !HANDLER_TYPES.containsKey(s.name())) {
                throw new IllegalStateException("no handler type for " + s.name());
            }
        }
    }

    /** The handler type of an entry macro. */
    public static Optional<HandlerType> handlerType(String macro) {
        return Optional.ofNullable(HANDLER_TYPES.get(macro));
    }

    /**
     * Return types that are all {@code mapRESULT} ({@code typedef BOOL mapRESULT} in P2Peer.h;
     * msgRESULT, sysRESULT, sncRESULT, evtRESULT in P2PeerTarget.h, conRESULT in P2PeerCon.h).
     */
    public static final java.util.Set<String> MAP_RESULT_TYPES = java.util.Set.of(
            "BOOL", "mapRESULT", "msgRESULT", "sysRESULT", "sncRESULT", "evtRESULT", "conRESULT");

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
