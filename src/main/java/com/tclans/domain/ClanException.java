package com.tclans.domain;

public final class ClanException extends RuntimeException {
    private final String code;
    public ClanException(String code) { super(code); this.code = code; }
    public ClanException(String code, Throwable cause) { super(code, cause); this.code = code; }
    public String code() { return code; }
}
