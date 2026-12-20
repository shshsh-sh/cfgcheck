package cfgcheck;

/**
 * Spring Boot 的 relaxed binding 规范化。
 *
 * <p>同一个键可以有多种写法：
 * <pre>
 *   my-app.foo-bar   ≡  myApp.fooBar   ≡  MY_APP_FOO_BAR   ≡  my_app.foo_bar
 * </pre>
 * 统一成 kebab-case 小写再比较，否则会满屏误报。
 */
public final class RelaxedNames {

    private RelaxedNames() {
    }

    /** 整条键的规范化：按 '.' 分段分别处理。 */
    public static String canonical(String key) {
        if (key == null) {
            return "";
        }
        String[] parts = key.split("\\.", -1);
        StringBuilder sb = new StringBuilder(key.length());
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(canonicalSegment(parts[i]));
        }
        return sb.toString();
    }

    /**
     * 单段名字（字段名 / env 片段）转 kebab-case 小写。
     *
     * <p>全大写（{@code MY_APP}）按 UPPER_SNAKE 处理；混合大小写（{@code myApp}）按 camelCase 拆。
     */
    public static String canonicalSegment(String s) {
        boolean hasLower = false;
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLowerCase(s.charAt(i))) {
                hasLower = true;
                break;
            }
        }
        if (!hasLower) {
            return s.toLowerCase().replace('_', '-');
        }
        StringBuilder sb = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '_') {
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

    /** 字段名 → 配置键片段（camelCase → kebab-case）。 */
    public static String toKebab(String fieldName) {
        return canonicalSegment(fieldName);
    }
}
