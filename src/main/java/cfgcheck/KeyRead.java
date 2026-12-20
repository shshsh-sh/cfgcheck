package cfgcheck;

/**
 * 一个"代码读取配置键"的位置。
 *
 * @param key        字面量键；若为模式则是模式的文本形式
 * @param pattern    抽象值（CONST / PREFIX / PATTERN / TOP ...）
 * @param kind       来源
 * @param hasDefault 是否带默认值（{@code ${k:1}}、{@code getProperty(k, def)}）
 * @param location   类#成员:行号
 */
public record KeyRead(
        String key,
        StrVal pattern,
        Kind kind,
        boolean hasDefault,
        String location) {

    public enum Kind {
        /** {@code @Value("${...}")} */
        VALUE("Value 注解"),
        /** {@code @ConfigurationProperties(prefix=...)} 展开出的键 */
        CONFIG_PROPERTIES("ConfigurationProperties"),
        /** {@code Environment.getProperty(k)} */
        ENVIRONMENT("Environment.getProperty"),
        /** {@code System.getProperty(k)} */
        SYSTEM_PROPERTY("System.getProperty"),
        /** {@code System.getenv(k)} */
        SYSTEM_ENV("System.getenv"),
        /** {@code java.util.Properties.getProperty(k)} */
        PROPERTIES("Properties.getProperty"),
        /** 自定义配置读取器（--api 指定） */
        CUSTOM("自定义读取器"),
        /** 嵌套占位符等无法静态判定 */
        UNKNOWN("无法判定");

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
     * 是否是"Spring 配置文件的契约"（要拿去和 application*.yml/properties 比对）。
     * 系统属性、环境变量、Properties 属于外部键源，只列出来不参与比对。
     */
    public boolean isSpringContract() {
        return kind == Kind.VALUE || kind == Kind.CONFIG_PROPERTIES
                || kind == Kind.ENVIRONMENT || kind == Kind.CUSTOM || kind == Kind.UNKNOWN;
    }

    public String kindLabel() {
        return kind.label();
    }
}
