package com.relay;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

import java.util.Arrays;

/**
 * 单一可执行 jar，两种运行模式：
 * <pre>
 *   java -jar relay.jar server --spring.config.additional-location=file:$HOME/relay/server.yml  # Linux（通常用 bin/server.sh）
 *   java -jar relay.jar agent  --spring.config.additional-location=file:$HOME/relay/agent.yml   # Mac
 * </pre>
 */
@SpringBootApplication
public class RelayApplication {

    public static void main(String[] args) {
        // Netty 事件循环本身不阻塞，不需要虚拟线程；少量阻塞操作（写 OneDrive 文件）走 Schedulers.boundedElastic()，
        // 让它用虚拟线程执行。必须在 Reactor 的 Schedulers 类初始化之前设置。
        if (System.getProperty("reactor.schedulers.defaultBoundedElasticOnVirtualThreads") == null) {
            System.setProperty("reactor.schedulers.defaultBoundedElasticOnVirtualThreads", "true");
        }
        if (args.length == 0 || !(args[0].equals("server") || args[0].equals("agent"))) {
            System.err.println("""
                    Usage:
                      java -jar relay.jar server [spring options...]   # Linux 端
                      java -jar relay.jar agent  [spring options...]   # Mac 端
                    Example:
                      java -jar relay.jar server --spring.config.additional-location=file:$HOME/relay/server.yml
                    """);
            System.exit(2);
        }
        String mode = args[0];
        String[] rest = Arrays.copyOfRange(args, 1, args.length);

        new SpringApplicationBuilder(RelayApplication.class)
                .profiles(mode)
                // server：对本机服务提供 HTTP API（WebFlux），并另开 mTLS 端口给 agent
                // agent：主动连接 server；另外在 127.0.0.1:8090 提供本机管理控制台
                //        （不需要控制台时 spring.main.web-application-type: none）
                .web(WebApplicationType.REACTIVE)
                .run(rest);
    }
}
