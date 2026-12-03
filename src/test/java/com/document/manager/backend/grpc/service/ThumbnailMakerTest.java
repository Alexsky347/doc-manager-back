package com.document.manager.backend.grpc.service;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ThumbnailMakerTest {

    private static byte[] png(final int width, final int height, final int type) throws IOException {
        final BufferedImage image = new BufferedImage(width, height, type);
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }

    private static BufferedImage decode(final byte[] jpeg) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(jpeg));
    }

    private static boolean isRed(final int rgb) {
        final Color color = new Color(rgb);
        return color.getRed() > 200 && color.getGreen() < 60 && color.getBlue() < 60;
    }

    @Test
    void bigImagesAreScaledDownKeepingTheirShape() throws IOException {
        final BufferedImage thumbnail = decode(ThumbnailMaker.make(png(3000, 1500, BufferedImage.TYPE_INT_RGB), 640).orElseThrow());

        assertEquals(640, thumbnail.getWidth());
        assertEquals(320, thumbnail.getHeight());
    }

    @Test
    void smallImagesKeepTheirSize() throws IOException {
        final BufferedImage thumbnail = decode(ThumbnailMaker.make(png(100, 50, BufferedImage.TYPE_INT_RGB), 640).orElseThrow());

        assertEquals(100, thumbnail.getWidth());
        assertEquals(50, thumbnail.getHeight());
    }

    @Test
    void transparencyBecomesWhite() throws IOException {
        final BufferedImage thumbnail = decode(ThumbnailMaker.make(png(10, 10, BufferedImage.TYPE_INT_ARGB), 640).orElseThrow());

        final Color corner = new Color(thumbnail.getRGB(0, 0));
        assertTrue(corner.getRed() > 240 && corner.getGreen() > 240 && corner.getBlue() > 240, "white, not black");
    }

    @Test
    void whatIsNotAnImageGetsNoThumbnail() throws IOException {
        assertTrue(ThumbnailMaker.make("just some text".getBytes(StandardCharsets.UTF_8), 640).isEmpty());
    }

    @Test
    void photosTakenSidewaysAreTurnedUpright() {
        // Stored 40x20 with a red top-left corner; orientation 6: display rotated clockwise
        final BufferedImage stored = new BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB);
        stored.setRGB(0, 0, Color.RED.getRGB());
        stored.setRGB(1, 0, Color.RED.getRGB());
        stored.setRGB(0, 1, Color.RED.getRGB());
        stored.setRGB(1, 1, Color.RED.getRGB());

        final BufferedImage clockwise = ThumbnailMaker.resize(stored, 6, 640);
        assertEquals(20, clockwise.getWidth());
        assertEquals(40, clockwise.getHeight());
        assertTrue(isRed(clockwise.getRGB(19, 0)), "top-left corner moves to the top right");

        final BufferedImage counterClockwise = ThumbnailMaker.resize(stored, 8, 640);
        assertTrue(isRed(counterClockwise.getRGB(0, 39)), "top-left corner moves to the bottom left");

        final BufferedImage upsideDown = ThumbnailMaker.resize(stored, 3, 640);
        assertTrue(isRed(upsideDown.getRGB(39, 19)), "top-left corner moves to the bottom right");
    }

    // JPEG start, then an APP1 segment holding a TIFF directory with only the orientation
    private static byte[] jpegWithOrientation(final int orientation, final boolean littleEndian) {
        final byte[] tiff = littleEndian
                ? new byte[]{'I', 'I', 42, 0, 8, 0, 0, 0, 1, 0, 0x12, 0x01, 3, 0, 1, 0, 0, 0, (byte) orientation, 0, 0, 0}
                : new byte[]{'M', 'M', 0, 42, 0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, (byte) orientation, 0, 0};
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.writeBytes(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE1});
        final int length = 2 + 6 + tiff.length;
        bytes.write(length >> 8);
        bytes.write(length & 0xFF);
        bytes.writeBytes(new byte[]{'E', 'x', 'i', 'f', 0, 0});
        bytes.writeBytes(tiff);
        bytes.writeBytes(new byte[]{(byte) 0xFF, (byte) 0xDA, 0, 2});
        return bytes.toByteArray();
    }

    @Test
    void exifOrientationIsReadInBothByteOrders() {
        assertEquals(6, ThumbnailMaker.exifOrientation(jpegWithOrientation(6, true)));
        assertEquals(8, ThumbnailMaker.exifOrientation(jpegWithOrientation(8, false)));
    }

    @Test
    void missingOrBrokenExifMeansUpright() {
        assertEquals(1, ThumbnailMaker.exifOrientation(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xDA, 0, 2}));
        assertEquals(1, ThumbnailMaker.exifOrientation(jpegWithOrientation(42, true)));
        final byte[] truncated = jpegWithOrientation(6, true);
        assertEquals(1, ThumbnailMaker.exifOrientation(java.util.Arrays.copyOf(truncated, 12)));
    }

    /**
     * PNG made of its header only: it declares the size without the pixels.
     */
    private static byte[] pngHeader(final int width, final int height) {
        final ByteBuffer header = ByteBuffer.allocate(13)
                .putInt(width)
                .putInt(height)
                .put((byte) 16) // bit depth
                .put((byte) 6) // RGBA
                .put((byte) 0)
                .put((byte) 0)
                .put((byte) 0);
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.writeBytes(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        bytes.writeBytes(pngChunk("IHDR", header.array()));
        bytes.writeBytes(pngChunk("IEND", new byte[0]));
        return bytes.toByteArray();
    }

    private static byte[] pngChunk(final String type, final byte[] data) {
        final byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
        final CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        return ByteBuffer.allocate(12 + data.length)
                .putInt(data.length)
                .put(typeBytes)
                .put(data)
                .putInt((int) crc.getValue())
                .array();
    }

    @Test
    void make_WhenOneSideIsOverMaxSide_ExpectNoThumbnail() throws IOException {
        // 100,000 pixels in all, but one row of 100,000 16-bit RGBA pixels would need 800 KB per
        // row: decoders allocate rows before subsampling
        assertTrue(ThumbnailMaker.make(pngHeader(ThumbnailMaker.MAX_SIDE + 1, 1), 640).isEmpty());
        assertTrue(ThumbnailMaker.make(pngHeader(1, ThumbnailMaker.MAX_SIDE + 1), 640).isEmpty());
    }
}
