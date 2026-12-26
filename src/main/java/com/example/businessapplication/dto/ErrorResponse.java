package com.example.businessapplication.dto;

/**
 * Error body of the web layer (design.md D6; tasks 6.3).
 *
 * <p>Serializes as {@code {"code":"...","message":"..."}}. {@code code} is the contract code
 * from the D6 table; {@code message} is a fixed server-side text — never a stack trace or a
 * raw SQL detail, so the 500 handlers cannot leak internals.
 */
public class ErrorResponse {

    private final String code;
    private final String message;

    public ErrorResponse(String code, String message) {
        this.code = code;
        this.message = message;
    }

    public String getCode() {
        return code;
    }

    public String getMessage() {
        return message;
    }
}