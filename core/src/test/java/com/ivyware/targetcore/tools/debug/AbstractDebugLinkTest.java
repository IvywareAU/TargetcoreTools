package com.ivyware.targetcore.tools.debug;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Timeouts and late replies: a request the node never answers must not wedge the link. */
class AbstractDebugLinkTest {
    /** A node that does not answer DbgTree until told to. */
    static final class SlowTreeNode extends FakeDebugLink {
        volatile boolean treeSent;

        @Override
        protected void send(String request, String payload) {
            if (request.equals(DebugModel.TREE)) {
                requests.add(request);
                treeSent = true;
                return;
            }
            super.send(request, payload);
        }

        /** The answer to the abandoned DbgTree, arriving late. */
        void lateTreeReply() {
            received(DebugModel.REPLY, Records.formatUtf8(List.of(
                    Records.record("re", DebugModel.TREE, 1), Records.record("node", 1, "Lan", "Lan", "LanNode", 0),
                    Records.record("end"))));
        }
    }

    @Test
    void timedOutRequestIsForgottenAndTheNextOneIsSent() throws Exception {
        SlowTreeNode node = new SlowTreeNode();
        var tree = node.request(DebugModel.TREE, "", Duration.ofMillis(200));
        var pumps = node.request(DebugModel.PUMPS, ""); // queued behind the tree request

        ExecutionException e = assertThrows(ExecutionException.class, () -> tree.get(5, TimeUnit.SECONDS));
        assertInstanceOf(java.util.concurrent.TimeoutException.class, e.getCause());
        assertEquals(6, pumps.get(5, TimeUnit.SECONDS).size(), "the request behind the timed-out one was sent");
        assertEquals(List.of(DebugModel.TREE, DebugModel.PUMPS), node.requests);
        node.close();
    }

    @Test
    void lateReplyToAnAbandonedRequestIsIgnored() throws Exception {
        SlowTreeNode node = new SlowTreeNode();
        var tree = node.request(DebugModel.TREE, "", Duration.ofMillis(200));
        assertThrows(ExecutionException.class, () -> tree.get(5, TimeUnit.SECONDS));

        node.lateTreeReply(); // must not be taken for, or fail, anything else
        var hello = node.request(DebugModel.HELLO, "").get(5, TimeUnit.SECONDS);
        assertEquals("hello", hello.getFirst().kind());
        node.close();
    }

    @Test
    void requestAfterCloseFailsAtOnce() {
        FakeDebugLink node = new FakeDebugLink();
        node.close();
        ExecutionException e = assertThrows(ExecutionException.class,
                () -> node.request(DebugModel.HELLO, "").get(5, TimeUnit.SECONDS));
        assertEquals("link closed", e.getCause().getMessage());
    }
}
