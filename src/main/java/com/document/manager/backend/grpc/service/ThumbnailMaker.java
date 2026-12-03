package com.document.manager.backend.grpc.service;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.Optional;

/**
 * Turns an image into a small JPEG, with the formats the JDK reads (JPEG, PNG, GIF, BMP,
 * TIFF). Big images are decoded at a reduced resolution, so memory stays proportional to the
 * thumbnail rather than to the photo. Phone photos are turned upright from their EXIF
 * orientation, as browsers display them.
 */
final class ThumbnailMaker {

    // Beyond this, the image is not decoded at all (a few bytes can claim huge dimensions)
    static final long MAX_PIXELS = 200_000_000L;
    // Decoders allocate whole rows before subsampling: a very long side alone exhausts memory
    static final int MAX_SIDE = 30_000;
    private static final float JPEG_QUALITY = 0.82f;
    private static final int EXIF_ORIENTATION_TAG = 0x0112;

    private ThumbnailMaker() {
    }

    /**
     * JPEG whose longest side is at most {@code maxSide} pixels (smaller images keep their
     * size). Empty when the bytes are not an image the JDK can read, or one too big.
     *
     * @throws IOException when the image is damaged
     */
    static Optional<byte[]> make(final byte[] source, final int maxSide) throws IOException {
        final BufferedImage image;
        try (ImageInputStream input = new MemoryCacheImageInputStream(new ByteArrayInputStream(source))) {
            final Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                return Optional.empty();
            }
            final ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                final int width = reader.getWidth(0);
                final int height = reader.getHeight(0);
                if (width > MAX_SIDE || height > MAX_SIDE || (long) width * height > MAX_PIXELS) {
                    return Optional.empty();
                }
                // Decode at about twice the target size: enough for a smooth downscale
                final int step = Math.max(1, Math.max(width, height) / (maxSide * 2));
                final ImageReadParam param = reader.getDefaultReadParam();
                param.setSourceSubsampling(step, step, 0, 0);
                image = reader.read(0, param);
            } finally {
                reader.dispose();
            }
        }
        final int orientation = "jpeg".equals(formatOf(source)) ? exifOrientation(source) : 1;
        return Optional.of(encodeJpeg(resize(image, orientation, maxSide)));
    }

    private static String formatOf(final byte[] source) {
        return source.length > 2 && (source[0] & 0xFF) == 0xFF && (source[1] & 0xFF) == 0xD8 ? "jpeg" : "other";
    }

    /**
     * Scales the image down and turns it upright. Transparent areas become white.
     */
    static BufferedImage resize(final BufferedImage image, final int orientation, final int maxSide) {
        final int width = image.getWidth();
        final int height = image.getHeight();
        final boolean sideways = orientation >= 5 && orientation <= 8;
        final double scale = Math.min(1.0, (double) maxSide / Math.max(width, height));
        final int outWidth = Math.max(1, (int) Math.round((sideways ? height : width) * scale));
        final int outHeight = Math.max(1, (int) Math.round((sideways ? width : height) * scale));

        final AffineTransform transform = AffineTransform.getScaleInstance(scale, scale);
        transform.concatenate(orientationTransform(orientation, width, height));

        final BufferedImage result = new BufferedImage(outWidth, outHeight, BufferedImage.TYPE_INT_RGB);
        final Graphics2D graphics = result.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, outWidth, outHeight);
            graphics.drawImage(image, transform, null);
        } finally {
            graphics.dispose();
        }
        return result;
    }

    /**
     * Maps the stored pixels to the upright picture, for the 8 EXIF orientations.
     */
    private static AffineTransform orientationTransform(final int orientation, final int width, final int height) {
        final AffineTransform transform = new AffineTransform();
        switch (orientation) {
            case 2 -> { // mirrored
                transform.translate(width, 0);
                transform.scale(-1, 1);
            }
            case 3 -> { // upside down
                transform.translate(width, height);
                transform.rotate(Math.PI);
            }
            case 4 -> { // mirrored upside down
                transform.translate(0, height);
                transform.scale(1, -1);
            }
            case 5 -> { // mirrored, turned left
                transform.rotate(Math.PI / 2);
                transform.scale(1, -1);
            }
            case 6 -> { // turned left: rotate clockwise
                transform.translate(height, 0);
                transform.rotate(Math.PI / 2);
            }
            case 7 -> { // mirrored, turned right
                transform.translate(height, width);
                transform.rotate(Math.PI / 2);
                transform.scale(-1, 1);
            }
            case 8 -> { // turned right: rotate counter-clockwise
                transform.translate(0, width);
                transform.rotate(-Math.PI / 2);
            }
            default -> {
                // 1 or unknown: already upright
            }
        }
        return transform;
    }

    private static byte[] encodeJpeg(final BufferedImage image) throws IOException {
        final ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ImageOutputStream output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            final ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(JPEG_QUALITY);
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    /**
     * EXIF orientation of a JPEG (1 to 8), 1 when it has none. Reads the APP1 segment by
     * hand: the JDK has no EXIF support.
     */
    static int exifOrientation(final byte[] jpeg) {
        int position = 2; // after the start of image marker
        while (position + 4 <= jpeg.length) {
            if ((jpeg[position] & 0xFF) != 0xFF) {
                return 1;
            }
            final int marker = jpeg[position + 1] & 0xFF;
            if (marker == 0xDA || marker == 0xD9) { // image data or end: no EXIF before
                return 1;
            }
            final int length = readUnsigned(jpeg, position + 2, 2, false);
            final int start = position + 4;
            final int end = position + 2 + length;
            if (length < 2 || end > jpeg.length) {
                return 1;
            }
            if (marker == 0xE1 && end - start > 14 && isExifHeader(jpeg, start)) {
                return tiffOrientation(jpeg, start + 6, end);
            }
            position = end;
        }
        return 1;
    }

    private static boolean isExifHeader(final byte[] bytes, final int start) {
        return bytes[start] == 'E' && bytes[start + 1] == 'x' && bytes[start + 2] == 'i' && bytes[start + 3] == 'f'
                && bytes[start + 4] == 0 && bytes[start + 5] == 0;
    }

    // TIFF structure inside APP1: byte order, then the first directory of 12-byte entries
    private static int tiffOrientation(final byte[] bytes, final int tiff, final int end) {
        final boolean littleEndian;
        if (bytes[tiff] == 'I' && bytes[tiff + 1] == 'I') {
            littleEndian = true;
        } else if (bytes[tiff] == 'M' && bytes[tiff + 1] == 'M') {
            littleEndian = false;
        } else {
            return 1;
        }
        final long directory = tiff + Integer.toUnsignedLong(readUnsigned(bytes, tiff + 4, 4, littleEndian));
        if (directory + 2 > end) {
            return 1;
        }
        final int entries = readUnsigned(bytes, (int) directory, 2, littleEndian);
        for (int i = 0; i < entries; i++) {
            final int entry = (int) directory + 2 + 12 * i;
            if (entry + 12 > end) {
                return 1;
            }
            if (readUnsigned(bytes, entry, 2, littleEndian) == EXIF_ORIENTATION_TAG) {
                final int value = readUnsigned(bytes, entry + 8, 2, littleEndian);
                return value >= 1 && value <= 8 ? value : 1;
            }
        }
        return 1;
    }

    private static int readUnsigned(final byte[] bytes, final int offset, final int length, final boolean littleEndian) {
        int value = 0;
        for (int i = 0; i < length; i++) {
            final int b = bytes[offset + (littleEndian ? length - 1 - i : i)] & 0xFF;
            value = (value << 8) | b;
        }
        return value;
    }
}
