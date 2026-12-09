package com.waternet.backend.auth.util;

import java.util.regex.Pattern;

/**
 * 密码格式校验：长度 8-32，须含字母、数字、特殊字符。
 */
public final class PasswordValidator {

    private static final Pattern PASSWORD_PATTERN = Pattern.compile(
            "^(?=.*[A-Za-z])(?=.*\\d)(?=.*[!@#$%^&*()_+\\-=\\[\\]{};':\"\\\\|,.<>/?]).{8,32}$"
    );

    private PasswordValidator() {
    }

    public static boolean isValid(String password) {
        return password != null && PASSWORD_PATTERN.matcher(password).matches();
    }
}
