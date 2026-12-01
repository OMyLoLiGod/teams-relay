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

    public String id() {
        return header.getId();
    }
}
