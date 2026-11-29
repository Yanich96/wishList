package ru.wishlist.contract;

public final class DomainException extends RuntimeException {
    public enum Code {
        VALIDATION,
        EXPIRATION_BEFORE_OCCASION,
        NOT_FOUND,
        FORBIDDEN,
        EXPIRED,
        INVALID_CODE,
        NOT_LINKED,
        ATTEMPTS_EXHAUSTED,
        RATE_LIMITED,
        DELIVERY_FAILED,
        SESSION_MISMATCH,
        TELEGRAM_IDENTITY_MISMATCH,
        LOGIN_TAKEN,
        LOGIN_MISMATCH,
        ALREADY_USED,
        ARCHIVED,
        ALREADY_RESERVED,
        RESERVATION_LIMIT,
        OWN_LIST,
        RESERVED_ITEM,
        OWNER_LIMIT,
        NOT_FRIEND,
        SELF_INVITATION
    }

    private final Code code;

    public DomainException(Code code) {
        super(code.name());
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
