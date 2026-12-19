package com.apexbank.modules.customer.application.photo;

import com.apexbank.shared.exception.ApexBankException;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProfilePhotoImagesTest {
    private static final byte[] WEBP = Base64.getDecoder().decode(
            "UklGRh4AAABXRUJQVlA4TBEAAAAvAAAAAAfQ//73v/+BiOh/AAA=");
    private final ProfilePhotoImages images = new ProfilePhotoImages();

    @ParameterizedTest
    @ValueSource(strings = {"jpeg", "png", "webp"})
    void validatesAndReencodesActualFormat(String format) throws Exception {
        byte[] original = format.equals("webp") ? WEBP : image(format, 7, 5, Color.BLUE);
        byte[] normalized = normalize(original, "image/" + format).jpeg();
        assertThat(normalized).startsWith((byte) 255, (byte) 216);
        assertThat(ImageIO.read(new ByteArrayInputStream(normalized))).isNotNull();
        assertThat(normalize(original, "application/octet-stream").originalDigest())
                .isEqualTo(ProfilePhotoImages.sha256(original));
        reject(original, "image/gif", HttpStatus.UNSUPPORTED_MEDIA_TYPE);
    }

    @Test
    void countsActualBytesAtTheInclusiveLimitWithoutConsultingStreamLength() throws Exception {
        byte[] original = image("png", 2, 2, Color.BLUE);
        byte[] atLimit = insert(original, 33,
                chunk("npAd", new byte[ProfilePhotoStorage.MAX_BYTES - original.length - 12]));
        assertThat(atLimit).hasSize(2_097_152);
        assertThat(images.normalize(new ByteArrayInputStream(atLimit) {
            @Override public int available() { return 0; }
        }, "image/png").jpeg()).isNotEmpty();
        reject(Arrays.copyOf(atLimit, atLimit.length + 1), "image/png", HttpStatus.CONTENT_TOO_LARGE);
    }

    @Test
    void rejectsEmptyUnrecognizedTruncatedAndMultipleFrames() throws Exception {
        reject(new byte[0], null, HttpStatus.BAD_REQUEST);
        reject("not an image".getBytes(StandardCharsets.US_ASCII), "image/jpeg", HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        byte[] jpeg = image("jpeg", 9, 11, Color.BLUE);
        reject(Arrays.copyOf(jpeg, jpeg.length - 2), null, HttpStatus.BAD_REQUEST);
        byte[] concatenated = new byte[jpeg.length * 2];
        System.arraycopy(jpeg, 0, concatenated, 0, jpeg.length);
        System.arraycopy(jpeg, 0, concatenated, jpeg.length, jpeg.length);
        reject(concatenated, null, HttpStatus.BAD_REQUEST);
        byte[] png = image("png", 2, 3, Color.BLUE);
        reject(Arrays.copyOf(png, png.length - 1), null, HttpStatus.BAD_REQUEST);
        reject(insert(png, 33, chunk("acTL", ByteBuffer.allocate(8).putInt(2).array())), null, HttpStatus.BAD_REQUEST);
        reject(Arrays.copyOf(WEBP, WEBP.length - 1), null, HttpStatus.BAD_REQUEST);
        byte[] animated = new byte[30];
        System.arraycopy(WEBP, 0, animated, 0, 12);
        animated[4] = 22;
        System.arraycopy("VP8X".getBytes(StandardCharsets.US_ASCII), 0, animated, 12, 4);
        animated[16] = 10;
        animated[20] = 2;
        reject(animated, "image/webp", HttpStatus.BAD_REQUEST);
    }

    @Test
    void rejectsUnsafeDeclaredDimensionsAndCorruptData() throws Exception {
        byte[] png = image("png", 2, 3, Color.BLUE);
        for (int[] size : new int[][]{{8193, 1}, {4096, 4096}, {Integer.MAX_VALUE, Integer.MAX_VALUE}}) {
            byte[] data = Arrays.copyOfRange(png, 16, 29);
            ByteBuffer.wrap(data).putInt(size[0]).putInt(size[1]);
            byte[] bad = png.clone();
            System.arraycopy(chunk("IHDR", data), 0, bad, 8, 25);
            reject(bad, null, HttpStatus.BAD_REQUEST);
        }
        png[44] ^= 1;
        reject(png, "image/png", HttpStatus.BAD_REQUEST);
    }

    @Test
    void normalizesOrientationAlphaAndDimensionsAndStripsExif() throws Exception {
        byte[] jpeg = image("jpeg", 1300, 650, Color.BLUE);
        byte[] exif = Base64.getDecoder().decode("RXhpZgAASUkqAAgAAAABABIBAwABAAAABgAAAAAAAAA=");
        var segment = ByteBuffer.allocate(exif.length + 4).putShort((short) 0xffe1)
                .putShort((short) (exif.length + 2)).put(exif).array();
        byte[] output = normalize(insert(jpeg, 2, segment), null).jpeg();
        BufferedImage oriented = ImageIO.read(new ByteArrayInputStream(output));
        assertThat(oriented.getWidth()).isEqualTo(512);
        assertThat(oriented.getHeight()).isEqualTo(1024);
        assertThat(new String(output, StandardCharsets.ISO_8859_1)).doesNotContain("Exif");
        var transparent = normalize(image("png", 7, 5, new Color(255, 0, 0, 0)), null);
        BufferedImage flattened = ImageIO.read(new ByteArrayInputStream(transparent.jpeg()));
        assertThat(flattened.getWidth()).isEqualTo(7);
        assertThat(flattened.getHeight()).isEqualTo(5);
        assertThat(flattened.getRGB(0, 0)).isEqualTo(Color.WHITE.getRGB());
    }

    private ProfilePhotoImages.Validated normalize(byte[] bytes, String type) {
        return images.normalize(new ByteArrayInputStream(bytes), type);
    }

    private void reject(byte[] bytes, String type, HttpStatus status) {
        assertThatThrownBy(() -> normalize(bytes, type)).isInstanceOfSatisfying(ApexBankException.class,
                error -> assertThat(error.getStatus()).isEqualTo(status));
    }

    public static byte[] image(String format, int width, int height, Color color) throws IOException {
        var image = new BufferedImage(width, height, format.equals("png") ? BufferedImage.TYPE_INT_ARGB
                : BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(color);
        graphics.fillRect(0, 0, width, height);
        graphics.dispose();
        var output = new ByteArrayOutputStream();
        assertThat(ImageIO.write(image, format, output)).isTrue();
        return output.toByteArray();
    }

    private static byte[] insert(byte[] original, int offset, byte[] inserted) {
        var output = new ByteArrayOutputStream();
        output.write(original, 0, offset);
        output.writeBytes(inserted);
        output.write(original, offset, original.length - offset);
        return output.toByteArray();
    }

    private static byte[] chunk(String name, byte[] data) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(buffer)) {
            byte[] type = name.getBytes(StandardCharsets.US_ASCII);
            var crc = new CRC32();
            crc.update(type);
            crc.update(data);
            output.writeInt(data.length);
            output.write(type);
            output.write(data);
            output.writeInt((int) crc.getValue());
        }
        return buffer.toByteArray();
    }
}
