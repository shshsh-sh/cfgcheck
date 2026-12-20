package cfgcheck;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多格式报告渲染引擎：支持 {@code text}、{@code json}、{@code sarif}（SARIF 2.1.0 含物理文件与行号定位）与自包含 {@code html}。
 */
public final class Report {

    public static final String VERSION = "0.2.0";
    private static final List<String> CATEGORIES =
            List.of(Checker.MISSING, Checker.DEFAULTED, Checker.DEAD, Checker.DRIFT, Checker.UNKNOWN);

    private Report() {
    }

    // =====================================================================
    // 1. 终端可读文本报告 (Text)
    // =====================================================================

    public static String text(List<KeyRead> reads,
                              ConfigLoader.Loaded config,
                              List<Checker.Finding> findings) {
        Map<String, Integer> summary = Checker.summary(reads, config);
        StringBuilder sb = new StringBuilder();
        sb.append("cfgcheck ").append(VERSION).append(" — Java/Spring 配置契约静态检查报告\n\n");
        sb.append("配置文件: ").append(config.files().size()).append(" 个\n");
        for (String f : config.files()) {
            sb.append("  ").append(relativizeIfUnderCwd(f)).append('\n');
        }
        sb.append("目标 profile: ").append(String.join(", ", config.profiles())).append('\n');
        sb.append("读取点: ").append(reads.size()).append(" 个（Spring 契约 ")
                .append(summary.get("contractReads"))
                .append("，外部键源 ").append(summary.get("externalReads")).append("）\n");
        if (!config.envKeys().isEmpty()) {
            sb.append(".env 环境变量: ").append(config.envKeys().size()).append(" 个 ")
                    .append(config.envKeys()).append('\n');
        }
        if (!config.problems().isEmpty()) {
            sb.append("文件/导入告警:\n");
            config.problems().forEach((k, v) ->
                    sb.append("  ").append(k).append(": ").append(v).append('\n'));
        }

        int total = summary.get("configKeys");
        int read = summary.get("readKeys");
        String pct = total == 0 ? "0.0" : String.format("%.1f", read * 100.0 / total);
        sb.append("\n汇总: 业务配置键 ").append(total).append(" 个，已被代码覆盖 ").append(read)
                .append(" (").append(pct).append("%)");
        for (String cat : CATEGORIES) {
            long n = findings.stream().filter(f -> f.category().equals(cat)).count();
            sb.append("，").append(label(cat)).append(' ').append(n);
        }
        sb.append('\n');

        for (String cat : CATEGORIES) {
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
                } else if (f.file() != null && !f.file().isEmpty()) {
                    sb.append("      in ").append(relativizeIfUnderCwd(f.file()))
                            .append(':').append(f.line()).append('\n');
                }
                if (f.detail() != null && !f.detail().isEmpty()) {
                    sb.append("      ").append(f.detail()).append('\n');
                }
            }
        }

        List<KeyRead> external = reads.stream().filter(r -> !r.isSpringContract()).toList();
        if (!external.isEmpty()) {
            sb.append("\n== 外部键源（独立审计，不混入 application 配置空间） [")
                    .append(external.size()).append("] ==\n");
            for (KeyRead r : external) {
                String envNote = "";
                if (r.kind() == KeyRead.Kind.SYSTEM_ENV && r.isLiteral()) {
                    envNote = config.envKeys().contains(r.key()) ? "  [.env 已定义]" : "  [.env 未定义]";
                }
                sb.append("  [").append(r.kind().name().toLowerCase()).append("] ")
                        .append(r.pattern().text()).append("  at ").append(r.location())
                        .append(envNote).append('\n');
            }
        }
        return sb.toString();
    }

    // =====================================================================
    // 2. 机器可读 JSON 报告 (JSON)
    // =====================================================================

    public static String json(List<KeyRead> reads,
                              ConfigLoader.Loaded config,
                              List<Checker.Finding> findings) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("tool", "cfgcheck");
        root.put("version", VERSION);
        root.put("files", config.files().stream().map(Report::relativizeIfUnderCwd).toList());
        root.put("profiles", config.profiles());
        root.put("envKeys", config.envKeys());
        root.put("problems", config.problems());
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
            m.put("primaryClass", r.primaryClass());
            m.put("lineNumber", r.lineNumber());
            m.put("springContract", r.isSpringContract());
            readList.add(m);
        }
        root.put("reads", readList);
        return toJson(root);
    }

    // =====================================================================
    // 3. GitHub Code Scanning 兼容 SARIF 2.1.0 报告 (含 physicalLocation)
    // =====================================================================

    public static String sarif(List<KeyRead> reads,
                               ConfigLoader.Loaded config,
                               List<Checker.Finding> findings) {
        return sarif(reads, config, findings, List.of());
    }

    public static String sarif(List<KeyRead> reads,
                               ConfigLoader.Loaded config,
                               List<Checker.Finding> findings,
                               List<Path> srcDirs) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("$schema", "https://json.schemastore.org/sarif-2.1.0.json");
        root.put("version", "2.1.0");

        Map<String, Object> driver = new LinkedHashMap<>();
        driver.put("name", "cfgcheck");
        driver.put("version", VERSION);
        driver.put("informationUri", "https://github.com/pascal-lab/Tai-e");

        List<Map<String, Object>> rules = new ArrayList<>();
        for (String cat : CATEGORIES) {
            Map<String, Object> rule = new LinkedHashMap<>();
            rule.put("id", "cfgcheck/" + cat);
            rule.put("name", cat);
            rule.put("shortDescription", Map.of("text", label(cat) + " (" + cat + ")"));
            rule.put("defaultConfiguration", Map.of("level", level(cat)));
            rules.add(rule);
        }
        driver.put("rules", rules);

        String fallbackConfigUri = config.files().isEmpty()
                ? "src/main/resources/application.yml"
                : toUriPath(relativizeIfUnderCwd(config.files().get(0)));

        List<Map<String, Object>> results = new ArrayList<>();
        for (Checker.Finding f : findings) {
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("ruleId", "cfgcheck/" + f.category());
            res.put("level", level(f.category()));

            StringBuilder msg = new StringBuilder();
            msg.append('[').append(f.confidence()).append("] ")
                    .append(label(f.category())).append(": ").append(f.key());
            if (f.detail() != null && !f.detail().isEmpty()) {
                msg.append(" — ").append(f.detail());
            }
            res.put("message", Map.of("text", msg.toString()));
            res.put("properties", Map.of(
                    "confidence", f.confidence(),
                    "category", f.category(),
                    "suggestion", f.suggestion() == null ? "" : f.suggestion()));

            // 构造 GitHub Code Scanning 必需的 physicalLocation (artifactLocation.uri + region.startLine)
            String artifactUri;
            int startLine = Math.max(f.line(), 1);
            if (f.file() != null && !f.file().isEmpty()) {
                artifactUri = toUriPath(relativizeIfUnderCwd(f.file()));
            } else if (f.primaryClass() != null && !f.primaryClass().isEmpty()) {
                artifactUri = resolveJavaSourceUri(f.primaryClass(), srcDirs);
            } else {
                artifactUri = fallbackConfigUri;
            }

            Map<String, Object> locationObj = new LinkedHashMap<>();
            locationObj.put("physicalLocation", Map.of(
                    "artifactLocation", Map.of("uri", artifactUri),
                    "region", Map.of("startLine", startLine)));

            if (f.location() != null && !f.location().isEmpty()) {
                locationObj.put("logicalLocations", List.of(Map.of(
                        "fullyQualifiedName", f.location(),
                        "kind", "member")));
            }
            res.put("locations", List.of(locationObj));
            results.add(res);
        }

        Map<String, Object> run = new LinkedHashMap<>();
        run.put("tool", Map.of("driver", driver));
        run.put("results", results);
        root.put("runs", List.of(run));
        return toJson(root);
    }

    // =====================================================================
    // 4. 单文件自包含交互式 HTML 覆盖率看板 (HTML)
    // =====================================================================

    public static String html(List<KeyRead> reads,
                              ConfigLoader.Loaded config,
                              List<Checker.Finding> findings) {
        Map<String, Integer> summary = Checker.summary(reads, config);
        int total = summary.get("configKeys");
        int read = summary.get("readKeys");
        double ratio = total == 0 ? 100.0 : (read * 100.0 / total);
        String pctText = String.format("%.1f%%", ratio);

        StringBuilder sb = new StringBuilder(8192);
        sb.append("""
                <!DOCTYPE html>
                <html lang="zh-CN">
                <head>
                  <meta charset="UTF-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1.0">
                  <title>cfgcheck 配置契约检查报告</title>
                  <style>
                    :root { --bg:#f8fafc; --card:#ffffff; --border:#e2e8f0; --text:#0f172a; --muted:#64748b;
                            --err:#dc2626; --warn:#d97706; --info:#2563eb; --ok:#16a34a; }
                    * { box-sizing: border-box; }
                    body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                           background: var(--bg); color: var(--text); margin: 0; padding: 28px; line-height: 1.5; }
                    .container { max-width: 1120px; margin: 0 auto; }
                    header { display: flex; justify-content: space-between; align-items: baseline;
                             border-bottom: 1px solid var(--border); padding-bottom: 16px; margin-bottom: 24px; }
                    h1 { font-size: 1.5rem; margin: 0; }
                    .meta { color: var(--muted); font-size: 0.9rem; }
                    .cards { display: grid; grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
                             gap: 14px; margin-bottom: 24px; }
                    .card { background: var(--card); border: 1px solid var(--border); border-radius: 10px;
                            padding: 16px; box-shadow: 0 1px 2px rgba(0,0,0,0.03); }
                    .card .label { font-size: 0.82rem; color: var(--muted); }
                    .card .val { font-size: 1.65rem; font-weight: 700; margin-top: 4px; }
                    .bar-wrap { background: #e2e8f0; height: 10px; border-radius: 999px; overflow: hidden; margin-top: 8px; }
                    .bar { background: var(--ok); height: 100%; }
                    section { background: var(--card); border: 1px solid var(--border); border-radius: 10px;
                              padding: 18px 20px; margin-bottom: 20px; }
                    h2 { font-size: 1.1rem; margin: 0 0 12px 0; }
                    table { width: 100%; border-collapse: collapse; font-size: 0.9rem; }
                    th, td { text-align: left; padding: 10px 8px; border-bottom: 1px solid var(--border); vertical-align: top; }
                    th { color: var(--muted); font-weight: 600; background: #f1f5f9; }
                    code { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
                           background: #f1f5f9; padding: 2px 6px; border-radius: 4px; font-size: 0.85rem; }
                    .badge { display: inline-block; padding: 2px 8px; border-radius: 999px; font-size: 0.76rem; font-weight: 600; }
                    .b-missing, .b-definite { background: #fee2e2; color: var(--err); }
                    .b-defaulted, .b-dead, .b-drift, .b-likely { background: #fef3c7; color: var(--warn); }
                    .b-unknown, .b-possible { background: #dbeafe; color: var(--info); }
                  </style>
                </head>
                <body>
                <div class="container">
                """);

        sb.append("<header><div><h1>cfgcheck ").append(esc(VERSION))
                .append(" — 配置契约审计看板</h1><div class=\"meta\">目标 Profile: ")
                .append(esc(String.join(", ", config.profiles())))
                .append(" | 配置文件: ").append(config.files().size())
                .append(" 个 | 代码读取点: ").append(reads.size()).append(" 个</div></div></header>\n");

        sb.append("<div class=\"cards\">");
        sb.append("<div class=\"card\"><div class=\"label\">配置键覆盖率</div><div class=\"val\">")
                .append(esc(pctText)).append("</div><div class=\"meta\">")
                .append(read).append(" / ").append(total).append(" 业务键被覆盖</div>")
                .append("<div class=\"bar-wrap\"><div class=\"bar\" style=\"width:")
                .append(String.format("%.1f", Math.min(100.0, ratio))).append("%\"></div></div></div>");
        for (String cat : CATEGORIES) {
            long count = findings.stream().filter(f -> f.category().equals(cat)).count();
            sb.append("<div class=\"card\"><div class=\"label\">").append(esc(label(cat)))
                    .append(" (").append(esc(cat)).append(")</div><div class=\"val\">")
                    .append(count).append("</div></div>");
        }
        sb.append("</div>\n");

        sb.append("<section><h2>诊断明细（共 ").append(findings.size()).append(" 项）</h2>");
        if (findings.isEmpty()) {
            sb.append("<p class=\"meta\">未发现配置契约违例，所有代码读取与配置文件完全对齐。</p>");
        } else {
            sb.append("<table><thead><tr><th>类别</th><th>置信度</th><th>配置键 / 模式</th><th>位置</th><th>证据与建议</th></tr></thead><tbody>");
            for (Checker.Finding f : findings) {
                String locText = !f.location().isEmpty()
                        ? f.location()
                        : (!f.file().isEmpty() ? relativizeIfUnderCwd(f.file()) + ":" + f.line() : "-");
                sb.append("<tr><td><span class=\"badge b-").append(esc(f.category())).append("\">")
                        .append(esc(label(f.category()))).append("</span></td>")
                        .append("<td><span class=\"badge b-").append(esc(f.confidence())).append("\">")
                        .append(esc(f.confidence())).append("</span></td>")
                        .append("<td><code>").append(esc(f.key())).append("</code></td>")
                        .append("<td><code>").append(esc(locText)).append("</code></td>")
                        .append("<td>").append(esc(f.detail()));
                if (f.suggestion() != null && !f.suggestion().isEmpty()) {
                    sb.append("<br><strong>建议近似键:</strong> <code>").append(esc(f.suggestion())).append("</code>");
                }
                sb.append("</td></tr>\n");
            }
            sb.append("</tbody></table>");
        }
        sb.append("</section>\n");

        List<KeyRead> external = reads.stream().filter(r -> !r.isSpringContract()).toList();
        if (!external.isEmpty()) {
            sb.append("<section><h2>外部键源读取（").append(external.size()).append(" 项）</h2>")
                    .append("<table><thead><tr><th>来源</th><th>键 / 模式</th><th>代码位置</th><th>.env 状态</th></tr></thead><tbody>");
            for (KeyRead r : external) {
                String envStatus = (r.kind() == KeyRead.Kind.SYSTEM_ENV && r.isLiteral())
                        ? (config.envKeys().contains(r.key()) ? ".env 已提供" : ".env 未提供")
                        : "-";
                sb.append("<tr><td><code>").append(esc(r.kind().name())).append("</code></td>")
                        .append("<td><code>").append(esc(r.pattern().text())).append("</code></td>")
                        .append("<td><code>").append(esc(r.location())).append("</code></td>")
                        .append("<td>").append(esc(envStatus)).append("</td></tr>\n");
            }
            sb.append("</tbody></table></section>\n");
        }

        sb.append("</div></body></html>\n");
        return sb.toString();
    }

    // =====================================================================
    // 辅助函数
    // =====================================================================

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

    private static String level(String category) {
        return switch (category) {
            case Checker.MISSING -> "error";
            case Checker.UNKNOWN -> "note";
            default -> "warning";
        };
    }

    private static String resolveJavaSourceUri(String className, List<Path> srcDirs) {
        String topClass = className;
        int dollar = topClass.indexOf('$');
        if (dollar > 0) {
            topClass = topClass.substring(0, dollar);
        }
        String relJava = topClass.replace('.', '/') + ".java";
        if (srcDirs != null) {
            for (Path dir : srcDirs) {
                Path candidate = dir.resolve(relJava);
                if (Files.isRegularFile(candidate)) {
                    return toUriPath(relativizeIfUnderCwd(candidate.toAbsolutePath().normalize().toString()));
                }
            }
        }
        Path defaultMavenPath = Path.of("src/main/java").resolve(relJava);
        if (Files.isRegularFile(defaultMavenPath)) {
            return toUriPath(defaultMavenPath.toString());
        }
        return "src/main/java/" + relJava;
    }

    private static String relativizeIfUnderCwd(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "";
        }
        try {
            Path cwd = Path.of("").toAbsolutePath().normalize();
            Path target = Path.of(rawPath).toAbsolutePath().normalize();
            if (target.startsWith(cwd)) {
                return cwd.relativize(target).toString();
            }
        } catch (RuntimeException ignored) {
            // 保留原字符串
        }
        return rawPath;
    }

    private static String toUriPath(String path) {
        String p = path.replace('\\', '/');
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        return p;
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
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
