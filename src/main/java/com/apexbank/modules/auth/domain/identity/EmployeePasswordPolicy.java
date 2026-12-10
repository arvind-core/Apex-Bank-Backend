package com.apexbank.modules.auth.domain.identity;

/** Policy for establishing or changing an employee credential. */
public final class EmployeePasswordPolicy {

    public static final int MIN_CODE_POINTS = 16;
    public static final int MAX_CODE_POINTS = 128;

    private EmployeePasswordPolicy() { }

    public static boolean accepts(String password) {
        if (password == null || password.length() > 2 * MAX_CODE_POINTS
                || !AuthenticationPasswordInput.isSupported(password)) {
            return false;
        }

        int length = password.codePointCount(0, password.length());
        return length >= MIN_CODE_POINTS && length <= MAX_CODE_POINTS
                && password.codePoints().anyMatch(codePoint -> !isWhitespace(codePoint));
    }

    private static boolean isWhitespace(int codePoint) {
        return Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint) || codePoint == 0x0085;
    }
}
