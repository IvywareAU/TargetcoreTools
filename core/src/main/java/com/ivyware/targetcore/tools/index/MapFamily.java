package com.ivyware.targetcore.tools.index;

/** The four map families defined in Targetcore\P2PmsgMaps.h. */
public enum MapFamily {
    MSG("P2PeerMsg"),
    SNK("P2PeerSnk"),
    SYS("P2PeerSys"),
    CON("P2PeerCon");

    private final String token;

    MapFamily(String token) {
        this.token = token;
    }

    /** The family's token in macro names, e.g. {@code P2PeerMsg}. */
    public String token() {
        return token;
    }
}
