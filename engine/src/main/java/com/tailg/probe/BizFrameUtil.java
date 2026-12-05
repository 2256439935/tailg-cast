package com.tailg.probe;
import java.nio.*;
import java.nio.charset.StandardCharsets;

public class BizFrameUtil {
    public static byte[] wrapJsonFrame(String json) {
        byte[] data = json.getBytes(StandardCharsets.UTF_8);
        ByteBuffer bb = ByteBuffer.allocate(7+data.length);
        bb.order(ByteOrder.BIG_ENDIAN);
        bb.put((byte)0xEE);
        bb.put((byte)0xFD);
        bb.putInt(data.length);
        bb.put(data);
        bb.put((byte)0xFF);
        return bb.array();
    }
}
