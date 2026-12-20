package cfgcheck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigLoaderTest {

    @Test
    void propertiesBasic() {
        Map<String, String> props = ConfigLoader.parseProperties("""
                # comment
                a.b=1
                a.c: 2
                a.d 3
                a.e = hello\\u4e16
                """);
        assertEquals("1", props.get("a.b"));
        assertEquals("2", props.get("a.c"));
        assertEquals("3", props.get("a.d"));
        assertEquals("hello\u4e16", props.get("a.e"));
    }

    @Test
    void envBasic() {
        Map<String, String> env = ConfigLoader.parseEnv("""
                # comment
                DB_URL=jdbc:h2:mem
                export LOG_LEVEL="debug"
                FOO='bar'
                """);
        assertEquals("jdbc:h2:mem", env.get("DB_URL"));
        assertEquals("debug", env.get("LOG_LEVEL"));
        assertEquals("bar", env.get("FOO"));
    }

    @Test
    void yamlNestedAndList(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("application.yml"), """
                app:
                  pool-size: 10
                  name: demo
                servers:
                  - host: a
                    port: 1
                  - host: b
                    port: 2
                """);
        ConfigLoader.Loaded loaded = ConfigLoader.load(List.of(dir), List.of(), List.of());
        Map<String, String> keys = loaded.byProfile().get("default");
        assertEquals("10", keys.get("app.pool-size"));
        assertEquals("demo", keys.get("app.name"));
        assertEquals("a", keys.get("servers[0].host"));
        assertEquals("2", keys.get("servers[1].port"));
    }

    @Test
    void profileMergeAndActive(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("application.yml"), """
                spring:
                  profiles:
                    active: prod
                app:
                  pool-size: 10
                  timeout-ms: 500
                """);
        Files.writeString(dir.resolve("application-prod.yml"), """
                app:
                  pool-size: 20
                cache:
                  ttl: 60
                """);
        ConfigLoader.Loaded loaded = ConfigLoader.load(List.of(dir), List.of(), List.of());
        assertTrue(loaded.profiles().contains("prod"));
        Map<String, String> prod = loaded.byProfile().get("prod");
        assertEquals("20", prod.get("app.pool-size"));
        assertEquals("500", prod.get("app.timeout-ms"));
        assertEquals("60", prod.get("cache.ttl"));
    }

    @Test
    void envFileSeparated(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve(".env"), "DB_URL=jdbc:h2\n");
        ConfigLoader.Loaded loaded = ConfigLoader.load(List.of(dir), List.of(), List.of());
        assertTrue(loaded.envKeys().contains("DB_URL"));
        // .env 不进 Spring 的配置键空间
        assertTrue(loaded.allKeys().isEmpty());
    }
}
