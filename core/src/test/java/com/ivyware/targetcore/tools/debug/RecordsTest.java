package com.ivyware.targetcore.tools.debug;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ivyware.targetcore.tools.debug.DebugModel.Field;
import com.ivyware.targetcore.tools.debug.Records.Record;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The record grammar of docs/debug-hub-v0.md §2. */
class RecordsTest {

    @Test
    void escapingRoundTrips() {
        String nasty = "a\tb\nc\rd\\e";
        assertEquals("a\\tb\\nc\\rd\\\\e", Records.escape(nasty));
        assertEquals(nasty, Records.unescape(Records.escape(nasty)));
        assertEquals("xq", Records.unescape("x\\q"), "an unknown escape keeps the character");
        List<Record> rs = List.of(Records.record("node", 1, "Lan.P", nasty, "", 2));
        assertEquals(rs, Records.parse(Records.formatUtf8(rs)));
    }

    @Test
    void parsesTheSpecExamples() {
        String payload = "re\tDbgHello\t1\r\n"
                + "hello\tkgn-attach\t2\t4242\tC:\\\\n\\\\x.exe\tLan\n"
                + "cap\ttree\tpumps\twatch\tdecode\n\n"
                + "end\n";
        List<Record> rs = Records.parse(payload);
        assertEquals(List.of("re", "hello", "cap", "end"), rs.stream().map(Record::kind).toList());
        var hello = DebugModel.Hello.of(rs.get(1)).orElseThrow();
        assertEquals(new DebugModel.Hello("kgn-attach", 2, 4242, "C:\\n\\x.exe", "Lan"), hello);
        assertEquals(java.util.Set.of("tree", "pumps", "watch", "decode"), DebugModel.caps(rs));

        var pump = DebugModel.Pump.of(Records.parse("pump\t101\t100\tLan\tLan#2\tP2PeerTarget::RunPump\t7\t1\t40\n")
                .getFirst()).orElseThrow();
        assertEquals(7, pump.depth());
        assertEquals("P2PeerTarget::RunPump", pump.func());

        // On the wire, the field-level "\;" has its backslash record-escaped: "\\;".
        var t = DebugModel.Traffic.of(Records.parse(
                "msg\t9\tLan.P.Web\troute\tLan.Client\tLan.P.Web\tLanWebStatus\tcorr:uint64=4;site:bstr=a\\\\;b\\\\=c\tLan.P\n")
                .getFirst()).orElseThrow();
        assertEquals("route", t.action());
        assertEquals("Lan.P", t.note());
        assertEquals(List.of(new Field("corr", "uint64", "4"), new Field("site", "bstr", "a;b=c")), t.fields());
    }

    @Test
    void fieldsWithPathsBlobsAndRawPayloads() {
        assertEquals(List.of(new Field("hdr/nCredits", "uint32", "8"), new Field("data", "blob", "4 bytes 0a0b0c0d")),
                DebugModel.parseFields("hdr/nCredits:uint32=8;data:blob=4 bytes 0a0b0c0d"));
        assertEquals(List.of(new Field("@raw", "blob", "12 bytes 00ff")), DebugModel.parseFields("@raw:blob=12 bytes 00ff"));
        assertEquals(List.of(), DebugModel.parseFields(""));
    }
}
