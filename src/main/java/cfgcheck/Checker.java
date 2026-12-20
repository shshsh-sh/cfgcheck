package cfgcheck;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把"代码读到的键"和"配置文件提供的键"比对，产出五类结论。
 */
public final class Checker {

    public static final String MISSING = "missing";
    public static final String DEFAULTED = "defaulted";
    public static final String DEAD = "dead";
    public static final String DRIFT = "drift";
    public static final String UNKNOWN = "unknown";

    public record Finding(
            String category,
            String key,
            String confidence,
            String location,
            String detail) {
    }

    private Checker() {
    }

    public static List<Finding> check(List<KeyRead> reads, ConfigLoader.Loaded config) {
        List<Finding> findings = new ArrayList<>();

        // profile -> (canonical key -> 原始 key)
        Map<String, Map<String, String>> canonByProfile = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : config.byProfile().entrySet()) {
            Map<String, String> m = new LinkedHashMap<>();
            for (String k : e.getValue().keySet()) {
                m.putIfAbsent(RelaxedNames.canonical(k), k);
            }
            canonByProfile.put(e.getKey(), m);
        }
        List<String> profiles = new ArrayList<>(canonByProfile.keySet());

        List<KeyRead> contract = new ArrayList<>();
        for (KeyRead r : reads) {
            if (r.isSpringContract()) {
                contract.add(r);
            }
        }
        List<KeyRead> patterns = new ArrayList<>();
        for (KeyRead r : contract) {
            if (!r.isLiteral()) {
                patterns.add(r);
            }
        }
        boolean hasUnknown = patterns.stream()
                .anyMatch(r -> r.kind() == KeyRead.Kind.UNKNOWN || r.pattern().isTop());
        String confidence = (hasUnknown || !patterns.isEmpty()) ? "likely" : "definite";

        // ---- missing / defaulted（同一处读取跨 profile 合并成一条） ----
        Map<String, KeyRead> missingGroups = new LinkedHashMap<>();
        Map<String, List<String>> missingProfiles = new LinkedHashMap<>();
        for (KeyRead read : contract) {
            if (!read.isLiteral()) {
                continue;
            }
            String canon = RelaxedNames.canonical(read.key());
            List<String> absent = new ArrayList<>();
            for (String profile : profiles) {
                if (!canonByProfile.get(profile).containsKey(canon)) {
                    absent.add(profile);
                }
            }
            if (absent.isEmpty()) {
                continue;
            }
            String id = read.key() + "@" + read.location();
            missingGroups.putIfAbsent(id, read);
            missingProfiles.computeIfAbsent(id, k -> new ArrayList<>()).addAll(absent);
        }
        for (Map.Entry<String, KeyRead> e : missingGroups.entrySet()) {
            KeyRead read = e.getValue();
            findings.add(new Finding(
                    read.hasDefault() ? DEFAULTED : MISSING,
                    read.key(),
                    read.hasDefault() ? "likely" : confidence,
                    read.location(),
                    "缺少于 profile: " + missingProfiles.get(e.getKey())
                            + "，来源=" + read.kindLabel()));
        }

        // ---- dead ----
        Map<String, String> allKeys = new LinkedHashMap<>();
        canonByProfile.values().forEach(m -> m.forEach(allKeys::putIfAbsent));
        for (Map.Entry<String, String> e : allKeys.entrySet()) {
            String canon = e.getKey();
            boolean read = false;
            for (KeyRead r : contract) {
                if (covers(r, canon)) {
                    read = true;
                    break;
                }
            }
            if (!read) {
                findings.add(new Finding(DEAD, e.getValue(), confidence, "",
                        "没有任何代码读取它"));
            }
        }

        // ---- drift ----
        if (profiles.size() > 1) {
            for (Map.Entry<String, String> e : allKeys.entrySet()) {
                String canon = e.getKey();
                List<String> absent = new ArrayList<>();
                for (String profile : profiles) {
                    if (!canonByProfile.get(profile).containsKey(canon)) {
                        absent.add(profile);
                    }
                }
                if (!absent.isEmpty() && absent.size() < profiles.size()) {
                    findings.add(new Finding(DRIFT, e.getValue(), confidence, "",
                            "只在部分 profile 中存在，缺少: " + absent));
                }
            }
        }

        // ---- unknown ----
        for (KeyRead r : patterns) {
            findings.add(new Finding(UNKNOWN, r.key(), "possible", r.location(),
                    "动态键（" + r.kindLabel() + "），无法静态判定"));
        }

        return findings;
    }

    /**
     * 这个读取点是否"确定"覆盖了某个具体键。
     * 嵌套占位符等 UNKNOWN 与会带来 TOP 的动态读取不算——它们只是"可能"覆盖。
     */
    public static boolean covers(KeyRead read, String canonKey) {
        if (read.kind() == KeyRead.Kind.UNKNOWN) {
            return false;
        }
        if (read.isLiteral()) {
            return RelaxedNames.canonical(read.key()).equals(canonKey);
        }
        return read.pattern() != null && !read.pattern().isTop()
                && read.pattern().matches(canonKey);
    }

    /** 汇总数字，供报告使用。 */
    public static Map<String, Integer> summary(List<KeyRead> reads, ConfigLoader.Loaded config) {
        Map<String, Integer> s = new LinkedHashMap<>();
        int total = config.allKeys().size();
        s.put("configKeys", total);
        int read = 0;
        for (String key : config.allKeys()) {
            String canon = RelaxedNames.canonical(key);
            for (KeyRead r : reads) {
                if (!r.isSpringContract()) {
                    continue;
                }
                if (covers(r, canon)) {
                    read++;
                    break;
                }
            }
        }
        s.put("readKeys", read);
        s.put("contractReads", (int) reads.stream().filter(KeyRead::isSpringContract).count());
        s.put("externalReads", (int) reads.stream().filter(r -> !r.isSpringContract()).count());
        return s;
    }
}
