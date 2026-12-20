package cfgcheck;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

/**
 * 多格式配置文件解析、{@code spring.config.import} 导入链展开与多环境 Profile 合并引擎。
 *
 * <p>核心能力：
 * <ul>
 *   <li>支持 {@code .properties}（含转义、Unicode、跨行续行及精确定义行号）、
 *       {@code .yml/.yaml}（基于 {@code Yaml.composeAll} AST 遍历，原生支持 {@code ---} 多文档流、
 *       避免 YAML 1.1 {@code on/off} 布尔键名误转，并精确记录每个键的定义文件与行号）、{@code .env}；</li>
 *   <li>支持 Spring Boot 2.4+ {@code spring.config.activate.on-profile} 与传统 {@code spring.profiles} 多文档条件分流；</li>
 *   <li>支持 {@code spring.config.import} 递归导入链（兼容 {@code optional:}、{@code classpath:}、{@code file:} 及环路检测）；</li>
 *   <li>严格区分<b>显式 {@code --profile} 聚焦审查模式</b>与<b>默认全仓多 Profile 漂移审查模式</b>。</li>
 * </ul>
 */
public final class ConfigLoader {

    private static final Pattern APP_FILE = Pattern.compile(
            "^(?:application|bootstrap)(?:-([A-Za-z0-9_.-]+))?\\.(properties|ya?ml)$");

    /** 单个配置键在物理配置文件中的定义位置。 */
    public record KeyOrigin(String file, int line, String rawKey) {
    }

    /** 单个解析后的文档块（一个 YAML 文件可包含多个由 --- 分隔的文档块）。 */
    record ParsedDoc(String targetProfile, Map<String, String> entries, Map<String, Integer> lines) {
    }

    /**
     * @param byProfile       目标审查 profile -> 合并后的有效键值表
     * @param rawFiles        文件路径 -> 文件内所有展开后的键值表
     * @param keyOrigins      规范化键名 -> 首次/主定义位置（供 SARIF physicalLocation 与诊断提示使用）
     * @param envEntries      .env 文件中的键值对
     * @param envOrigins      .env 键名 -> 定义位置
     * @param profiles        本次纳入契约审查的目标 profile 列表
     * @param files           实际读取的所有配置文件路径列表
     * @param problems        解析或必选导入失败的文件及原因
     */
    public record Loaded(
            Map<String, Map<String, String>> byProfile,
            Map<String, Map<String, String>> rawFiles,
            Map<String, KeyOrigin> keyOrigins,
            Map<String, String> envEntries,
            Map<String, KeyOrigin> envOrigins,
            List<String> profiles,
            List<String> files,
            Map<String, String> problems) {

        public Loaded(Map<String, Map<String, String>> byProfile,
                      Map<String, Map<String, String>> rawFiles,
                      Set<String> envKeys,
                      List<String> profiles,
                      List<String> files,
                      Map<String, String> problems) {
            this(byProfile, rawFiles, buildFallbackOrigins(byProfile, files),
                    toEmptyValueMap(envKeys), Map.of(), profiles, files, problems);
        }

        private static Map<String, String> toEmptyValueMap(Set<String> keys) {
            Map<String, String> m = new LinkedHashMap<>();
            if (keys != null) {
                keys.forEach(k -> m.put(k, ""));
            }
            return m;
        }

        private static Map<String, KeyOrigin> buildFallbackOrigins(
                Map<String, Map<String, String>> byProfile, List<String> files) {
            Map<String, KeyOrigin> origins = new LinkedHashMap<>();
            String defaultFile = (files == null || files.isEmpty()) ? "application.yml" : files.get(0);
            byProfile.values().forEach(m -> m.keySet().forEach(k ->
                    origins.putIfAbsent(RelaxedNames.canonical(k), new KeyOrigin(defaultFile, 1, k))));
            return origins;
        }

        public Set<String> envKeys() {
            return envEntries.keySet();
        }

        /** 所有目标审查 profile 中的原始配置键并集。 */
        public Set<String> allKeys() {
            Set<String> keys = new LinkedHashSet<>();
            byProfile.values().forEach(m -> keys.addAll(m.keySet()));
            return keys;
        }
    }

    private ConfigLoader() {
    }

    public static Loaded load(List<Path> dirs, List<Path> explicitFiles, List<String> cliProfiles) {
        List<Path> searchDirs = dirs == null ? List.of() : dirs.stream().filter(Files::isDirectory).toList();
        Map<String, Path> initialFiles = new LinkedHashMap<>();

        for (Path dir : searchDirs) {
            try (Stream<Path> stream = Files.walk(dir, 8)) {
                stream.filter(Files::isRegularFile)
                        .filter(p -> {
                            String name = p.getFileName().toString();
                            return APP_FILE.matcher(name).matches()
                                    || name.equals(".env")
                                    || name.equals("application.env");
                        })
                        .sorted()
                        .forEach(p -> initialFiles.put(normalizePath(p), p));
            } catch (IOException ignored) {
                // 跳过不可访问目录
            }
        }
        if (explicitFiles != null) {
            for (Path p : explicitFiles) {
                if (Files.isRegularFile(p)) {
                    initialFiles.put(normalizePath(p), p);
                }
            }
        }

        Map<String, Map<String, String>> rawFiles = new LinkedHashMap<>();
        Map<String, String> problems = new LinkedHashMap<>();
        Map<String, String> base = new LinkedHashMap<>();
        Map<String, Map<String, String>> profileEntries = new LinkedHashMap<>();
        Map<String, KeyOrigin> keyOrigins = new LinkedHashMap<>();
        Map<String, String> envEntries = new LinkedHashMap<>();
        Map<String, KeyOrigin> envOrigins = new LinkedHashMap<>();
        List<String> loadedFileList = new ArrayList<>();

        // 使用队列处理初始文件与 spring.config.import 递归导入链（带环路检测）
        record QueuedFile(Path file, String inheritedProfile) {
        }
        Deque<QueuedFile> queue = new ArrayDeque<>();
        Set<String> visitedFiles = new LinkedHashSet<>();

        for (Path p : initialFiles.values()) {
            String norm = normalizePath(p);
            if (visitedFiles.add(norm)) {
                Matcher m = APP_FILE.matcher(p.getFileName().toString());
                String fileProfile = (m.matches() && m.group(1) != null) ? m.group(1) : null;
                queue.add(new QueuedFile(p, fileProfile));
            }
        }

        while (!queue.isEmpty()) {
            QueuedFile qf = queue.poll();
            Path file = qf.file();
            String pathStr = normalizePath(file);
            String name = file.getFileName().toString();
            loadedFileList.add(pathStr);

            try {
                if (name.equals(".env") || name.equals("application.env")) {
                    ParsedDoc envDoc = parseEnvWithLines(Files.readString(file, StandardCharsets.UTF_8));
                    envEntries.putAll(envDoc.entries());
                    envDoc.entries().keySet().forEach(k -> envOrigins.putIfAbsent(
                            k, new KeyOrigin(pathStr, envDoc.lines().getOrDefault(k, 1), k)));
                    continue;
                }

                List<ParsedDoc> docs = parseConfigDocuments(file, name, qf.inheritedProfile());
                Map<String, String> combinedRaw = new LinkedHashMap<>();

                for (ParsedDoc doc : docs) {
                    combinedRaw.putAll(doc.entries());
                    for (String k : doc.entries().keySet()) {
                        int line = doc.lines().getOrDefault(k, 1);
                        keyOrigins.put(RelaxedNames.canonical(k), new KeyOrigin(pathStr, line, k));
                    }

                    if (doc.targetProfile() == null || doc.targetProfile().isEmpty()) {
                        base.putAll(doc.entries());
                    } else {
                        for (String prof : splitCommaList(doc.targetProfile())) {
                            // 跳过否定表达式如 !prod 的静态直接归并，避免污染具名 profile
                            if (!prof.startsWith("!")) {
                                profileEntries.computeIfAbsent(prof, k -> new LinkedHashMap<>())
                                        .putAll(doc.entries());
                            }
                        }
                    }

                    // 解析 spring.config.import 导入链
                    String importSpec = doc.entries().get("spring.config.import");
                    if (importSpec == null) {
                        importSpec = collectIndexedImports(doc.entries());
                    }
                    if (importSpec != null && !importSpec.isBlank()) {
                        for (String item : splitCommaList(importSpec)) {
                            resolveImport(item, file.getParent(), searchDirs, doc.targetProfile(),
                                    visitedFiles, problems)
                                    .forEach(imp -> queue.add(new QueuedFile(imp, doc.targetProfile())));
                        }
                    }
                }
                rawFiles.put(pathStr, combinedRaw);
            } catch (IOException | RuntimeException ex) {
                problems.put(pathStr, String.valueOf(ex.getMessage()));
            }
        }

        // 计算包含的 include profile 映射
        List<String> globalIncludes = splitCommaList(base.get("spring.profiles.include"));

        // 确定目标审查 Profile 集合：
        // - 若 CLI 显式指定了 --profile，仅聚焦审查用户指定的目标 profile（精准单环境/指定环境门禁）；
        // - 若 CLI 未指定 --profile，默认进入全仓审计模式：纳入 default（或 active）以及所有已发现的具名 profile。
        boolean explicitCliProfiles = cliProfiles != null && !cliProfiles.isEmpty();
        List<String> targetProfiles = new ArrayList<>();
        if (explicitCliProfiles) {
            for (String p : cliProfiles) {
                for (String sub : splitCommaList(p)) {
                    if (!targetProfiles.contains(sub)) {
                        targetProfiles.add(sub);
                    }
                }
            }
        } else {
            List<String> active = splitCommaList(base.get("spring.profiles.active"));
            if (active.isEmpty()) {
                targetProfiles.add("default");
            } else {
                targetProfiles.addAll(active);
            }
            for (String inc : globalIncludes) {
                if (!targetProfiles.contains(inc)) {
                    targetProfiles.add(inc);
                }
            }
            for (String discovered : profileEntries.keySet()) {
                if (!targetProfiles.contains(discovered)) {
                    targetProfiles.add(discovered);
                }
            }
        }
        if (targetProfiles.isEmpty()) {
            targetProfiles.add("default");
        }

        Map<String, Map<String, String>> byProfile = new LinkedHashMap<>();
        for (String profile : targetProfiles) {
            Map<String, String> merged = new LinkedHashMap<>(base);
            for (String inc : globalIncludes) {
                Map<String, String> incEntries = profileEntries.get(inc);
                if (incEntries != null) {
                    merged.putAll(incEntries);
                }
            }
            Map<String, String> own = profileEntries.get(profile);
            if (own != null) {
                for (String localInc : splitCommaList(own.get("spring.profiles.include"))) {
                    Map<String, String> li = profileEntries.get(localInc);
                    if (li != null) {
                        merged.putAll(li);
                    }
                }
                merged.putAll(own);
            }
            byProfile.put(profile, merged);
        }

        return new Loaded(byProfile, rawFiles, keyOrigins, envEntries, envOrigins,
                targetProfiles, loadedFileList, problems);
    }

    // =====================================================================
    // 1. spring.config.import 导入链解析
    // =====================================================================

    private static String collectIndexedImports(Map<String, String> entries) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, String> e : entries.entrySet()) {
            if (e.getKey().startsWith("spring.config.import[") && !e.getValue().isBlank()) {
                parts.add(e.getValue());
            }
        }
        return parts.isEmpty() ? null : String.join(",", parts);
    }

    private static List<Path> resolveImport(String rawSpec,
                                            Path currentDir,
                                            List<Path> searchDirs,
                                            String currentProfile,
                                            Set<String> visitedFiles,
                                            Map<String, String> problems) {
        String spec = rawSpec.trim();
        boolean optional = false;
        if (spec.startsWith("optional:")) {
            optional = true;
            spec = spec.substring("optional:".length()).trim();
        }
        if (spec.startsWith("configtree:")) {
            return List.of();
        }
        boolean classpathOnly = false;
        if (spec.startsWith("classpath:")) {
            classpathOnly = true;
            spec = spec.substring("classpath:".length()).trim();
        } else if (spec.startsWith("file:")) {
            spec = spec.substring("file:".length()).trim();
        }
        if (spec.startsWith("/")) {
            spec = spec.substring(1);
        }
        if (spec.isEmpty()) {
            return List.of();
        }

        List<Path> candidates = new ArrayList<>();
        if (!classpathOnly && currentDir != null) {
            candidates.add(currentDir.resolve(spec));
        }
        for (Path dir : searchDirs) {
            candidates.add(dir.resolve(spec));
        }

        List<Path> resolved = new ArrayList<>();
        boolean foundAny = false;
        for (Path cand : candidates) {
            if (Files.isRegularFile(cand)) {
                foundAny = true;
                String norm = normalizePath(cand);
                if (visitedFiles.add(norm)) {
                    resolved.add(cand);
                }
                break;
            }
        }
        if (!foundAny && !optional) {
            problems.put("import:" + rawSpec,
                    "未找到必选导入配置文件: " + spec + (currentProfile != null ? " (profile=" + currentProfile + ")" : ""));
        }
        return resolved;
    }

    // =====================================================================
    // 2. 多文档 YAML AST 解析（含精确行号与 on-profile 路由）与 Properties 解析
    // =====================================================================

    private static List<ParsedDoc> parseConfigDocuments(Path file, String name, String defaultProfile)
            throws IOException {
        String content = Files.readString(file, StandardCharsets.UTF_8);
        if (name.endsWith(".properties")) {
            ParsedDoc doc = parsePropertiesWithLines(content);
            String activated = firstNonBlank(
                    doc.entries().get("spring.config.activate.on-profile"),
                    defaultProfile);
            return List.of(new ParsedDoc(activated, doc.entries(), doc.lines()));
        }
        return parseYamlDocuments(content, defaultProfile);
    }

    static List<ParsedDoc> parseYamlDocuments(String yamlText, String defaultProfile) {
        List<ParsedDoc> docs = new ArrayList<>();
        Yaml yaml = new Yaml();
        try (Reader reader = new StringReader(yamlText)) {
            for (Node root : yaml.composeAll(reader)) {
                if (root == null) {
                    continue;
                }
                Map<String, String> entries = new LinkedHashMap<>();
                Map<String, Integer> lines = new LinkedHashMap<>();
                flattenYamlNode("", root, entries, lines);
                String onProfile = firstNonBlank(
                        entries.get("spring.config.activate.on-profile"),
                        legacySpringProfilesKey(entries),
                        defaultProfile);
                docs.add(new ParsedDoc(onProfile, entries, lines));
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        if (docs.isEmpty()) {
            docs.add(new ParsedDoc(defaultProfile, Map.of(), Map.of()));
        }
        return docs;
    }

    private static String legacySpringProfilesKey(Map<String, String> entries) {
        // 兼容 Spring Boot 2.3 及更早的单值 spring.profiles: prod（注意与 spring.profiles.active 区分）
        return entries.get("spring.profiles");
    }

    private static void flattenYamlNode(String prefix,
                                        Node node,
                                        Map<String, String> entries,
                                        Map<String, Integer> lines) {
        if (node instanceof MappingNode mapNode) {
            List<NodeTuple> tuples = mapNode.getValue();
            if (tuples.isEmpty() && !prefix.isEmpty()) {
                entries.put(prefix, "");
                lines.put(prefix, nodeLine(node));
                return;
            }
            for (NodeTuple tuple : tuples) {
                String key = scalarText(tuple.getKeyNode());
                String next = prefix.isEmpty() ? key : prefix + "." + key;
                Node valNode = tuple.getValueNode();
                if (valNode instanceof ScalarNode sn) {
                    String val = "tag:yaml.org,2002:null".equals(sn.getTag().getValue()) ? "" : sn.getValue();
                    entries.put(next, val);
                    lines.put(next, nodeLine(tuple.getKeyNode()));
                } else {
                    flattenYamlNode(next, valNode, entries, lines);
                }
            }
        } else if (node instanceof SequenceNode seqNode) {
            List<Node> items = seqNode.getValue();
            for (int i = 0; i < items.size(); i++) {
                flattenYamlNode(prefix + "[" + i + "]", items.get(i), entries, lines);
            }
        } else if (node instanceof ScalarNode sn && !prefix.isEmpty()) {
            String val = "tag:yaml.org,2002:null".equals(sn.getTag().getValue()) ? "" : sn.getValue();
            entries.put(prefix, val);
            lines.put(prefix, nodeLine(sn));
        }
    }

    private static String scalarText(Node node) {
        if (node instanceof ScalarNode sn) {
            return sn.getValue();
        }
        return String.valueOf(node);
    }

    private static int nodeLine(Node node) {
        if (node != null && node.getStartMark() != null) {
            return node.getStartMark().getLine() + 1;
        }
        return 1;
    }

    public static Map<String, String> parseProperties(String text) {
        return parsePropertiesWithLines(text).entries();
    }

    static ParsedDoc parsePropertiesWithLines(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, Integer> lines = new LinkedHashMap<>();
        StringBuilder logical = new StringBuilder();
        int startLine = -1;
        String[] rawLines = text.split("\\R", -1);

        for (int idx = 0; idx < rawLines.length; idx++) {
            int lineNo = idx + 1;
            String raw = rawLines[idx];
            String trimmedLead = raw.stripLeading();

            if (logical.isEmpty()) {
                if (trimmedLead.isEmpty() || trimmedLead.startsWith("#") || trimmedLead.startsWith("!")) {
                    continue;
                }
                startLine = lineNo;
            }
            if (endsWithOddBackslash(trimmedLead)) {
                logical.append(trimmedLead, 0, trimmedLead.length() - 1);
                continue;
            }
            logical.append(trimmedLead);
            flushPropertyLine(logical.toString(), startLine > 0 ? startLine : lineNo, out, lines);
            logical.setLength(0);
            startLine = -1;
        }
        if (!logical.isEmpty()) {
            flushPropertyLine(logical.toString(), startLine > 0 ? startLine : 1, out, lines);
        }
        return new ParsedDoc(null, out, lines);
    }

    private static void flushPropertyLine(String full, int lineNo,
                                          Map<String, String> out, Map<String, Integer> lines) {
        int sep = findSeparator(full);
        String key;
        String value;
        if (sep < 0) {
            key = full.strip();
            value = "";
        } else {
            key = full.substring(0, sep).strip();
            int start = sep;
            char c = full.charAt(sep);
            if (c == '=' || c == ':') {
                start = sep + 1;
            } else {
                int j = sep;
                while (j < full.length() && Character.isWhitespace(full.charAt(j))) {
                    j++;
                }
                if (j < full.length() && (full.charAt(j) == '=' || full.charAt(j) == ':')) {
                    j++;
                }
                start = j;
            }
            value = full.substring(start).strip();
        }
        if (!key.isEmpty()) {
            String unescapedKey = unescape(key);
            out.put(unescapedKey, unescape(value));
            lines.put(unescapedKey, lineNo);
        }
    }

    private static boolean endsWithOddBackslash(String s) {
        int count = 0;
        for (int i = s.length() - 1; i >= 0 && s.charAt(i) == '\\'; i--) {
            count++;
        }
        return count % 2 == 1;
    }

    private static int findSeparator(String line) {
        boolean escaped = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '=' || c == ':' || c == ' ' || c == '\t') {
                return i;
            }
        }
        return -1;
    }

    private static String unescape(String s) {
        if (s.indexOf('\\') < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                sb.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 'n' -> sb.append('\n');
                case 't' -> sb.append('\t');
                case 'r' -> sb.append('\r');
                case '\\' -> sb.append('\\');
                case 'u' -> {
                    if (i + 4 < s.length()) {
                        try {
                            sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                            i += 4;
                        } catch (NumberFormatException ex) {
                            sb.append('\\').append(n);
                        }
                    } else {
                        sb.append('\\').append(n);
                    }
                }
                default -> sb.append(n);
            }
        }
        return sb.toString();
    }

    public static Map<String, String> parseEnv(String text) {
        return parseEnvWithLines(text).entries();
    }

    static ParsedDoc parseEnvWithLines(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, Integer> lines = new LinkedHashMap<>();
        String[] rawLines = text.split("\\R", -1);
        for (int idx = 0; idx < rawLines.length; idx++) {
            String line = rawLines[idx].strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("export ")) {
                line = line.substring("export ".length()).strip();
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = line.substring(0, eq).strip();
            String value = line.substring(eq + 1).strip();
            if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                    || (value.startsWith("'") && value.endsWith("'")))) {
                value = value.substring(1, value.length() - 1);
            }
            if (!key.isEmpty()) {
                out.put(key, value);
                lines.put(key, idx + 1);
            }
        }
        return new ParsedDoc(null, out, lines);
    }

    private static List<String> splitCommaList(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : value.split(",")) {
            String t = part.trim();
            if (!t.isEmpty() && !out.contains(t)) {
                out.add(t);
            }
        }
        return out;
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return null;
    }

    private static String normalizePath(Path p) {
        return p.toAbsolutePath().normalize().toString();
    }
}
