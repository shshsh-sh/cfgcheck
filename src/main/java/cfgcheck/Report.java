package cfgcheck;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 输出：文本 / JSON / SARIF 2.1.0。 */
public final class Report {

    public static final String VERSION = "0.1.0";

    private Report() {
    }

    // ------------------------------------------------------------------
    // 文本
    // ------------------------------------------------------------------

    public static String text(List<KeyRead> reads, ConfigLoader.Loaded config,
                              List<Checker.Finding> findings) {
        Map<String, Integer> summary = Checker.summary(reads, config);
        StringBuilder sb = new StringBuilder();
        sb.append("cfgcheck ").append(VERSION).append(" — Java 配置契约检查\n\n");
        sb.append("配置文件: ").append(config.files().size()).append(" 个\n");
        for (String f : config.files()) {
            sb.append("  ").append(f).append('\n');
        }
        sb.append("profile: ").append(String.join(", ", config.profiles())).append('\n');
        long contract = reads.stream().filter(KeyRead::isSpringContract).count();
        sb.append("读取点: ").append(reads.size()).append(" 个（Spring 契约 ")
                .append(contract).append("，外部键源 ").append(reads.size() - contract).append("）\n");
        if (!config.problems().isEmpty()) {
            sb.append("解析失败: \n");
            config.problems().forEach((k, v) -> sb.append("  ").append(k).append(": ").append(v).append('\n'));
        }

        int total = summary.get("configKeys");
        int read = summary.get("readKeys");
        sb.append("\n汇总: 配置键 ").append(total).append(" 个，被读 ").append(read)
                .append(" (").append(total == 0 ? "0" : String.format("%.1f", read * 100.0 / total))
                .append("%)");
        for (String cat : List.of("missing", "defaulted", "dead", "drift", "unknown")) {
            long n = findings.stream().filter(f -> f.category().equals(cat)).count();
            sb.append("，").append(label(cat)).append(' ').append(n);
        }
        sb.append('\n');

        for (String cat : List.of("missing", "defaulted", "dead", "drift", "unknown")) {
            List<Checker.Finding> list = findings.stream()
                    .filter(f -> f.category().equals(cat)).toList();
            if (list.isEmpty()) {
                continue;
            }
            sb.append("\n== ").append(label(cat)).append(" (").append(cat).append(") [")
                    .append(list.size()).append("] ==\n");
            for (Checker.Finding f : list) {
                sb.append("  [").append(f.confidence()).append("] ").append(f.key()).append('\n');
                if (f.location() != null && !f.location().isEmpty()) {
                    sb.append("      at ").append(f.location()).append('\n');
                }
                if (f.detail() != null && !f.detail().isEmpty()) {
                    sb.append("      ").append(f.detail()).append('\n');
                }
            }
        }

        List<KeyRead> external = reads.stream().filter(r -> !r.isSpringContract()).toList();
        if (!external.isEmpty()) {
            sb.append("\n== 外部键源（不参与 yml 比对） [").append(external.size()).append("] ==\n");
            for (KeyRead r : external) {
                sb.append("  [").append(r.kind().name().toLowerCase()).append("] ")
                        .append(r.pattern().text()).append("  at ").append(r.location()).append('\n');
            }
        }
        return sb.toString();
    }

    private static String label(String category) {
        return switch (category) {
            case Checker.MISSING -> "缺键";
            case Checker.DEFAULTED -> "缺键(有默认)";
            case Checker.DEAD -> "死键";
            case Checker.DRIFT -> "漂移";
            case Checker.UNKNOWN -> "无法判定";
            default -> category;
        };
    }

    // ------------------------------------------------------------------
    // JSON
    // ------------------------------------------------------------------

    public static String json(List<KeyRead> reads, ConfigLoader.Loaded config,
                              List<Checker.Finding> findings) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("tool", "cfgcheck");
        root.put("version", VERSION);
        root.put("files", config.files());
        root.put("profiles", config.profiles());
        root.put("summary", Checker.summary(reads, config));
        root.put("findings", findings);
        List<Map<String, Object>> readList = new ArrayList<>();
        for (KeyRead r : reads) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", r.key());
            m.put("pattern", r.pattern().text());
            m.put("kind", r.kind().name());
            m.put("hasDefault", r.hasDefault());
            m.put("location", r.location());
            m.put("springContract", r.isSpringContract());
            readList.add(m);
        }
        root.put("reads", readList);
        return toJson(root);
    }

    // ------------------------------------------------------------------
    // SARIF
    // ------------------------------------------------------------------

    public static String sarif(List<KeyRead> reads, ConfigLoader.Loaded config,
                               List<Checker.Finding> findings) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("$schema", "https://json.schemastore.org/sarif-2.1.0.json");
        root.put("version", "2.1.0");

        Map<String, Object> run = new LinkedHashMap<>();
        Map<String, Object> tool = new LinkedHashMap<>();
        Map<String, Object> driver = new LinkedHashMap<>();
        driver.put("name", "cfgcheck");
        driver.put("version", VERSION);
        List<Map<String, Object>> rules = new ArrayList<>();
        for (String cat : List.of("missing", "defaulted", "dead", "drift", "unknown")) {
            Map<String, Object> rule = new LinkedHashMap<>();
            rule.put("id", cat);
            rule.put("shortDescription", Map.of("text", label(cat) + " 配置键"));
            rules.add(rule);
        }
        driver.put("rules", rules);
        tool.put("driver", driver);
        run.put("tool", tool);

        List<Map<String, Object>> results = new ArrayList<>();
        for (Checker.Finding f : findings) {
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("ruleId", f.category());
            res.put("level", level(f.category()));
            Map<String, Object> message = new LinkedHashMap<>();
            StringBuilder text = new StringBuilder();
            text.append(label(f.category())).append(": ").append(f.key());
            if (f.detail() != null && !f.detail().isEmpty()) {
                text.append(" (").append(f.detail()).append(")");
            }
            if (f.location() != null && !f.location().isEmpty()) {
                text.append(" @ ").append(f.location());
            }
            message.put("text", text.toString());
            res.put("message", message);
            if (f.location() != null && !f.location().isEmpty()) {
                Map<String, Object> logical = new LinkedHashMap<>();
                logical.put("fullyQualifiedName", f.location());
                logical.put("kind", "function");
                res.put("locations", List.of(Map.of("logicalLocations", List.of(logical))));
            }
            results.add(res);
        }
        run.put("results", results);
        root.put("runs", List.of(run));
        return toJson(root);
    }

    private static String level(String category) {
        return switch (category) {
            case Checker.MISSING -> "error";
            case Checker.UNKNOWN -> "note";
            default -> "warning";
        };
    }

    private static String toJson(Object value) {
        try {
            ObjectMapper mapper = new ObjectMapper();
            mapper.enable(SerializationFeature.INDENT_OUTPUT);
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("JSON 序列化失败", e);
        }
    }
}
