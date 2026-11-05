package com.safefare.fleet.security;

import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;

/**
 * BFF password policy (contract decision D3): 10-72 characters (bcrypt limit), at least one letter and one
 * digit, and not equal to the user's email or phone.
 */
public final class PasswordPolicy {

    public static final int MIN = 10;
    public static final int MAX = 72;

    private PasswordPolicy() {
    }

    public static void check(String password, String email, String phone) {
        if (password == null || password.length() < MIN || password.length() > MAX
                || password.chars().noneMatch(Character::isLetter)
                || password.chars().noneMatch(Character::isDigit)
                || password.equalsIgnoreCase(email == null ? "" : email)
                || password.equals(phone == null ? "" : phone)) {
            throw new ApiException(ErrorCode.PASSWORD_POLICY);
        }
    }
}
