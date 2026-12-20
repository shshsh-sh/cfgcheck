package demo;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public class AppConfig {
    private int poolSize;
    private int timeoutMs;
    private List<ServerEndpoint> servers;

    public static class ServerEndpoint {
        private String host;
        private int port;
    }
}
