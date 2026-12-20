package cfgcheck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
    void propertiesSeparatorsContinuationEscapesAndLineNumbers(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("application.properties"), """
                # header comment
                a.b = 1
                a.c: 2
                a.d   3
                a.multi = hello \\
                          world
                a\\=escaped = ok
                a.unicode = \\u4e2d\\u6587
                """);
        ConfigLoader.Loaded loaded = ConfigLoader.load(List.of(dir), List.of(), List.of());
        Map<String, String> props = loaded.byProfile().get("default");
        assertEquals("1", props.get("a.b"));
        assertEquals("2", props.get("a.c"));
        assertEquals("3", props.get("a.d"));
        assertEquals("hello world", props.get("a.multi"));
        assertEquals("ok", props.get("a=escaped"));
        assertEquals("中文", props.get("a.unicode"));

        // 校验精确 1-based 定义行号追踪
        assertEquals(2, loaded.keyOrigins().get("a.b").line());
        assertEquals(5, loaded.keyOrigins().get("a.multi").line());
    }

    @Test
    void multiDocumentYamlOnProfileAndBooleanKeySafety(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("application.yml"), """
                app:
                  name: demo
                feature:
                  on: true
                servers:
                  - host: s1
                    port: 8080
                  - host: s2
                    port: 8081
                ---
                spring:
                  config:
                    activate:
                      on-profile: prod
                app:
                  name: demo-prod
                cache:
                  ttl: 120
                """);
        ConfigLoader.Loaded loaded = ConfigLoader.load(List.of(dir), List.of(), List.of());
        assertEquals(List.of("default", "prod"), loaded.profiles());

        Map<String, String> def = loaded.byProfile().get("default");
        assertEquals("demo", def.get("app.name"));
        // YAML 1.1 的 on 键名必须原样保留为 feature.on 而不能误变成 feature.true
        assertEquals("true", def.get("feature.on"));
        assertEquals("s1", def.get("servers[0].host"));
        assertEquals("8081", def.get("servers[1].port"));
        assertFalse(def.containsKey("cache.ttl"));

        Map<String, String> prod = loaded.byProfile().get("prod");
        assertEquals("demo-prod", prod.get("app.name"));
        assertEquals("120", prod.get("cache.ttl"));
        assertNotNull(loaded.keyOrigins().get("cache.ttl"));
        assertEquals(18, loaded.keyOrigins().get("cache.ttl").line());
    }

    @Test
    void springConfigImportChainWithCycleProtection(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("application.yml"), """
                spring:
                  config:
                    import: extra-db.yml, optional:non-existent.yml, required-missing.yml
                app:
                  title: main
                """);
        Files.writeString(dir.resolve("extra-db.yml"), """
                spring:
                  config:
                    import: application.yml
                db:
                  url: jdbc:h2:mem:test
                """);

        ConfigLoader.Loaded loaded = ConfigLoader.load(List.of(dir), List.of(), List.of());
        Map<String, String> def = loaded.byProfile().get("default");
        assertEquals("main", def.get("app.title"));
        assertEquals("jdbc:h2:mem:test", def.get("db.url"));
        // optional 缺失不报错，非 optional 缺失记入 problems
        assertEquals(1, loaded.problems().size());
        assertTrue(loaded.problems().keySet().iterator().next().contains("required-missing.yml"));
    }

    @Test
    void explicitCliProfileFocusesOnlyRequestedProfile(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("application.yml"), "app:\n  base: 1\n");
        Files.writeString(dir.resolve("application-dev.yml"), "app:\n  dev-only: 2\n");
        Files.writeString(dir.resolve("application-prod.yml"), "app:\n  prod-only: 3\n");

        ConfigLoader.Loaded focused = ConfigLoader.load(List.of(dir), List.of(), List.of("prod"));
        assertEquals(List.of("prod"), focused.profiles());
        assertEquals(SetView.of("prod"), focused.byProfile().keySet());
        assertTrue(focused.byProfile().get("prod").containsKey("app.base"));
        assertTrue(focused.byProfile().get("prod").containsKey("app.prod-only"));
        assertFalse(focused.byProfile().containsKey("dev"));
    }

    @Test
    void envFileParsedWithOriginsAndIsolatedFromSpringKeySpace(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve(".env"), """
                # database
                DB_URL=jdbc:h2:mem
                export APP_SECRET_KEY="s3cr3t"
                """);
        ConfigLoader.Loaded loaded = ConfigLoader.load(List.of(dir), List.of(), List.of());
        assertTrue(loaded.envKeys().contains("DB_URL"));
        assertEquals("s3cr3t", loaded.envEntries().get("APP_SECRET_KEY"));
        assertEquals(3, loaded.envOrigins().get("APP_SECRET_KEY").line());
        assertTrue(loaded.allKeys().isEmpty());
    }

    private static final class SetView {
        static <T> java.util.Set<T> of(T item) {
            return java.util.Set.of(item);
        }
    }
}
