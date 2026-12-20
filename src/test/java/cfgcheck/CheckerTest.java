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

    private static ConfigLoader.Loaded config(Map<String, Map<String, String>> byProfile) {
        Map<String, Map<String, String>> files = new LinkedHashMap<>();
        byProfile.forEach((p, m) -> files.put("application-" + p + ".yml", new LinkedHashMap<>(m)));
        return new ConfigLoader.Loaded(byProfile, files, Set.of(),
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
    void missingDeadDrift() {
        ConfigLoader.Loaded cfg = config(Map.of(
                "default", keys("app.pool-size", "10", "app.timeout-ms", "500", "legacy.gateway", "x"),
                "prod", keys("app.pool-size", "20", "app.timeout-ms", "500", "legacy.gateway", "x",
                        "cache.ttl", "60")));
        List<KeyRead> reads = List.of(
                valueRead("app.pool-size", false, "A#x"),
                valueRead("payment.retrycount", true, "B#y"));
        List<Checker.Finding> findings = Checker.check(reads, cfg);

        assertTrue(findings.stream().anyMatch(f -> f.category().equals(Checker.DEFAULTED)
                && f.key().equals("payment.retrycount")));
        assertTrue(findings.stream().anyMatch(f -> f.category().equals(Checker.DEAD)
                && f.key().equals("legacy.gateway")));
        assertTrue(findings.stream().anyMatch(f -> f.category().equals(Checker.DEAD)
                && f.key().equals("cache.ttl")));
        assertTrue(findings.stream().anyMatch(f -> f.category().equals(Checker.DRIFT)
                && f.key().equals("cache.ttl")));
        // app.pool-size 被读到，不能算死键
        assertTrue(findings.stream().noneMatch(f -> f.category().equals(Checker.DEAD)
                && f.key().equals("app.pool-size")));
    }

    @Test
    void missingWithoutDefaultIsMissing() {
        ConfigLoader.Loaded cfg = config(Map.of("default", keys("app.pool-size", "10")));
        List<KeyRead> reads = List.of(valueRead("payment.timeout", false, "A#x"));
        List<Checker.Finding> findings = Checker.check(reads, cfg);
        assertEquals(1, findings.stream().filter(f -> f.category().equals(Checker.MISSING)).count());
    }

    @Test
    void relaxedBindingMatches() {
        ConfigLoader.Loaded cfg = config(Map.of("default", keys("app.pool-size", "10")));
        List<KeyRead> reads = List.of(valueRead("app.poolSize", false, "A#x"));
        List<Checker.Finding> findings = Checker.check(reads, cfg);
        assertTrue(findings.stream().noneMatch(f -> f.category().equals(Checker.MISSING)));
        assertTrue(findings.stream().noneMatch(f -> f.category().equals(Checker.DEAD)));
    }

    @Test
    void patternReadCoversKeys() {
        ConfigLoader.Loaded cfg = config(Map.of("default", keys("feature.a", "1", "feature.b", "2")));
        KeyRead pattern = new KeyRead("feature.*", StrVal.prefix("feature."),
                KeyRead.Kind.ENVIRONMENT, false, "A#x");
        List<Checker.Finding> findings = Checker.check(List.of(pattern), cfg);
        assertTrue(findings.stream().noneMatch(f -> f.category().equals(Checker.DEAD)));
    }

    @Test
    void unknownReadDoesNotHideDeadKeys() {
        ConfigLoader.Loaded cfg = config(Map.of("default", keys("legacy.gateway", "x")));
        KeyRead unknown = new KeyRead("app.${region}.timeout", StrVal.top(),
                KeyRead.Kind.UNKNOWN, false, "A#x");
        List<Checker.Finding> findings = Checker.check(List.of(unknown), cfg);
        assertTrue(findings.stream().anyMatch(f -> f.category().equals(Checker.DEAD)
                && f.key().equals("legacy.gateway")));
        assertTrue(findings.stream().anyMatch(f -> f.category().equals(Checker.UNKNOWN)));
    }

    @Test
    void systemEnvIsNotContract() {
        KeyRead env = new KeyRead("DB_URL", StrVal.of("DB_URL"),
                KeyRead.Kind.SYSTEM_ENV, false, "A#x");
        List<Checker.Finding> findings = Checker.check(List.of(env),
                config(Map.of("default", keys())));
        assertTrue(findings.isEmpty());
    }
}
