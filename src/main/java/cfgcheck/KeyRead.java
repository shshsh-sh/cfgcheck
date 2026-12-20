package cfgcheck;

/**
 * 代码侧单个配置键读取点的静态抽取模型。
 *
 * @param key          字面量键名（当 {@code pattern.isConst()} 为真），或动态表达式/模式文本
 * @param pattern      抽象字符串值（{@code CONST} / {@code PREFIX} / {@code SUFFIX} / {@code PATTERN} / {@code TOP}）
 * @param kind         读取来源类别
 * @param hasDefault   是否具备回退默认值或条件缺省语义
 * @param location     逻辑位置及跨方法调用链（如 {@code demo.App#main:15 -> demo.App#load:7}）
 * @param primaryClass 发起读取的首个应用类全限定名（用于定位物理源码文件）
 * @param lineNumber   发起读取处的字节码行号（无行号信息时为 1）
 */
public record KeyRead(
        String key,
        StrVal pattern,
        Kind kind,
        boolean hasDefault,
        String location,
        String primaryClass,
        int lineNumber) {

    public KeyRead(String key, StrVal pattern, Kind kind, boolean hasDefault, String location) {
        this(key, pattern, kind, hasDefault, location,
                parsePrimaryClass(location), parsePrimaryLine(location));
    }

    public enum Kind {
        /** {@code @Value("${...}")} */
        VALUE("Value 注解"),
        /** {@code @ConfigurationProperties(prefix=...)} 递归展开键 */
        CONFIG_PROPERTIES("ConfigurationProperties"),
        /** {@code @ConditionalOnProperty} 条件装配开关 */
        CONDITIONAL_ON_PROPERTY("ConditionalOnProperty"),
        /** {@code Environment.getProperty / getRequiredProperty / containsProperty} */
        ENVIRONMENT("Environment API"),
        /** {@code Binder.get(env).bind / bindOrCreate} */
        BINDER("Spring Binder API"),
        /** {@code System.getProperty(k)} */
        SYSTEM_PROPERTY("System.getProperty"),
        /** {@code System.getenv(k)} */
        SYSTEM_ENV("System.getenv"),
        /** {@code java.util.Properties.getProperty(k)} */
        PROPERTIES("Properties.getProperty"),
        /** {@code --api Class.method} 注册的自定义读取器 */
        CUSTOM("自定义读取器"),
        /** 嵌套动态占位符等无法精确折叠为字面量的读取 */
        UNKNOWN("动态占位符");

        private final String label;

        Kind(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public boolean isLiteral() {
        return pattern != null && pattern.isConst();
    }

    /**
     * 是否属于需要与 Spring 配置文件（{@code application*.yml/properties}）进行契约核对的读取点。
     * 系统属性、操作系统环境变量与独立 {@code java.util.Properties} 归为外部键源。
     */
    public boolean isSpringContract() {
        return switch (kind) {
            case VALUE, CONFIG_PROPERTIES, CONDITIONAL_ON_PROPERTY,
                 ENVIRONMENT, BINDER, CUSTOM, UNKNOWN -> true;
            case SYSTEM_PROPERTY, SYSTEM_ENV, PROPERTIES -> false;
        };
    }

    public String kindLabel() {
        return kind.label();
    }

    private static String parsePrimaryClass(String loc) {
        if (loc == null || loc.isEmpty()) {
            return "";
        }
        String firstHop = loc.split("->", 2)[0].trim();
        int hash = firstHop.indexOf('#');
        return hash > 0 ? firstHop.substring(0, hash).trim() : firstHop;
    }

    private static int parsePrimaryLine(String loc) {
        if (loc == null || loc.isEmpty()) {
            return 1;
        }
        String firstHop = loc.split("->", 2)[0].trim();
        int colon = firstHop.lastIndexOf(':');
        if (colon > 0 && colon + 1 < firstHop.length()) {
            try {
                int line = Integer.parseInt(firstHop.substring(colon + 1).trim());
                return Math.max(line, 1);
            } catch (NumberFormatException ignored) {
                return 1;
            }
        }
        return 1;
    }
}
