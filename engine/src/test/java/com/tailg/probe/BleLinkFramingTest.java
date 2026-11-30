package com.tailg.probe;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;

public class BleLinkFramingTest {

    @Test
    public void singlePacketMatchesOfficial104ByteFrame() {
        String json = "{\"msg_id\":13}";
        byte[] raw = (json + "\u0000").getBytes(StandardCharsets.UTF_8);
        byte sum = 0;
        for (byte b : raw) sum = (byte) (sum + b);
        byte expectedCs0 = (byte) (((sum & 0xF0) >> 4) | 0x80);
        byte expectedCs1 = (byte) ((sum & 0x0F) | 0x80);

        byte[][] frames = BleLink.buildTxFrames(json, 0x0102, 247);
        assertEquals(1, frames.length);
        byte[] pkt = frames[0];
        assertEquals(104, pkt.length);
        assertEquals((byte) 0xFE, pkt[0]);
        assertEquals((byte) 0x01, pkt[1]);
        assertEquals((byte) 0x02, pkt[2]);

        byte[] jsonBytes = json.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < jsonBytes.length; i++) {
            assertEquals(jsonBytes[i], pkt[3 + i]);
        }
        int base = 3 + jsonBytes.length;
        assertEquals(expectedCs0, pkt[base]);
        assertEquals(expectedCs1, pkt[base + 1]);
        assertEquals((byte) 0x00, pkt[base + 2]);
        assertEquals((byte) 0xFF, pkt[base + 3]);
        for (int i = base + 4; i < 104; i++) {
            assertEquals((byte) 0x00, pkt[i]);
        }
    }

    @Test
    public void multiPacketIncrementsAndWrapsSequenceNumber() {
        StringBuilder sb = new StringBuilder("{\"msg_id\":27,\"pad\":\"");
        for (int i = 0; i < 120; i++) sb.append('a');
        sb.append("\"}");

        byte[][] frames = BleLink.buildTxFrames(sb.toString(), 0xFFFF, 247);
        assertEquals(2, frames.length);
        assertEquals(104, frames[0].length);
        assertEquals(104, frames[1].length);

        assertEquals((byte) 0xFE, frames[0][0]);
        assertEquals((byte) 0xFF, frames[0][1]);
        assertEquals((byte) 0xFF, frames[0][2]);
        assertEquals((byte) 0xFF, frames[0][103]);

        assertEquals((byte) 0xFE, frames[1][0]);
        assertEquals((byte) 0x00, frames[1][1]);
        assertEquals((byte) 0x00, frames[1][2]);
    }

    @Test
    public void smallMtuRespectsWriteLimit() {
        String json = "{\"msg_id\":27,\"func\":\"TUC\",\"act\":\"GET\"}";
        byte[][] frames = BleLink.buildTxFrames(json, 0, 23);
        // raw.length = 40 -> framed.length = 42, maxPayload = 16 -> 3 frames
        assertEquals(3, frames.length);
        for (byte[] pkt : frames) {
            assertEquals((byte) 0xFE, pkt[0]);
            assertEquals((byte) 0xFF, pkt[pkt.length - 1]);
            assertEquals(true, pkt.length <= 20);
        }
    }

    @Test
    public void resendBufferHandlesWrapAroundAndCap() {
        Map<Integer, byte[]> history = new LinkedHashMap<>();
        history.put(0xFFFE, new byte[]{1});
        history.put(0xFFFF, new byte[]{2});
        history.put(0x0000, new byte[]{3});
        history.put(0x0001, new byte[]{4});

        List<byte[]> all = BleLink.collectResendPackets(history, 0xFFFE, 0x0002, 32);
        assertEquals(4, all.size());
        assertEquals(1, all.get(0)[0]);
        assertEquals(2, all.get(1)[0]);
        assertEquals(3, all.get(2)[0]);
        assertEquals(4, all.get(3)[0]);

        List<byte[]> capped = BleLink.collectResendPackets(history, 0xFFFE, 0x0002, 2);
        assertEquals(2, capped.size());
        assertEquals(1, capped.get(0)[0]);
        assertEquals(2, capped.get(1)[0]);

        List<byte[]> empty = BleLink.collectResendPackets(history, 0x0002, 0x0002, 32);
        assertEquals(0, empty.size());
    }
}
