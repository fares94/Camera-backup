package com.bohamed.camerabackup;
import org.junit.Test;
import static org.junit.Assert.*;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import kotlin.Unit;

public class HashTest {
    private static String hash(byte[] bytes) {
        return BackupEngineKt.sha256(new ByteArrayInputStream(bytes), () -> Unit.INSTANCE);
    }
    @Test public void knownSha256() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hash("abc".getBytes(StandardCharsets.UTF_8)));
    }
    @Test public void equalContentRegardlessOfName() {
        byte[] bytes = new byte[1024 * 1024 + 3];
        for(int i=0;i<bytes.length;i++) bytes[i]=(byte)(i%251);
        assertEquals(hash(bytes), hash(bytes.clone()));
    }
    @Test public void differentContentDoesNotMatch() {
        assertNotEquals(hash("photo1".getBytes(StandardCharsets.UTF_8)), hash("photo2".getBytes(StandardCharsets.UTF_8)));
    }
    @Test public void cancellationStopsStreaming() {
        int[] checkpoints = {0};
        try {
            BackupEngineKt.sha256(new ByteArrayInputStream(new byte[1024*1024]), () -> {
                if (++checkpoints[0] == 2) throw new IllegalStateException("Cancelled");
                return Unit.INSTANCE;
            });
            fail("Expected cancel");
        } catch (IllegalStateException expected) { assertEquals(2, checkpoints[0]); }
    }
    @Test public void streamsLargeFileWithABoundedBuffer() {
        var stream = new java.io.InputStream() {
            private int remaining = 64 * 1024 * 1024;
            @Override public int read() { throw new AssertionError("Expected bulk reads"); }
            @Override public int read(byte[] buffer, int offset, int length) {
                assertTrue(length <= 256 * 1024);
                if (remaining == 0) return -1;
                int count = Math.min(remaining, length);
                java.util.Arrays.fill(buffer, offset, offset + count, (byte) 0);
                remaining -= count;
                return count;
            }
        };
        assertEquals("3b6a07d0d404fab4e23b6d34bc6696a6a312dd92821332385e5af7c01c421351", BackupEngineKt.sha256(stream, () -> Unit.INSTANCE));
    }
    @Test public void nameConflictPreservesExtensionAndUsesFreeName() {
        assertEquals("IMG_001 (2).JPG", BackupEngineKt.uniqueName("IMG_001.JPG", java.util.Set.of("img_001.jpg", "IMG_001 (1).JPG")));
    }
    @Test public void unusedFilenameIsPreserved() {
        assertEquals("CAMERA.DNG", BackupEngineKt.uniqueName("CAMERA.DNG", java.util.Set.of("OTHER.DNG")));
    }
}
