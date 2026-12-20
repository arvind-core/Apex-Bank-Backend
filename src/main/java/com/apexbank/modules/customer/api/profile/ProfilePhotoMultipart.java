package com.apexbank.modules.customer.api.profile;

import com.apexbank.modules.customer.application.photo.ProfilePhotoStorage;
import com.apexbank.shared.exception.ApexBankException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

final class ProfilePhotoMultipart {
    private static final int MAX_REQUEST = 2_359_296;
    private static final int MAX_HEADERS = 512;
    private static final byte[] HEADER_END = {'\r', '\n', '\r', '\n'};
    private static final Pattern BOUNDARY = Pattern.compile(
            "boundary\\s*=\\s*(?:([\\w'+.\\-]{1,70})|\"([\\w'()+_,./:=? -]{1,70})\")",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CHARSET = Pattern.compile("charset\\s*=\\s*(?:UTF-8|\"UTF-8\")",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPOSITION = Pattern.compile("form-data\\s*;\\s*", Pattern.CASE_INSENSITIVE);
    private static final Pattern PARAMETER = Pattern.compile(
            "(name|filename)\\s*=\\s*(\"(?:[^\"\\\\\\p{Cntrl}]|\\\\[^\\p{Cntrl}])+\"|[!#$%&'*+.^_\u0060|~\\w-]+)\\s*(;\\s*|$)",
            Pattern.CASE_INSENSITIVE);

    private ProfilePhotoMultipart() {}

    static File photo(HttpServletRequest request) {
        if (request.getContentLengthLong() > MAX_REQUEST) {
            throw tooLarge();
        }
        var types = Collections.list(request.getHeaders("Content-Type"));
        if (types.size() != 1 || request.getQueryString() != null) {
            throw invalid();
        }
        String boundary = boundary(types.getFirst());
        try {
            byte[] body = request.getInputStream().readNBytes(MAX_REQUEST + 1);
            if (body.length > MAX_REQUEST) {
                throw tooLarge();
            }
            return file(body, boundary);
        } catch (IOException failure) {
            throw invalid();
        }
    }

    private static File file(byte[] body, String boundary) {
        byte[] open = ("--" + boundary + "\r\n").getBytes(StandardCharsets.US_ASCII);
        if (!matches(body, 0, open)) {
            throw invalid();
        }
        int headerEnd = find(body, HEADER_END, open.length, open.length + MAX_HEADERS);
        if (headerEnd < 0) {
            throw invalid();
        }
        String mediaType = headers(new String(body, open.length, headerEnd - open.length, StandardCharsets.ISO_8859_1));
        int start = headerEnd + HEADER_END.length;
        byte[] delimiter = ("\r\n--" + boundary).getBytes(StandardCharsets.US_ASCII);
        int end = find(body, delimiter, start, body.length);
        if (end <= start) {
            throw invalid();
        }
        int afterBoundary = end + delimiter.length;
        if (!matches(body, afterBoundary, new byte[]{'-', '-'})) {
            throw invalid();
        }
        int tail = afterBoundary + 2;
        if (tail != body.length && (tail + 2 != body.length || body[tail] != '\r' || body[tail + 1] != '\n')) {
            throw invalid();
        }
        int size = end - start;
        if (size > ProfilePhotoStorage.MAX_BYTES) {
            throw tooLarge();
        }
        return new File(new ByteArrayInputStream(body, start, size), mediaType);
    }

    private static String headers(String headers) {
        String disposition = null;
        String mediaType = null;
        for (String header : headers.split("\r\n", -1)) {
            int colon = header.indexOf(':');
            if (colon <= 0 || header.chars().anyMatch(c -> c == 127 || c < 32 && c != '\t')) {
                throw invalid();
            }
            String value = header.substring(colon + 1).trim();
            switch (header.substring(0, colon).toLowerCase(Locale.ROOT)) {
                case "content-disposition" -> {
                    if (disposition != null) {
                        throw invalid();
                    }
                    disposition = value;
                }
                case "content-type" -> {
                    if (mediaType != null || value.isEmpty()) {
                        throw invalid();
                    }
                    mediaType = value.toLowerCase(Locale.ROOT);
                }
                default -> throw invalid();
            }
        }
        if (!validDisposition(disposition)) {
            throw invalid();
        }
        return mediaType;
    }

    private static int find(byte[] body, byte[] marker, int start, int limit) {
        int last = Math.min(limit, body.length - marker.length);
        for (int offset = start; offset <= last; offset++) {
            if (body[offset] == marker[0] && matches(body, offset, marker)) {
                return offset;
            }
        }
        return -1;
    }

    private static boolean matches(byte[] body, int offset, byte[] marker) {
        return offset <= body.length - marker.length
                && Arrays.equals(body, offset, offset + marker.length, marker, 0, marker.length);
    }

    static String key(HttpServletRequest request, boolean required) {
        var values = Collections.list(request.getHeaders("Idempotency-Key"));
        if (values.isEmpty() && !required) {
            return null;
        }
        if (values.size() != 1) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "A valid Idempotency-Key is required.");
        }
        return values.getFirst();
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST,
                "Send exactly one profile photo file in the photo part.");
    }

    private static ApexBankException tooLarge() {
        return new ApexBankException("PROFILE_PHOTO_TOO_LARGE", HttpStatus.CONTENT_TOO_LARGE,
                "The profile photo upload exceeds the size limit.");
    }

    private static String boundary(String header) {
        if (header.length() > 256) {
            throw invalid();
        }
        String[] fields = header.split(";", -1);
        if (fields.length < 2 || fields.length > 3 || !fields[0].trim().equalsIgnoreCase("multipart/form-data")) {
            throw invalid();
        }
        var matcher = BOUNDARY.matcher(fields[1].trim());
        if (!matcher.matches()) {
            if (fields.length != 3 || !CHARSET.matcher(fields[1].trim()).matches()) {
                throw invalid();
            }
            matcher = BOUNDARY.matcher(fields[2].trim());
            if (!matcher.matches()) {
                throw invalid();
            }
        } else if (fields.length == 3 && !CHARSET.matcher(fields[2].trim()).matches()) {
            throw invalid();
        }
        String value = matcher.group(1) == null ? matcher.group(2) : matcher.group(1);
        if (value.endsWith(" ")) {
            throw invalid();
        }
        return value;
    }

    private static boolean validDisposition(String header) {
        if (header == null) {
            return false;
        }
        var type = DISPOSITION.matcher(header);
        if (!type.lookingAt()) {
            return false;
        }
        var parameters = new HashMap<String, String>();
        var matcher = PARAMETER.matcher(header);
        int position = type.end();
        while (position < header.length()) {
            matcher.region(position, header.length());
            if (!matcher.lookingAt() || parameters.putIfAbsent(matcher.group(1).toLowerCase(Locale.ROOT),
                    matcher.group(2)) != null) {
                return false;
            }
            position = matcher.end();
            if (position == header.length() && !matcher.group(3).isEmpty()) {
                return false;
            }
        }
        String name = parameters.get("name");
        return ("photo".equals(name) || "\"photo\"".equals(name)) && parameters.containsKey("filename");
    }

    record File(ByteArrayInputStream stream, String mediaType) {}
}
