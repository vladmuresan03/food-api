package com.foodfinder.journal;

public class JournalException extends RuntimeException {
    private final int status;
    public JournalException(int status, String detail) {
        super(detail);
        this.status = status;
    }
    public int status() { return status; }
}
