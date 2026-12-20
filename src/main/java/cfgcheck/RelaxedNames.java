package cfgcheck;

import java.util.regex.Pattern;

/**
 * Spring Boot 松散绑定（Relaxed Binding）规范化与跨源等价判定引擎。
 *
 * <p>支持以下绑定等价形式：
 * <ul>
 *   <li>标准 kebab-case：{@code my-app.foo-bar}</li>
 *   <li>驼峰与缩写：{@code myApp.fooBar}、{@code myApp.httpURL} -> {@code my-app.http-url}</li>
 *   <li>下划线分隔：{@code my_app.foo_bar}、{@code MY_APP.FOO_BAR}</li>
 *   <li>环境变量 UPPER_SNAKE_CASE（无点号）：{@code MY_APP_FOO_BAR} ≡ {@code my-app.foo-bar}</li>
 *   <li>列表索引归一化：{@code app.servers[0].hostName} -> {@code app.servers[0].host-name}
 *       及通配形式 {@code app.servers[*].host-name}</li>
 * </ul>
 */
public final class RelaxedNames {

    private static final Pattern NUMERIC_INDEX = Pattern.compile("\\[\\d+]");
    private static final Pattern TRAILING_INDICES = Pattern.compile("(\\[(?:\\d+|\\*)])+$");

    private RelaxedNames() {
    }

    /**
     * 将点分配置键规范化为标准小写 kebab-case（保留点号层级与数组下标后缀）。
     */
    public static String canonical(String key) {
        if (key == null || key.isEmpty()) {
            return "";
        }
        String[] parts = key.split("\\.", -1);
        StringBuilder sb = new StringBuilder(key.length() + 4);
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(canonicalSegment(parts[i]));
        }
        return sb.toString();
    }

    /**
     * 规范化单个路径段（自动剥离并保留段末形如 {@code [0]} 或 {@code [*]} 的索引后缀）。
     */
    public static String canonicalSegment(String segment) {
        if (segment == null || segment.isEmpty()) {
            return "";
        }
        int bracket = segment.indexOf('[');
        String base = bracket >= 0 ? segment.substring(0, bracket) : segment;
        String suffix = bracket >= 0 ? segment.substring(bracket) : "";
        return normalizeWord(base) + suffix;
    }

    private static String normalizeWord(String s) {
        if (s.isEmpty()) {
            return "";
        }
        boolean hasLower = false;
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLowerCase(s.charAt(i))) {
                hasLower = true;
                break;
            }
        }
        if (!hasLower) {
            return collapseHyphens(s.toLowerCase().replace('_', '-'));
        }
        StringBuilder sb = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '_' || c == '-') {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '-') {
                    sb.append('-');
                }
            } else if (Character.isUpperCase(c)) {
                char prev = i > 0 ? s.charAt(i - 1) : 0;
                char next = i + 1 < s.length() ? s.charAt(i + 1) : 0;
                boolean prevLowerOrDigit = Character.isLowerCase(prev) || Character.isDigit(prev);
                boolean prevUpper = Character.isUpperCase(prev);
                boolean nextLower = Character.isLowerCase(next);
                if ((prevLowerOrDigit || (prevUpper && nextLower))
                        && sb.length() > 0 && sb.charAt(sb.length() - 1) != '-') {
                    sb.append('-');
                }
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    private static String collapseHyphens(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '-' && sb.length() > 0 && sb.charAt(sb.length() - 1) == '-') {
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /** Java 字段名转 kebab-case 配置段名。 */
    public static String toKebab(String fieldName) {
        return canonicalSegment(fieldName);
    }

    /** 将规范化键中的具体数字下标 {@code [0]} 擦除为通配下标 {@code [*]}。 */
    public static String eraseIndices(String canonKey) {
        if (canonKey == null || canonKey.indexOf('[') < 0) {
            return canonKey == null ? "" : canonKey;
        }
        return NUMERIC_INDEX.matcher(canonKey).replaceAll("[*]");
    }

    /** 剥离末尾下标（用于标量列表如 {@code app.whitelist[0]} 匹配 {@code app.whitelist}）。 */
    public static String stripTrailingIndices(String canonKey) {
        if (canonKey == null || canonKey.indexOf('[') < 0) {
            return canonKey == null ? "" : canonKey;
        }
        return TRAILING_INDICES.matcher(canonKey).replaceAll("");
    }

    /**
     * 判断是否为无点号的环境变量风格标识符（例如 {@code MY_APP_FOO_BAR} 或 {@code DB_URL}）。
     * Spring Boot 的 SystemEnvironmentPropertyMapper 会将此类键中的 {@code _} 同时匹配 {@code .} 与 {@code -}。
     */
    public static boolean isUpperSnakeEnvKey(String rawKey) {
        if (rawKey == null || rawKey.isEmpty() || rawKey.indexOf('.') >= 0) {
            return false;
        }
        boolean hasUpper = false;
        for (int i = 0; i < rawKey.length(); i++) {
            char c = rawKey.charAt(i);
            if (Character.isUpperCase(c)) {
                hasUpper = true;
            } else if (!Character.isDigit(c) && c != '_') {
                return false;
            }
        }
        return hasUpper;
    }

    /**
     * 将任意键折叠为环境变量等价类代表元（点号、下划线、连字符与下标统一折叠为单连字符小写形式）。
     * 例如 {@code my-app.foo-bar}、{@code myApp.fooBar}、{@code MY_APP_FOO_BAR} 均映射为 {@code my-app-foo-bar}。
     */
    public static String envFlatCanonical(String key) {
        if (key == null || key.isEmpty()) {
            return "";
        }
        String c = canonical(key)
                .replace("[", "-")
                .replace("]", "")
                .replace('.', '-');
        return collapseHyphens(c);
    }

    /**
     * 判定两个配置键在 Spring Boot Relaxed Binding 语义下是否等价。
     * <ul>
     *   <li>若两者均为常规属性键，比较点分规范化形式 {@link #canonical(String)}（并兼容列表下标）；</li>
     *   <li>若其中至少一方为环境变量风格 {@code UPPER_SNAKE_CASE}（无点号），按 {@link #envFlatCanonical(String)} 比对。</li>
     * </ul>
     */
    public static boolean equivalent(String keyA, String keyB) {
        if (keyA == null || keyB == null) {
            return false;
        }
        String ca = canonical(keyA);
        String cb = canonical(keyB);
        if (ca.equals(cb)) {
            return true;
        }
        if (eraseIndices(ca).equals(eraseIndices(cb))) {
            return true;
        }
        if (isUpperSnakeEnvKey(keyA) || isUpperSnakeEnvKey(keyB)) {
            return envFlatCanonical(keyA).equals(envFlatCanonical(keyB));
        }
        return false;
    }
}
