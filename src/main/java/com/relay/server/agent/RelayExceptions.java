package com.relay.server.agent;

import lombok.Getter;

public final class RelayExceptions {

    private RelayExceptions() {
    }

    /** 当前没有已连接的 agent，或连接在请求过程中断开。 */
    public static class AgentUnavailableException extends RuntimeException {
        public AgentUnavailableException(String message) {
            super(message);
        }
    }

    /** agent 明确返回的错误（白名单拒绝、上游不可达、超时等）。 */
    @Getter
    public static class AgentErrorException extends RuntimeException {
        private final int status;

        public AgentErrorException(int status, String message) {
            super(message);
            this.status = status;
        }
    }
}
