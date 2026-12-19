package com.apexbank.modules.customer.application.photo;

import com.apexbank.shared.exception.ApexBankException;
import com.twelvemonkeys.imageio.plugins.webp.WebPImageReaderSpi;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class ProfilePhotoImages {
    private static final int MAX_SIDE = 8192;
    private static final int MAX_PIXELS = 16_000_000;
    private static final int OUTPUT_SIDE = 1024;
    private final Semaphore decoders = new Semaphore(2);

    public Validated normalize(InputStream stream, String declaredType) {
        if (!decoders.tryAcquire()) {
            throw new ApexBankException("PROFILE_PHOTO_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Profile photo processing is temporarily unavailable.");
        }
        try {
            byte[] input = stream.readNBytes(ProfilePhotoStorage.MAX_BYTES + 1);
            if (input.length > ProfilePhotoStorage.MAX_BYTES) {
                throw new ApexBankException("PROFILE_PHOTO_TOO_LARGE", HttpStatus.CONTENT_TOO_LARGE,
                        "Profile photos must be at most 2,097,152 bytes.");
            }
            if (input.length == 0) {
                throw invalidImage();
            }
            var format = StaticPhotoContainer.format(input);
            if (declaredType != null && !declaredType.equals("application/octet-stream")
                    && !declaredType.equals(format.mime)) {
                throw unsupportedImage();
            }
            var image = StaticPhotoContainer.inspect(input, format);
            BufferedImage decoded = readImage(image, format);
            try {
                for (int longest = OUTPUT_SIDE; longest >= 128; longest = longest * 3 / 4) {
                    byte[] output = encode(decoded, image.orientation(), longest);
                    if (output.length <= ProfilePhotoStorage.MAX_BYTES) {
                        return new Validated(output, sha256(input));
                    }
                }
                throw invalidImage();
            } finally {
                decoded.flush();
            }
        } catch (IOException | IllegalArgumentException | IndexOutOfBoundsException invalid) {
            throw invalidImage();
        } finally {
            decoders.release();
        }
    }

    private static BufferedImage readImage(StaticPhotoContainer.Image image, StaticPhotoContainer.Format format)
            throws IOException {
        // Explicit WebP SPI selection also works with the Spring Boot nested-jar class loader.
        ImageReader reader = format == StaticPhotoContainer.Format.WEBP
                ? new WebPImageReaderSpi().createReaderInstance()
                : ImageIO.getImageReadersByFormatName(format.name()).next();
        AtomicBoolean warning = new AtomicBoolean();
        reader.addIIOReadWarningListener((source, message) -> warning.set(true));
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(image.bytes()))) {
            reader.setInput(input, false, true);
            if (reader.getWidth(0) != image.width() || reader.getHeight(0) != image.height()
                    || reader.getNumImages(true) != 1) {
                throw invalidImage();
            }
            ImageReadParam param = reader.getDefaultReadParam();
            BufferedImage decoded = reader.read(0, param);
            if (decoded == null || decoded.getWidth() != image.width() || decoded.getHeight() != image.height()
                    || warning.get()) {
                throw invalidImage();
            }
            return decoded;
        } finally {
            reader.dispose();
        }
    }

    private static byte[] encode(BufferedImage input, int orientation, int longest) throws IOException {
        int width = input.getWidth();
        int height = input.getHeight();
        double scale = Math.min(1.0, (double) longest / Math.max(width, height));
        int outWidth = Math.max(1, (int) Math.round(width * scale));
        int outHeight = Math.max(1, (int) Math.round(height * scale));
        boolean swapAxes = orientation >= 5;
        var jpeg = new BufferedImage(swapAxes ? outHeight : outWidth, swapAxes ? outWidth : outHeight,
                BufferedImage.TYPE_INT_RGB);
        var graphics = jpeg.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, jpeg.getWidth(), jpeg.getHeight());
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.transform(orientation(orientation, outWidth, outHeight));
            graphics.drawImage(input, 0, 0, outWidth, outHeight, null);
        } finally {
            graphics.dispose();
        }
        var writer = ImageIO.getImageWritersByFormatName("JPEG").next();
        var buffer = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(buffer)) {
            writer.setOutput(output);
            var params = writer.getDefaultWriteParam();
            params.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            params.setCompressionQuality(0.90f);
            writer.write(null, new IIOImage(jpeg, null, null), params);
        } finally {
            writer.dispose();
            jpeg.flush();
        }
        return buffer.toByteArray();
    }

    private static AffineTransform orientation(int rotation, int width, int height) {
        return switch (rotation) {
            case 2 -> new AffineTransform(-1, 0, 0, 1, width, 0);
            case 3 -> new AffineTransform(-1, 0, 0, -1, width, height);
            case 4 -> new AffineTransform(1, 0, 0, -1, 0, height);
            case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);
            case 6 -> new AffineTransform(0, 1, -1, 0, height, 0);
            case 7 -> new AffineTransform(0, -1, -1, 0, height, width);
            case 8 -> new AffineTransform(0, -1, 1, 0, 0, width);
            default -> new AffineTransform();
        };
    }

    static void checkDimensions(int width, int height) {
        if (width < 1 || width > MAX_SIDE || height < 1 || height > MAX_SIDE || (long) width * height > MAX_PIXELS) {
            throw invalidImage();
        }
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    static ApexBankException invalidImage() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid profile photo.");
    }

    static ApexBankException unsupportedImage() {
        return new ApexBankException("UNSUPPORTED_MEDIA_TYPE", HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "Profile photos must be static JPEG, PNG or WebP images.");
    }

    public record Validated(byte[] jpeg, String originalDigest) {
        @Override
        public String toString() {
            return "ValidatedProfilePhoto[REDACTED]";
        }
    }
}
