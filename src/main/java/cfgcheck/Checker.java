package cfgcheck;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 配置契约匹配与诊断分类引擎。
 *
 * <p>主要职责：
 * <ul>
 *   <li>执行 Spring Relaxed Binding 规范化匹配、列表下标通配（{@code [*]}）匹配与单通配模式覆盖判定；</li>
 *   <li>产出五类严格定义的诊断结论：{@code missing}、{@code defaulted}、{@code dead}、{@code drift}、{@code unknown}；</li>
 *   <li>实施 May/Must 非对称三档置信度（{@code definite} / {@code likely} / {@code possible}），
 *       关联 {@code .env} 环境变量跨源补偿证据；</li>
 *   <li>基于 Levenshtein 编辑距离为拼写错误的缺键提供近似配置键修复建议。</li>
 * </ul>
 */
public final class Checker {

    public static final String MISSING = "missing";
    public static final String DEFAULTED = "defaulted";
    public static final String DEAD = "dead";
    public static final String DRIFT = "drift";
    public static final String UNKNOWN = "unknown";

    private static final int MAX_SUGGEST_DISTANCE = 3;

    private static final Set<String> FRAMEWORK_DIRECTIVE_KEYS = Set.of(
            "spring.profiles.active",
            "spring.profiles.include",
            "spring.profiles.default",
            "spring.profiles",
            "spring.config.import",
            "spring.config.activate.on-profile",
            "spring.config.name",
            "spring.config.location"
    );

    /**
     * 单条契约诊断发现。
     *
     * @param category     诊断类别（missing / defaulted / dead / drift / unknown）
     * @param key          原始键名或动态模式文本
     * @param confidence   三档置信度（definite / likely / possible）
     * @param location     代码侧逻辑位置或调用链（配置侧问题为空串）
     * @param detail       诊断证据说明
     * @param suggestion   近似键修复建议（无建议时为空串）
     * @param primaryClass 代码侧主类名（配置侧问题为空串）
     * @param file         关联物理配置文件路径（代码侧问题为空串，由 Report 结合 srcDir 解析）
     * @param line         源码或配置文件中的 1-based 行号
     */
    public record Finding(
            String category,
            String key,
            String confidence,
            String location,
            String detail,
            String suggestion,
            String primaryClass,
            String file,
            int line) {

        public Finding(String category, String key, String confidence, String location, String detail) {
            this(category, key, confidence, location, detail, "", "", "", 1);
        }
    }

    private record ProfileKeyIndex(
            Map<String, String> exactCanonToRaw,
            Set<String> indexErasedKeys,
            Set<String> scalarListBaseKeys) {

        static ProfileKeyIndex build(Set<String> rawKeys) {
            Map<String, String> exact = new LinkedHashMap<>();
            Set<String> erased = new LinkedHashSet<>();
            Set<String> listBases = new LinkedHashSet<>();
            for (String raw : rawKeys) {
                String canon = RelaxedNames.canonical(raw);
                exact.putIfAbsent(canon, raw);
                erased.add(RelaxedNames.eraseIndices(canon));
                String stripped = RelaxedNames.stripTrailingIndices(canon);
                if (!stripped.equals(canon)) {
                    listBases.add(stripped);
                }
            }
            return new ProfileKeyIndex(exact, erased, listBases);
        }

        boolean containsReadKey(String rawReadKey, String canonReadKey) {
            if (exactCanonToRaw.containsKey(canonReadKey)) {
                return true;
            }
            if (canonReadKey.contains("[*]") && indexErasedKeys.contains(canonReadKey)) {
                return true;
            }
            if (scalarListBaseKeys.contains(canonReadKey)) {
                return true;
            }
            if (RelaxedNames.isUpperSnakeEnvKey(rawReadKey)) {
                for (String k : exactCanonToRaw.keySet()) {
                    if (RelaxedNames.equivalent(rawReadKey, k)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    private Checker() {
    }

    public static List<Finding> check(List<KeyRead> reads, ConfigLoader.Loaded config) {
        List<Finding> findings = new ArrayList<>();

        Map<String, ProfileKeyIndex> indexByProfile = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : config.byProfile().entrySet()) {
            indexByProfile.put(e.getKey(), ProfileKeyIndex.build(e.getValue().keySet()));
        }
        List<String> profiles = new ArrayList<>(indexByProfile.keySet());

        // 汇总全仓业务配置键（排除框架自身激活指令如 spring.profiles.active / spring.config.import）
        Map<String, String> allBusinessKeys = new LinkedHashMap<>();
        for (ProfileKeyIndex idx : indexByProfile.values()) {
            idx.exactCanonToRaw().forEach((canon, raw) -> {
                if (!isFrameworkDirectiveKey(canon)) {
                    allBusinessKeys.putIfAbsent(canon, raw);
                }
            });
        }

        List<KeyRead> contractReads = new ArrayList<>();
        for (KeyRead r : reads) {
            if (r.isSpringContract()) {
                contractReads.add(r);
            }
        }

        List<KeyRead> dynamicReads = new ArrayList<>();
        boolean hasTopRead = false;
        boolean hasCustomApi = false;
        for (KeyRead r : contractReads) {
            if (r.kind() == KeyRead.Kind.CUSTOM) {
                hasCustomApi = true;
            }
            if (!r.isLiteral() || r.kind() == KeyRead.Kind.UNKNOWN) {
                dynamicReads.add(r);
                if (r.pattern() != null && r.pattern().isTop()) {
                    hasTopRead = true;
                }
            }
        }

        // 记录被代码读取但仅在部分 profile 存在的键，供 drift 提升告警等级
        Map<String, KeyRead> partialReadEvidence = new LinkedHashMap<>();

        // ---- 1. missing & defaulted（所有目标 profile 均未提供该字面量键） ----
        Set<String> emittedMissingIds = new LinkedHashSet<>();
        for (KeyRead read : contractReads) {
            if (!read.isLiteral() || read.kind() == KeyRead.Kind.UNKNOWN) {
                continue;
            }
            String canon = RelaxedNames.canonical(read.key());
            List<String> absent = new ArrayList<>();
            List<String> present = new ArrayList<>();
            for (String profile : profiles) {
                if (indexByProfile.get(profile).containsReadKey(read.key(), canon)) {
                    present.add(profile);
                } else {
                    absent.add(profile);
                }
            }

            if (absent.isEmpty()) {
                continue;
            }
            if (!present.isEmpty()) {
                // 在部分 profile 存在、部分 profile 缺失 -> 归入跨环境漂移 (drift) 统一诊断
                partialReadEvidence.merge(canon, read,
                        (oldR, newR) -> (!oldR.hasDefault() ? oldR : newR));
                continue;
            }

            // 所有目标 profile 均缺失
            String groupId = canon + "@" + read.location() + "@" + read.hasDefault();
            if (!emittedMissingIds.add(groupId)) {
                continue;
            }

            String matchingEnv = findMatchingEnvKey(read.key(), config.envKeys());
            String suggestion = suggestClosestKey(canon, allBusinessKeys);

            String category = read.hasDefault() ? DEFAULTED : MISSING;
            String confidence;
            if (matchingEnv != null) {
                confidence = "possible";
            } else if (read.hasDefault() || read.kind() == KeyRead.Kind.CUSTOM) {
                confidence = "likely";
            } else {
                confidence = "definite";
            }

            StringBuilder detail = new StringBuilder();
            detail.append("所有目标 profile ").append(absent).append(" 均未定义，来源=").append(read.kindLabel());
            if (matchingEnv != null) {
                detail.append("（在 .env 中检测到等价环境变量 ").append(matchingEnv).append("）");
            }
            if (!suggestion.isEmpty()) {
                detail.append("；疑似拼写偏差，建议核对配置键 `").append(suggestion).append("`");
            }

            findings.add(new Finding(
                    category,
                    read.key(),
                    confidence,
                    read.location(),
                    detail.toString(),
                    suggestion,
                    read.primaryClass(),
                    "",
                    read.lineNumber()));
        }

        // ---- 2. dead（配置中存在，但没有任何字面量或非 TOP 模式覆盖） ----
        String deadConfidence = hasTopRead
                ? "possible"
                : (!dynamicReads.isEmpty() || hasCustomApi ? "likely" : "definite");

        for (Map.Entry<String, String> e : allBusinessKeys.entrySet()) {
            String canon = e.getKey();
            String rawKey = e.getValue();
            boolean covered = false;
            for (KeyRead r : contractReads) {
                if (covers(r, canon)) {
                    covered = true;
                    break;
                }
            }
            if (!covered) {
                ConfigLoader.KeyOrigin origin = config.keyOrigins().get(canon);
                String file = origin != null ? origin.file() : "";
                int line = origin != null ? origin.line() : 1;
                findings.add(new Finding(
                        DEAD,
                        rawKey,
                        deadConfidence,
                        "",
                        "没有任何代码字面量或模式读取该配置键",
                        "",
                        "",
                        file,
                        line));
            }
        }

        // ---- 3. drift（多 profile 下仅在部分环境定义） ----
        if (profiles.size() > 1) {
            for (Map.Entry<String, String> e : allBusinessKeys.entrySet()) {
                String canon = e.getKey();
                String rawKey = e.getValue();
                List<String> absent = new ArrayList<>();
                List<String> present = new ArrayList<>();
                for (String profile : profiles) {
                    if (indexByProfile.get(profile).containsReadKey(rawKey, canon)) {
                        present.add(profile);
                    } else {
                        absent.add(profile);
                    }
                }
                if (!absent.isEmpty() && !present.isEmpty()) {
                    KeyRead reader = findDirectReader(canon, partialReadEvidence, contractReads);
                    ConfigLoader.KeyOrigin origin = config.keyOrigins().get(canon);
                    String file = origin != null ? origin.file() : "";
                    int line = origin != null ? origin.line() : 1;

                    String conf = (reader != null && !reader.hasDefault()) ? "definite" : "likely";
                    StringBuilder detail = new StringBuilder();
                    detail.append("仅在 profile ").append(present)
                            .append(" 中存在，缺少于: ").append(absent);
                    String loc = "";
                    if (reader != null) {
                        loc = reader.location();
                        detail.append(reader.hasDefault()
                                ? "（代码带默认值读取于 " + loc + "）"
                                : "（高危：代码无默认值读取于 " + loc + "）");
                    }
                    findings.add(new Finding(
                            DRIFT,
                            rawKey,
                            conf,
                            loc,
                            detail.toString(),
                            "",
                            reader != null ? reader.primaryClass() : "",
                            file,
                            line));
                }
            }
        }

        // ---- 4. unknown（动态计算键与内嵌动态占位符诚实申报） ----
        for (KeyRead r : dynamicReads) {
            String patDesc = r.pattern() != null ? r.pattern().text() : "*";
            String detail = "动态计算键（" + r.kindLabel() + "，抽象模式=" + patDesc + "），无法折叠为单一字面量";
            findings.add(new Finding(
                    UNKNOWN,
                    r.key(),
                    "possible",
                    r.location(),
                    detail,
                    "",
                    r.primaryClass(),
                    "",
                    r.lineNumber()));
        }

        return findings;
    }

    /**
     * 判定静态读取点 {@code read} 是否覆盖规范化配置键 {@code canonConfigKey}。
     *
     * <p>可靠性原则：退化到 {@code TOP}（{@code *}）的未知读取<b>不</b>遮蔽死键（否则单处未知读取将令全仓死键检查失效），
     * 而是通过将死键置信度下调为 {@code possible} 诚实反映不确定性；具有明确前后缀约束的动态模式
     * （如 {@code feature.*}、{@code app.*.timeout}）则正常覆盖其命名空间下的配置键。
     */
    public static boolean covers(KeyRead read, String canonConfigKey) {
        if (read == null || canonConfigKey == null || read.pattern() == null) {
            return false;
        }
        if (read.pattern().isBottom() || read.pattern().isTop()) {
            return false;
        }
        StrVal cp = read.pattern().canonicalize();
        if (cp.isTop() || cp.isBottom()) {
            return false;
        }
        String indexErased = RelaxedNames.eraseIndices(canonConfigKey);
        String trailingStripped = RelaxedNames.stripTrailingIndices(canonConfigKey);

        if (cp.isConst()) {
            String target = cp.value();
            if (target.equals(canonConfigKey)
                    || target.equals(indexErased)
                    || target.equals(trailingStripped)) {
                return true;
            }
            return RelaxedNames.isUpperSnakeEnvKey(read.key())
                    && RelaxedNames.equivalent(read.key(), canonConfigKey);
        }
        return cp.matches(canonConfigKey)
                || cp.matches(indexErased)
                || (!trailingStripped.equals(canonConfigKey) && cp.matches(trailingStripped));
    }

    /** 计算仓库级配置契约覆盖率与汇总指标。 */
    public static Map<String, Integer> summary(List<KeyRead> reads, ConfigLoader.Loaded config) {
        Map<String, Integer> s = new LinkedHashMap<>();
        Set<String> businessRawKeys = new LinkedHashSet<>();
        for (String k : config.allKeys()) {
            if (!isFrameworkDirectiveKey(RelaxedNames.canonical(k))) {
                businessRawKeys.add(k);
            }
        }
        int total = businessRawKeys.size();
        int readCount = 0;
        for (String key : businessRawKeys) {
            String canon = RelaxedNames.canonical(key);
            for (KeyRead r : reads) {
                if (r.isSpringContract() && covers(r, canon)) {
                    readCount++;
                    break;
                }
            }
        }
        s.put("configKeys", total);
        s.put("readKeys", readCount);
        s.put("contractReads", (int) reads.stream().filter(KeyRead::isSpringContract).count());
        s.put("externalReads", (int) reads.stream().filter(r -> !r.isSpringContract()).count());
        s.put("envFileKeys", config.envKeys().size());
        return s;
    }

    static boolean isFrameworkDirectiveKey(String canonKey) {
        if (FRAMEWORK_DIRECTIVE_KEYS.contains(canonKey)) {
            return true;
        }
        String stripped = RelaxedNames.stripTrailingIndices(canonKey);
        return FRAMEWORK_DIRECTIVE_KEYS.contains(stripped);
    }

    private static KeyRead findDirectReader(String canon,
                                            Map<String, KeyRead> partialEvidence,
                                            List<KeyRead> contractReads) {
        KeyRead direct = partialEvidence.get(canon);
        if (direct != null) {
            return direct;
        }
        for (KeyRead r : contractReads) {
            if (r.isLiteral() && RelaxedNames.canonical(r.key()).equals(canon)) {
                return r;
            }
        }
        return null;
    }

    private static String findMatchingEnvKey(String propKey, Set<String> envKeys) {
        if (envKeys == null || envKeys.isEmpty()) {
            return null;
        }
        for (String envKey : envKeys) {
            if (RelaxedNames.equivalent(propKey, envKey)) {
                return envKey;
            }
        }
        return null;
    }

    /** 在已知配置键空间中寻找与缺失键编辑距离最近（<= 3）的候选键，辅助排查拼写错误。 */
    static String suggestClosestKey(String missingCanon, Map<String, String> allBusinessKeys) {
        if (missingCanon == null || missingCanon.length() < 3 || allBusinessKeys.isEmpty()) {
            return "";
        }
        String bestRaw = "";
        int bestDist = MAX_SUGGEST_DISTANCE + 1;
        for (Map.Entry<String, String> e : allBusinessKeys.entrySet()) {
            String cand = RelaxedNames.stripTrailingIndices(e.getKey());
            if (Math.abs(cand.length() - missingCanon.length()) > MAX_SUGGEST_DISTANCE) {
                continue;
            }
            int d = levenshtein(missingCanon, cand);
            if (d > 0 && d < bestDist) {
                bestDist = d;
                bestRaw = e.getValue();
            }
        }
        return bestRaw;
    }

    static int levenshtein(String a, String b) {
        int n = a.length();
        int m = b.length();
        int[] prev = new int[m + 1];
        int[] curr = new int[m + 1];
        for (int j = 0; j <= m; j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= n; i++) {
            curr[0] = i;
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= m; j++) {
                int cost = (ca == b.charAt(j - 1)) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[m];
    }
}
