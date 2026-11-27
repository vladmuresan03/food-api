package com.foodfinder.journal;

import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.IIOImage;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;

final class JournalImage {
    static final int MAX_BYTES = 5 * 1024 * 1024;
    static final long MAX_PIXELS = 16_000_000;
    record Prepared(byte[] bytes, int width, int height, String originalHash, String storedHash) { }
    private JournalImage() { }

    static Prepared prepare(String base64) {
        final byte[] original;
        try { original = Base64.getDecoder().decode(base64); }
        catch (IllegalArgumentException e) { throw new JournalException(400, "Invalid image encoding"); }
        if (original.length == 0 || original.length > MAX_BYTES)
            throw new JournalException(413, "Photo must be at most 5 MiB");
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(original))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new JournalException(400, "A valid JPEG is required");
            var reader = readers.next();
            try {
                if (!reader.getFormatName().equalsIgnoreCase("JPEG"))
                    throw new JournalException(400, "A JPEG photo is required");
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width < 1 || height < 1 || (long) width * height > MAX_PIXELS)
                    throw new JournalException(413, "Photo dimensions exceed 16 megapixels");
                BufferedImage decoded = reader.read(0);
                double ratio = Math.min(1.0, 1600.0 / Math.max(width, height));
                int targetWidth = Math.max(1, (int) Math.round(width * ratio));
                int targetHeight = Math.max(1, (int) Math.round(height * ratio));
                // Re-encode pixel data only: EXIF, GPS, comments and source
                // metadata never leave this boundary. Native clients flatten
                // orientation before upload.
                var clean = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB);
                var graphics = clean.createGraphics();
                try {
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    graphics.drawImage(decoded, 0, 0, targetWidth, targetHeight, null);
                } finally { graphics.dispose(); decoded.flush(); }
                var output = new ByteArrayOutputStream();
                var writer = ImageIO.getImageWritersByFormatName("JPEG").next();
                try (var stream = new MemoryCacheImageOutputStream(output)) {
                    writer.setOutput(stream);
                    var settings = writer.getDefaultWriteParam();
                    settings.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                    settings.setCompressionQuality(0.88f);
                    writer.write(null, new IIOImage(clean, null, null), settings);
                } finally { writer.dispose(); clean.flush(); }
                byte[] bytes = output.toByteArray();
                if (bytes.length > MAX_BYTES) throw new JournalException(413, "Photo is too large");
                return new Prepared(bytes, targetWidth, targetHeight, hash(original), hash(bytes));
            } finally { reader.dispose(); }
        } catch (JournalException e) { throw e; }
        catch (Exception e) { throw new JournalException(400, "Could not decode JPEG photo"); }
    }

    static String hash(byte[] bytes) { return HexFormat.of().formatHex(digest().digest(bytes)); }
    static String hash(String value) { return hash(value.getBytes(StandardCharsets.UTF_8)); }
    static String requestHash(JournalDtos.Submit value, String originalImageHash) {
        var digest = digest();
        for (String field : new String[]{value.id().toString(), value.locationId(),
                value.dishId() == null ? "" : value.dishId(), value.declaredDishName(),
                value.visitedOn().toString(), originalImageHash}) {
            byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
            digest.update(bytes);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
