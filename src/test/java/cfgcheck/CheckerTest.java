package cfgcheck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CheckerTest {

    private static KeyRead valueRead(String key, boolean hasDefault, String loc) {
        return new KeyRead(key, StrVal.of(key), KeyRead.Kind.VALUE, hasDefault, loc);
    }

    private static ConfigLoader.Loaded config(Map<String, Map<String, String>> byProfile,
                                              Set<String> envKeys) {
        Map<String, Map<String, String>> files = new LinkedHashMap<>();
        byProfile.forEach((p, m) -> files.put("application-" + p + ".yml", new LinkedHashMap<>(m)));
        return new ConfigLoader.Loaded(byProfile, files, envKeys,
                new ArrayList<>(byProfile.keySet()), new ArrayList<>(files.keySet()),
                new LinkedHashMap<>());
    }

    private static Map<String, String> keys(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    void fiveCategoriesConfidenceAndEditDistanceSuggestion() {
        ConfigLoader.Loaded cfg = config(Map.of(
                "default", keys("app.pool-size", "10", "payment.retry-count", "3", "legacy.gateway", "x"),
                "prod", keys("app.pool-size", "20", "payment.retry-count", "5", "legacy.gateway", "x",
                        "cache.ttl", "60")),
                Set.of());

        List<KeyRead> reads = List.of(
                valueRead("app.pool-size", false, "demo.A#pool:10"),
                valueRead("payment.webhook", false, "demo.B#hook:12"),
                valueRead("payment.retrycount", true, "demo.B#retry:15"),
                valueRead("cache.ttl", false, "demo.C#ttl:20"));

        List<Checker.Finding> findings = Checker.check(reads, cfg);

        // 1. missing: 无默认值且所有 profile 均缺失 => definite
        Checker.Finding missing = findings.stream()
                .filter(f -> f.category().equals(Checker.MISSING))
                .findFirst().orElseThrow();
        assertEquals("payment.webhook", missing.key());
        assertEquals("definite", missing.confidence());

        // 2. defaulted: 有默认值且近似拼写错误 => likely + 编辑距离建议 payment.retry-count
        Checker.Finding defaulted = findings.stream()
                .filter(f -> f.category().equals(Checker.DEFAULTED))
                .findFirst().orElseThrow();
        assertEquals("payment.retrycount", defaulted.key());
        assertEquals("likely", defaulted.confidence());
        assertEquals("payment.retry-count", defaulted.suggestion());

        // 3. drift: cache.ttl 仅在 prod 存在且被代码无默认值读取 => definite 漂移（不重复报 missing）
        assertTrue(findings.stream().noneMatch(
                f -> f.category().equals(Checker.MISSING) && f.key().equals("cache.ttl")));
        Checker.Finding drift = findings.stream()
                .filter(f -> f.category().equals(Checker.DRIFT) && f.key().equals("cache.ttl"))
                .findFirst().orElseThrow();
        assertEquals("definite", drift.confidence());

        // 4. dead: legacy.gateway 与未被读到的正确键 payment.retry-count 均为 definite 死键
        assertTrue(findings.stream().anyMatch(f -> f.category().equals(Checker.DEAD)
                && f.key().equals("legacy.gateway") && f.confidence().equals("definite")));
    }

    @Test
    void envCompensationDowngradesMissingToPossible() {
        ConfigLoader.Loaded cfg = config(
                Map.of("default", keys("app.name", "demo")),
                Set.of("APP_SECRET_TOKEN"));
        List<KeyRead> reads = List.of(valueRead("app.secret-token", false, "demo.Auth#token:8"));

        List<Checker.Finding> findings = Checker.check(reads, cfg);
        Checker.Finding f = findings.get(0);
        assertEquals(Checker.MISSING, f.category());
        assertEquals("possible", f.confidence());
        assertTrue(f.detail().contains("APP_SECRET_TOKEN"));
    }

    @Test
    void relaxedCamelPatternAndListIndicesCoverConfigKeys() {
        ConfigLoader.Loaded cfg = config(Map.of("default", keys(
                "my-app.feature-a", "true",
                "app.servers[0].host-name", "h1",
                "app.servers[1].host-name", "h2",
                "app.whitelist[0]", "127.0.0.1",
                "spring.profiles.active", "default")),
                Set.of());

        List<KeyRead> reads = List.of(
                new KeyRead("myApp.*", StrVal.prefix("myApp."), KeyRead.Kind.ENVIRONMENT, false, "A#m:1"),
                new KeyRead("app.servers[*].host-name", StrVal.of("app.servers[*].host-name"),
                        KeyRead.Kind.CONFIG_PROPERTIES, false, "Props"),
                new KeyRead("app.whitelist", StrVal.of("app.whitelist"),
                        KeyRead.Kind.CONFIG_PROPERTIES, false, "Props"));

        List<Checker.Finding> findings = Checker.check(reads, cfg);
        // 所有业务键均被覆盖，spring.profiles.active 作为框架指令也不应误报死键
        assertTrue(findings.stream().noneMatch(f -> f.category().equals(Checker.DEAD)));
        assertTrue(findings.stream().noneMatch(f -> f.category().equals(Checker.MISSING)));
    }

    @Test
    void topDynamicReadDowngradesDeadConfidenceWithoutHidingDeadKeys() {
        ConfigLoader.Loaded cfg = config(Map.of("default", keys("legacy.gateway", "x")), Set.of());
        KeyRead topUnknown = new KeyRead("*", StrVal.top(), KeyRead.Kind.ENVIRONMENT, false, "A#dyn:9");
        KeyRead unrelatedMissing = valueRead("pay.url", false, "A#pay:10");

        List<Checker.Finding> findings = Checker.check(List.of(topUnknown, unrelatedMissing), cfg);

        // May/Must 非对称性验证：
        // TOP 动态读取将死键置信度降为 possible（且不吞掉死键），但不影响字面量缺键保持 definite
        Checker.Finding dead = findings.stream()
                .filter(f -> f.category().equals(Checker.DEAD)).findFirst().orElseThrow();
        assertEquals("possible", dead.confidence());

        Checker.Finding missing = findings.stream()
                .filter(f -> f.category().equals(Checker.MISSING)).findFirst().orElseThrow();
        assertEquals("definite", missing.confidence());
    }
}
