package com.ivyware.targetcore.tools.lsp;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;

/**
 * The two in-memory streams a test connects a JSON-RPC server and client with.
 *
 * <p>java.nio pipes, not java.io's PipedInputStream: that one throws "Write end dead" when its
 * buffer is empty and the thread that last wrote to it has ended, which kills the other side's
 * listener. Servers write from short-lived threads (the DAP adapter's kgn-attach reader, request
 * futures), so a harness on java.io pipes times out at random (DapPipeGateTest, about half the
 * runs on 11 Dec 2026).
 */
record TestPipes(InputStream serverIn, OutputStream serverOut, InputStream clientIn, OutputStream clientOut) {
    static TestPipes open() throws IOException {
        Pipe toServer = Pipe.open();
        Pipe toClient = Pipe.open();
        return new TestPipes(Channels.newInputStream(toServer.source()), Channels.newOutputStream(toClient.sink()),
                Channels.newInputStream(toClient.source()), Channels.newOutputStream(toServer.sink()));
    }
}
