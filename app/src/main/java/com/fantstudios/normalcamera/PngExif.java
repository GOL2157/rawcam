package com.fantstudios.normalcamera;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.CRC32;

/** Copies a PNG and adds an eXIf tag with the shutter speed and ISO. The picture data is not touched. */
final class PngExif {
    private PngExif() { }

    static void copy(InputStream in, OutputStream out, long exposureNs, int iso) throws IOException {
        byte[] head = new byte[33];   // Signature + the IHDR chunk, which has to stay first
        new DataInputStream(in).readFully(head);
        out.write(head);
        if (exposureNs > 0 && iso > 0) out.write(chunk(exposureNs, iso));
        byte[] buffer = new byte[1 << 16];
        for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
    }

    private static byte[] chunk(long exposureNs, int iso) throws IOException {
        ByteBuffer t = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        t.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8);
        t.putShort((short) 1);                                                    // First directory: where the camera data is
        t.putShort((short) 0x8769).putShort((short) 4).putInt(1).putInt(26).putInt(0);
        t.putShort((short) 2);
        t.putShort((short) 0x829A).putShort((short) 5).putInt(1).putInt(56);      // ExposureTime, seconds as a fraction
        t.putShort((short) 0x8827).putShort((short) 3).putInt(1).putInt(Math.min(65535, iso));
        t.putInt(0);
        t.putInt((int) Math.min(Integer.MAX_VALUE, Math.max(1, exposureNs / 1000))).putInt(1_000_000);

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(new byte[]{'e', 'X', 'I', 'f'});
        body.write(t.array());
        byte[] data = body.toByteArray();
        CRC32 crc = new CRC32();
        crc.update(data);
        return ByteBuffer.allocate(data.length + 8).putInt(data.length - 4).put(data).putInt((int) crc.getValue()).array();
    }
}
