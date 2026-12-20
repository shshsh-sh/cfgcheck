package cfgcheck;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.yaml.snakeyaml.Yaml;

/**
 * 读取并合并配置文件。
 *
 * <p>支持 Spring Boot 的 {@code application*.properties / .yml / .yaml}，
 * 以及 {@code .env}（单独作为外部键源）。
 * profile 合并规则：{@code application-{p}.*} 覆盖 {@code application.*} 中同名的键。
 */
public final class ConfigLoader {

    private static final Pattern APP_FILE = Pattern.compile(
            "^(?:application|bootstrap)(?:-([A-Za-z0-9_.-]+))?\\.(properties|ya?ml)$");

    /**
     * @param byProfile profile → 有效键（base ∪ 该 profile），值为字符串形式
     * @param rawFiles  文件路径 → 展开后的键值
     * @param envKeys   .env 文件里的键（外部键源，不参与 Spring 键空间比对）
     * @param profiles  生效的 profile 列表
     * @param files     读到的文件名
     * @param problems  解析失败的文件及原因
     */
    public record Loaded(
            Map<String, Map<String, String>> byProfile,
            Map<String, Map<String, String>> rawFiles,
            Set<String> envKeys,
            List<String> profiles,
            List<String> files,
            Map<String, String> problems) {

        /** 所有 profile 里的键并集（原始键）。 */
        public Set<String> allKeys() {
            Set<String> keys = new LinkedHashSet<>();
            byProfile.values().forEach(m -> keys.addAll(m.keySet()));
            return keys;
        }
    }

    private ConfigLoader() {
    }

    public static Loaded load(List<Path> dirs, List<Path> explicitFiles, List<String> cliProfiles) {
        Map<String, Path> files = new LinkedHashMap<>();
        for (Path dir : dirs) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> stream = Files.walk(dir, 8)) {
                stream.filter(Files::isRegularFile)
                        .filter(p -> {
                            String name = p.getFileName().toString();
                            return APP_FILE.matcher(name).matches()
                                    || name.equals(".env") || name.equals("application.env");
                        })
                        .sorted()
                        .forEach(p -> files.put(p.toAbsolutePath().normalize().toString(), p));
            } catch (IOException e) {
                // 目录不可读就忽略
            }
        }
        for (Path p : explicitFiles) {
            if (Files.isRegularFile(p)) {
                files.put(p.toAbsolutePath().normalize().toString(), p);
            }
        }

        Map<String, Map<String, String>> rawFiles = new LinkedHashMap<>();
        Map<String, String> problems = new LinkedHashMap<>();
        Map<String, Map<String, String>> baseEntries = new LinkedHashMap<>();
        Map<String, Map<String, String>> profileEntries = new LinkedHashMap<>();
        Set<String> envKeys = new LinkedHashSet<>();

        for (Map.Entry<String, Path> e : files.entrySet()) {
            String path = e.getKey();
            Path file = e.getValue();
            String name = file.getFileName().toString();
            try {
                if (name.equals(".env") || name.equals("application.env")) {
                    envKeys.addAll(parseEnv(Files.readString(file, StandardCharsets.UTF_8)).keySet());
                    continue;
                }
                Map<String, String> entries = parseFile(file, name);
                rawFiles.put(path, entries);
                Matcher m = APP_FILE.matcher(name);
                if (m.matches() && m.group(1) != null) {
                    profileEntries.computeIfAbsent(m.group(1), k -> new LinkedHashMap<>())
                            .putAll(entries);
                } else {
                    baseEntries.computeIfAbsent(path, k -> new LinkedHashMap<>()).putAll(entries);
                }
            } catch (IOException | RuntimeException ex) {
                problems.put(path, String.valueOf(ex.getMessage()));
            }
        }

        Map<String, String> base = new LinkedHashMap<>();
        baseEntries.values().forEach(base::putAll);

        // 生效的 profile
        List<String> profiles = new ArrayList<>();
        if (cliProfiles != null && !cliProfiles.isEmpty()) {
            profiles.addAll(cliProfiles);
        } else {
            String active = base.get("spring.profiles.active");
            if (active != null && !active.isBlank()) {
                for (String p : active.split(",")) {
                    if (!p.isBlank()) {
                        profiles.add(p.trim());
                    }
                }
            }
        }
        if (profiles.isEmpty()) {
            profiles.add("default");
        }
        String include = base.get("spring.profiles.include");
        if (include != null && !include.isBlank()) {
            for (String p : include.split(",")) {
                if (!p.isBlank() && !profiles.contains(p.trim())) {
                    profiles.add(p.trim());
                }
            }
        }

        Map<String, Map<String, String>> byProfile = new LinkedHashMap<>();
        for (String profile : profiles) {
            Map<String, String> merged = new LinkedHashMap<>(base);
            // include 的 profile 先并进来，再并自己
            String inc = base.get("spring.profiles.include");
            if (inc != null) {
                for (String p : inc.split(",")) {
                    Map<String, String> incEntries = profileEntries.get(p.trim());
                    if (incEntries != null) {
                        merged.putAll(incEntries);
                    }
                }
            }
            Map<String, String> own = profileEntries.get(profile);
            if (own != null) {
                merged.putAll(own);
            }
            byProfile.put(profile, merged);
        }
        // 文件里出现但没被激活的 profile 也保留，便于对比
        for (Map.Entry<String, Map<String, String>> e : profileEntries.entrySet()) {
            byProfile.computeIfAbsent(e.getKey(), p -> {
                Map<String, String> merged = new LinkedHashMap<>(base);
                merged.putAll(e.getValue());
                return merged;
            });
        }

        return new Loaded(byProfile, rawFiles, envKeys, profiles,
                new ArrayList<>(files.keySet()), problems);
    }

    // ------------------------------------------------------------------

    private static Map<String, String> parseFile(Path file, String name) throws IOException {
        if (name.endsWith(".properties")) {
            return parseProperties(Files.readString(file, StandardCharsets.UTF_8));
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Object loaded = new Yaml().load(reader);
            Map<String, String> out = new LinkedHashMap<>();
            flatten("", loaded, out);
            return out;
        }
    }

    private static void flatten(String prefix, Object node, Map<String, String> out) {
        if (node instanceof Map<?, ?> map) {
            if (map.isEmpty() && !prefix.isEmpty()) {
                out.put(prefix, "");
            }
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                String next = prefix.isEmpty() ? key : prefix + "." + key;
                flatten(next, e.getValue(), out);
            }
        } else if (node instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                flatten(prefix + "[" + i + "]", list.get(i), out);
            }
        } else if (!prefix.isEmpty()) {
            out.put(prefix, node == null ? "" : String.valueOf(node));
        }
    }

    static Map<String, String> parseProperties(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        StringBuilder logical = new StringBuilder();
        for (String raw : text.split("\\R")) {
            String line = raw.stripLeading();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) {
                continue;
            }
            if (endsWithOddBackslash(line)) {
                logical.append(line, 0, line.length() - 1);
                continue;
            }
            logical.append(line);
            String full = logical.toString();
            logical.setLength(0);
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
                    // 空白分隔：跳过空白，再看有没有 = 或 :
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
            if (key.isEmpty()) {
                continue;
            }
            out.put(unescape(key), unescape(value));
        }
        return out;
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

    static Map<String, String> parseEnv(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String raw : text.split("\\R")) {
            String line = raw.strip();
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
            if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                    || value.startsWith("'") && value.endsWith("'"))) {
                value = value.substring(1, value.length() - 1);
            }
            out.put(key, value);
        }
        return out;
    }
}
