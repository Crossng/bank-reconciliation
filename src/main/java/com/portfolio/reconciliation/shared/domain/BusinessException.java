package com.portfolio.reconciliation.shared.domain;

public class BusinessException extends RuntimeException {

    private final Type type;
    private final String code;

    public BusinessException(Type type, String code, String message) {
        super(message);
        this.type = type;
        this.code = code;
    }

    public Type type() {
        return type;
    }

    public String code() {
        return code;
    }

    public enum Type {
        INVALID_INPUT, NOT_FOUND, CONFLICT, FORBIDDEN
    }
}
