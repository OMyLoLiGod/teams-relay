package com.relay.protocol;

public record Frame(FrameType type, FrameHeader header, byte[] payload) {

    private static final byte[] EMPTY = new byte[0];

    public Frame {
        if (header == null) {
            header = new FrameHeader();
        }
        if (payload == null) {
            payload = EMPTY;
        }
    }

    public static Frame of(FrameType type) {
        return new Frame(type, null, null);
    }

    public static Frame of(FrameType type, FrameHeader header) {
        return new Frame(type, header, null);
    }

    public static Frame of(FrameType type, String id) {
        return new Frame(type, FrameHeader.id(id), null);
    }

    public static Frame body(FrameType type, String id, byte[] payload) {
        return new Frame(type, FrameHeader.id(id), payload);
    }

    public static Frame error(String id, int status, String message) {
        return new Frame(FrameType.ERROR, FrameHeader.id(id).setStatus(status).setMessage(message), null);
    }

    public static Frame window(String id, long n) {
        return new Frame(FrameType.WINDOW, FrameHeader.id(id).setN(n), null);
    }

    public String id() {
        return header.getId();
    }
}
