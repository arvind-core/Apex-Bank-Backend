package com.apexbank.modules.auth.domain.identity;

public final class CustomerPasswordPolicy {

    public static final int MIN_LENGTH = 12;

    public static final int MAX_LENGTH = 128;

    private CustomerPasswordPolicy() {
    }

    public static boolean accepts(String password) {

        if (password == null) {
            return false;
        }

        int codePointCount = 0;

        for (int offset = 0;
             offset < password.length();) {

            int codePoint = password.codePointAt(offset);

            if (codePoint >= Character.MIN_SURROGATE
                    && codePoint <= Character.MAX_SURROGATE) {

                return false;
            }

            codePointCount++;

            if (codePointCount > MAX_LENGTH) {
                return false;
            }

            offset += Character.charCount(codePoint);
        }

        return codePointCount >= MIN_LENGTH;
    }
}