package com.apexbank.modules.customer.application.photo;

import static com.apexbank.modules.customer.application.photo.ProfilePhotoImages.checkDimensions;
import static com.apexbank.modules.customer.application.photo.ProfilePhotoImages.invalidImage;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/** Checks framing independently of ImageIO's recovery behavior and removes unneeded metadata before decoding. */
final class StaticPhotoContainer {
    private static final byte[] PNG_SIGNATURE = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
    private static final int[] ADAM7_X = {0, 4, 0, 2, 0, 1, 0};
    private static final int[] ADAM7_Y = {0, 0, 4, 0, 2, 0, 1};
    private static final int[] ADAM7_DX = {8, 8, 4, 4, 2, 2, 1};
    private static final int[] ADAM7_DY = {8, 8, 8, 4, 4, 2, 2};

    private StaticPhotoContainer() {}

    enum Format {
        JPEG("image/jpeg"), PNG("image/png"), WEBP("image/webp");

        final String mime;

        Format(String mime) {
            this.mime = mime;
        }
    }

    record Image(byte[] bytes, int width, int height, int orientation) {}

    static Format format(byte[] bytes) {
        if (bytes.length >= 2 && u8(bytes, 0) == 255 && u8(bytes, 1) == 216) {
            return Format.JPEG;
        }
        if (bytes.length >= PNG_SIGNATURE.length && Arrays.equals(bytes, 0, PNG_SIGNATURE.length,
                PNG_SIGNATURE, 0, PNG_SIGNATURE.length)) {
            return Format.PNG;
        }
        if (isAscii(bytes, 0, "RIFF") && isAscii(bytes, 8, "WEBP")) {
            return Format.WEBP;
        }
        throw ProfilePhotoImages.unsupportedImage();
    }

    static Image inspect(byte[] bytes, Format format) {
        return switch (format) {
            case JPEG -> jpeg(bytes);
            case PNG -> png(bytes);
            case WEBP -> webp(bytes);
        };
    }

    private static Image jpeg(byte[] bytes) {
        ByteArrayOutputStream clean = new ByteArrayOutputStream(bytes.length);
        clean.writeBytes(new byte[]{(byte) 255, (byte) 216});
        int offset = 2;
        int width = 0;
        int height = 0;
        int orientation = 1;
        int scans = 0;
        boolean exif = false;
        while (offset < bytes.length) {
            int start = offset;
            require(u8(bytes, offset++) == 255);
            int marker;
            do {
                require(offset < bytes.length);
                marker = u8(bytes, offset++);
            } while (marker == 255);
            if (marker == 217) {
                require(offset == bytes.length && width > 0 && scans > 0);
                clean.write(bytes, start, offset - start);
                return new Image(clean.toByteArray(), width, height, orientation);
            }
            require(marker >= 192 && marker != 216 && (marker < 208 || marker > 215));
            require(offset + 2 <= bytes.length);
            int length = big16(bytes, offset);
            require(length >= 2 && length <= bytes.length - offset);
            int segment = offset + 2;
            int end = offset + length;
            if (marker == 192 || marker == 193 || marker == 194) {
                require(width == 0 && scans == 0 && length >= 11 && u8(bytes, segment) == 8);
                height = big16(bytes, segment + 1);
                width = big16(bytes, segment + 3);
                int components = u8(bytes, segment + 5);
                require((components == 1 || components == 3 || components == 4) && length == 8 + 3 * components);
                checkDimensions(width, height);
            } else if (marker == 225 && length >= 8 && isAscii(bytes, segment, "Exif\0\0")) {
                require(!exif);
                exif = true;
                orientation = exifOrientation(bytes, segment + 6, end);
            } else if (marker == 226 && length >= 6 && isAscii(bytes, segment, "MPF\0")) {
                throw invalidImage();
            } else if (marker == 218) {
                require(width > 0 && ++scans <= 128 && length >= 8);
                end = jpegScanEnd(bytes, end);
            } else {
                require(marker == 196 || marker == 219 || marker == 221 || marker >= 224 && marker <= 239
                        || marker == 254);
            }
            if (marker < 224 || marker == 238 && length == 14 && isAscii(bytes, segment, "Adobe")) {
                clean.write(bytes, start, end - start);
            }
            offset = end;
        }
        throw invalidImage();
    }

    private static int jpegScanEnd(byte[] bytes, int offset) {
        require(offset < bytes.length);
        for (int cursor = offset; cursor < bytes.length;) {
            if (u8(bytes, cursor++) != 255) {
                continue;
            }
            int start = cursor - 1;
            int marker;
            do {
                require(cursor < bytes.length);
                marker = u8(bytes, cursor++);
            } while (marker == 255);
            if (marker != 0 && (marker < 208 || marker > 215)) {
                require(start > offset);
                return start;
            }
        }
        throw invalidImage();
    }

    private static Image png(byte[] bytes) {
        var clean = new ByteArrayOutputStream(bytes.length);
        clean.writeBytes(PNG_SIGNATURE);
        var compressed = new ByteArrayOutputStream();
        var crc = new CRC32();
        PngHeader header = null;
        int orientation = 1;
        boolean exif = false;
        boolean transparency = false;
        int palette = 0;
        boolean endedData = false;
        for (int offset = PNG_SIGNATURE.length; offset < bytes.length;) {
            require(bytes.length - offset >= 12);
            int length = big32(bytes, offset);
            require(length >= 0 && length <= bytes.length - offset - 12);
            int typeOffset = offset + 4;
            int data = offset + 8;
            int end = data + length;
            String type = new String(bytes, typeOffset, 4, StandardCharsets.US_ASCII);
            require(isPngChunkName(bytes, typeOffset));
            crc.reset();
            crc.update(bytes, typeOffset, length + 4);
            require((int) crc.getValue() == big32(bytes, end));
            require(header != null || type.equals("IHDR"));
            endedData |= compressed.size() > 0 && !type.equals("IDAT");
            boolean keep = true;
            switch (type) {
                case "IHDR" -> {
                    require(header == null && length == 13);
                    header = pngHeader(bytes, data);
                }
                case "PLTE" -> {
                    require(!endedData && compressed.size() == 0 && palette == 0 && !transparency
                            && header.color() != 0 && header.color() != 4
                            && length > 0 && length <= 768 && length % 3 == 0);
                    palette = length / 3;
                    require(header.color() != 3 || palette <= (1 << header.depth()));
                }
                case "tRNS" -> {
                    require(!endedData && compressed.size() == 0 && !transparency);
                    require(switch (header.color()) {
                        case 0 -> length == 2;
                        case 2 -> length == 6;
                        case 3 -> length > 0 && length <= palette;
                        default -> false;
                    });
                    transparency = true;
                }
                case "IDAT" -> {
                    require(!endedData && (header.color() != 3 || palette > 0));
                    compressed.write(bytes, data, length);
                }
                case "IEND" -> {
                    require(length == 0 && end + 4 == bytes.length && compressed.size() > 0);
                    validatePngData(header, compressed.toByteArray());
                    clean.write(bytes, offset, length + 12);
                    return new Image(clean.toByteArray(), header.width(), header.height(), orientation);
                }
                case "eXIf" -> {
                    require(!exif);
                    exif = true;
                    orientation = exifOrientation(bytes, data, end);
                    keep = false;
                }
                case "acTL", "fcTL", "fdAT" -> throw invalidImage();
                default -> {
                    require(Character.isLowerCase(type.charAt(0)));
                    keep = false;
                }
            }
            if (keep) {
                clean.write(bytes, offset, length + 12);
            }
            offset = end + 4;
        }
        throw invalidImage();
    }

    private static boolean isPngChunkName(byte[] bytes, int offset) {
        for (int index = 0; index < 4; index++) {
            int value = u8(bytes, offset + index);
            boolean upper = value >= 'A' && value <= 'Z';
            if (!upper && (index == 2 || value < 'a' || value > 'z')) {
                return false;
            }
        }
        return true;
    }

    private static PngHeader pngHeader(byte[] bytes, int offset) {
        int width = big32(bytes, offset);
        int height = big32(bytes, offset + 4);
        checkDimensions(width, height);
        int depth = u8(bytes, offset + 8);
        int color = u8(bytes, offset + 9);
        int interlace = u8(bytes, offset + 12);
        require(u8(bytes, offset + 10) == 0 && u8(bytes, offset + 11) == 0 && interlace <= 1);
        int channels = switch (color) {
            case 0 -> 1;
            case 2 -> 3;
            case 3 -> 1;
            case 4 -> 2;
            case 6 -> 4;
            default -> throw invalidImage();
        };
        require(depth == 8 || depth == 16 && color != 3
                || (depth == 1 || depth == 2 || depth == 4) && (color == 0 || color == 3));
        return new PngHeader(width, height, depth, channels, color, interlace == 1);
    }

    private static void validatePngData(PngHeader header, byte[] data) {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(data);
            byte[] row = new byte[1 + header.width() * header.depth() * header.channels() / 8 + 1];
            if (header.interlaced()) {
                for (int pass = 0; pass < ADAM7_X.length; pass++) {
                    int width = (header.width() + ADAM7_DX[pass] - 1 - ADAM7_X[pass]) / ADAM7_DX[pass];
                    int height = (header.height() + ADAM7_DY[pass] - 1 - ADAM7_Y[pass]) / ADAM7_DY[pass];
                    validatePngRows(header, inflater, row, width, height);
                }
            } else {
                validatePngRows(header, inflater, row, header.width(), header.height());
            }
            require(inflater.inflate(row, 0, 1) == 0 && inflater.finished() && inflater.getRemaining() == 0);
        } catch (DataFormatException badDeflate) {
            throw invalidImage();
        } finally {
            inflater.end();
        }
    }

    private static void validatePngRows(PngHeader header, Inflater inflater, byte[] row, int width, int height)
            throws DataFormatException {
        if (width == 0) {
            return;
        }
        int bytes = 1 + (width * header.depth() * header.channels() + 7) / 8;
        for (int remaining = height; remaining > 0; remaining--) {
            for (int offset = 0; offset < bytes;) {
                int count = inflater.inflate(row, offset, bytes - offset);
                require(count > 0);
                offset += count;
            }
            require(u8(row, 0) <= 4);
        }
    }

    private record PngHeader(int width, int height, int depth, int channels, int color, boolean interlaced) {}

    private static Image webp(byte[] bytes) {
        require(bytes.length >= 20 && little32(bytes, 4) == bytes.length - 8);
        var clean = new ByteArrayOutputStream(bytes.length);
        clean.write(bytes, 0, 12);
        int width = 0;
        int height = 0;
        int orientation = 1;
        int canvasWidth = 0;
        int canvasHeight = 0;
        int flags = 0;
        boolean alpha = false;
        boolean exif = false;
        boolean icc = false;
        boolean xmp = false;
        for (int offset = 12; offset < bytes.length;) {
            require(bytes.length - offset >= 8);
            int length = little32(bytes, offset + 4);
            require(length >= 0 && length <= bytes.length - offset - 8);
            int data = offset + 8;
            int end = data + length;
            int padding = length & 1;
            require(padding == 0 || end < bytes.length && bytes[end] == 0);
            String chunk = new String(bytes, offset, 4, StandardCharsets.US_ASCII);
            switch (chunk) {
                case "VP8X" -> {
                    require(offset == 12 && length == 10);
                    flags = u8(bytes, data);
                    require((flags & 0xc3) == 0 && little24(bytes, data + 1) == 0);
                    canvasWidth = 1 + little24(bytes, data + 4);
                    canvasHeight = 1 + little24(bytes, data + 7);
                    checkDimensions(canvasWidth, canvasHeight);
                    clean.write(bytes, offset, 8);
                    clean.write(flags & 0x10);
                    clean.write(bytes, data + 1, 9);
                }
                case "VP8 " -> {
                    require(width == 0 && length >= 10 && (u8(bytes, data) & 1) == 0
                            && (u8(bytes, data) & 0x10) != 0
                            && u8(bytes, data + 3) == 157 && u8(bytes, data + 4) == 1 && u8(bytes, data + 5) == 42);
                    int firstPartition = little24(bytes, data) >>> 5;
                    require(firstPartition > 0 && firstPartition <= length - 10);
                    width = little16(bytes, data + 6) & 0x3fff;
                    height = little16(bytes, data + 8) & 0x3fff;
                    require(((flags & 0x10) != 0) == alpha);
                    clean.write(bytes, offset, 8 + length + padding);
                }
                case "VP8L" -> {
                    require(width == 0 && !alpha && length > 5 && u8(bytes, data) == 47);
                    int header = little32(bytes, data + 1);
                    require((header >>> 29) == 0);
                    width = 1 + (header & 0x3fff);
                    height = 1 + ((header >>> 14) & 0x3fff);
                    clean.write(bytes, offset, 8 + length + padding);
                }
                case "ALPH" -> {
                    require(canvasWidth > 0 && width == 0 && !alpha && length > 1 && (flags & 0x10) != 0);
                    alpha = true;
                    clean.write(bytes, offset, 8 + length + padding);
                }
                case "EXIF" -> {
                    require((flags & 8) != 0 && !exif);
                    exif = true;
                    int start = length >= 6 && isAscii(bytes, data, "Exif\0\0") ? data + 6 : data;
                    orientation = exifOrientation(bytes, start, end);
                }
                case "ICCP" -> {
                    require((flags & 0x20) != 0 && width == 0 && !icc && length > 0);
                    icc = true;
                }
                case "XMP " -> {
                    require((flags & 4) != 0 && !xmp && length > 0);
                    xmp = true;
                }
                case "ANIM", "ANMF" -> throw invalidImage();
                default -> { /* Unknown RIFF chunks have no effect on a static image. */ }
            }
            offset = end + padding;
        }
        require(((flags & 8) != 0) == exif && ((flags & 0x20) != 0) == icc && ((flags & 4) != 0) == xmp);
        checkDimensions(width, height);
        require(canvasWidth == 0 || canvasWidth == width && canvasHeight == height);
        byte[] sanitized = clean.toByteArray();
        int riffSize = sanitized.length - 8;
        for (int index = 0; index < 4; index++) {
            sanitized[4 + index] = (byte) (riffSize >>> (8 * index));
        }
        return new Image(sanitized, width, height, orientation);
    }

    private static int exifOrientation(byte[] bytes, int offset, int end) {
        require(end - offset >= 8);
        boolean little = isAscii(bytes, offset, "II");
        require(little || isAscii(bytes, offset, "MM"));
        require(read16(bytes, offset + 2, little) == 42);
        int directory = little ? little32(bytes, offset + 4) : big32(bytes, offset + 4);
        require(directory >= 8 && directory <= end - offset - 2);
        int position = offset + directory;
        int count = read16(bytes, position, little);
        position += 2;
        require(count <= (end - position - 4) / 12 && end - position >= 4);
        int orientation = 1;
        boolean found = false;
        for (int index = 0; index < count; index++, position += 12) {
            if (read16(bytes, position, little) == 0x0112) {
                require(!found && read16(bytes, position + 2, little) == 3);
                int values = little ? little32(bytes, position + 4) : big32(bytes, position + 4);
                require(values == 1);
                orientation = read16(bytes, position + 8, little);
                require(orientation >= 1 && orientation <= 8);
                found = true;
            }
        }
        return orientation;
    }

    private static int read16(byte[] bytes, int offset, boolean little) {
        return little ? little16(bytes, offset) : big16(bytes, offset);
    }

    private static int u8(byte[] bytes, int offset) {
        return Byte.toUnsignedInt(bytes[offset]);
    }

    private static int big16(byte[] bytes, int offset) {
        return u8(bytes, offset) << 8 | u8(bytes, offset + 1);
    }

    private static int little16(byte[] bytes, int offset) {
        return u8(bytes, offset) | u8(bytes, offset + 1) << 8;
    }

    private static int big32(byte[] bytes, int offset) {
        return big16(bytes, offset) << 16 | big16(bytes, offset + 2);
    }

    private static int little24(byte[] bytes, int offset) {
        return little16(bytes, offset) | u8(bytes, offset + 2) << 16;
    }

    private static int little32(byte[] bytes, int offset) {
        return little24(bytes, offset) | u8(bytes, offset + 3) << 24;
    }

    private static boolean isAscii(byte[] bytes, int offset, String expected) {
        if (offset > bytes.length - expected.length()) {
            return false;
        }
        for (int index = 0; index < expected.length(); index++) {
            if (u8(bytes, offset + index) != expected.charAt(index)) {
                return false;
            }
        }
        return true;
    }

    private static void require(boolean condition) {
        if (!condition) {
            throw invalidImage();
        }
    }
}
