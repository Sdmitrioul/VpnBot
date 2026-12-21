package com.dskroba.vpn.web;

import com.dskroba.vpn.exception.CustomException;

/**
 * The failed login limit was reached before: the application must not start until the counter file is deleted.
 */
public final class LockedOutException extends CustomException {
    public LockedOutException(String message) {
        super(message);
    }
}
