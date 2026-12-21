package com.ivyware.targetcore.tools.debug;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * A link to a C++23 program's attach agent over a byte stream (a named pipe, a Unix-domain
 * socket, or TCP to an SSH-forwarded socket). The stream carries kgn-attach lines;
 * {@link KgnAttach} turns them into the adapter's requests and replies and asks for version 2.
 * Subclasses own the stream: they write lines and feed what they read to {@link #feed}.
 */
public abstract class KgnAttachLink extends AbstractDebugLink {
    /** Ask for kgn-attach 2 unless {@code -Dtargetcore.kgnattach.v1=true} (to test a v1-only path). */
    static final boolean ASK_V2 = !Boolean.getBoolean("targetcore.kgnattach.v1");

    private final KgnAttach protocol;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream(256);
    protected final Consumer<String> log;
    protected volatile boolean closing;

    /*
     * javac's this-escape: the two callbacks capture `this` before a subclass is initialized. They
     * cannot run then: KgnAttach's constructor only stores them, and they are called from
     * send() and feed(), which need the subclass's stream, opened after this constructor returns.
     */
    @SuppressWarnings("this-escape")
    protected KgnAttachLink(Consumer<String> log) {
        this.log = log == null ? s -> { } : log;
        this.protocol = new KgnAttach(this::writeLine, (id, records) -> received(id, Records.formatUtf8(records)), ASK_V2);
    }

    @Override
    public boolean isCpp23() {
        return true;
    }

    /** Where this link is attached, for messages. */
    public abstract String target();

    /** Writes one line (a {@code \n} is appended). Called with the protocol's lock held. */
    protected abstract void writeBytes(byte[] line);

    private void writeLine(String text) {
        writeBytes((text + "\n").getBytes(StandardCharsets.UTF_8));
        trace(target() + " -> " + text);
    }

    @Override
    protected final void send(String request, String payload) {
        protocol.request(request, payload);
    }

    @Override
    protected final void abandoned(String request) {
        protocol.abandon();
    }

    /** Feeds bytes read from the stream. Called on the reader thread only. */
    protected final void feed(byte[] buf, int off, int n) {
        for (int i = off; i < off + n; i++) {
            byte c = buf[i];
            if (c == '\n') {
                String text = line.toString(StandardCharsets.UTF_8);
                line.reset();
                trace(target() + " <- " + text);
                protocol.onLine(text);
            } else {
                line.write(c);
            }
        }
    }

    /** The stream ended: a request still waiting fails now. Called on the reader thread. */
    protected final void ended(String why) {
        if (!closing && why != null) log.accept("kgn-attach " + target() + " closed: " + why);
        protocol.onClosed();
    }
}
