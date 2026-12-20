package cfgcheck;

import java.util.Objects;

/**
 * 字符串抽象域（抽象解释里的格）：
 *
 * <pre>
 *   ⊥        <  字面量 s   <  前缀 p·Σ*   <   ⊤
 *                                 单通配模式 p·Σ*·s
 * </pre>
 *
 * 具体化：{@code γ(CONST(s)) = {s}}，{@code γ(PREFIX(p)) = {p·w}}，
 * {@code γ(PATTERN(p, s)) = {p·w·s}}，{@code γ(TOP) = Σ*}。
 *
 * <p>只支持一个通配段（而不是任意多个），因此格的高度有限，数据流一定收敛。
 * 这是本分析"终止性"的来源：拼接两个带通配的值会直接升到 TOP。
 */
public final class StrVal {

    public enum Kind {
        BOTTOM, CONST, PREFIX, SUFFIX, PATTERN, TOP
    }

    private static final StrVal BOTTOM = new StrVal(Kind.BOTTOM, "", "");
    private static final StrVal TOP = new StrVal(Kind.TOP, "", "");

    private final Kind kind;
    private final String a;
    private final String b;

    private StrVal(Kind kind, String a, String b) {
        this.kind = kind;
        this.a = a;
        this.b = b;
    }

    public static StrVal bottom() {
        return BOTTOM;
    }

    public static StrVal top() {
        return TOP;
    }

    public static StrVal of(String value) {
        return new StrVal(Kind.CONST, value, "");
    }

    /** 以 prefix 开头、后面任意。 */
    public static StrVal prefix(String prefix) {
        return new StrVal(Kind.PREFIX, prefix, "");
    }

    /** 以 suffix 结尾、前面任意。 */
    public static StrVal suffix(String suffix) {
        return new StrVal(Kind.SUFFIX, "", suffix);
    }

    /** prefix·Σ*·suffix（一个通配段）。 */
    public static StrVal pattern(String prefix, String suffix) {
        return new StrVal(Kind.PATTERN, prefix, suffix);
    }

    public Kind kind() {
        return kind;
    }

    public boolean isBottom() {
        return kind == Kind.BOTTOM;
    }

    public boolean isTop() {
        return kind == Kind.TOP;
    }

    public boolean isConst() {
        return kind == Kind.CONST;
    }

    /** 仅当 kind == CONST 时返回字面量，否则返回 null。 */
    public String value() {
        return kind == Kind.CONST ? a : null;
    }

    /** 这个抽象值是否覆盖（包含）具体字符串 key。 */
    public boolean matches(String key) {
        return switch (kind) {
            case BOTTOM -> false;
            case TOP -> true;
            case CONST -> a.equals(key);
            case PREFIX -> key.startsWith(a);
            case SUFFIX -> key.endsWith(b);
            case PATTERN -> {
                boolean ok = key.startsWith(a) && key.endsWith(b);
                // 前后缀重叠时要求中间至少有一个字符（Σ* 可以匹配空串，所以允许相等长度）
                ok &= key.length() >= a.length() + b.length();
                yield ok;
            }
        };
    }

    /** 最小上界（join）。 */
    public StrVal join(StrVal other) {
        if (this.kind == Kind.BOTTOM) {
            return other;
        }
        if (other.kind == Kind.BOTTOM) {
            return this;
        }
        if (this.kind == Kind.TOP || other.kind == Kind.TOP) {
            return TOP;
        }
        if (this.equals(other)) {
            return this;
        }
        if (this.kind == Kind.CONST) {
            return other.matches(this.a) ? other : TOP;
        }
        if (other.kind == Kind.CONST) {
            return this.matches(other.a) ? this : TOP;
        }
        if (this.kind == Kind.PREFIX && other.kind == Kind.PREFIX) {
            if (this.a.startsWith(other.a)) {
                return other;
            }
            return other.a.startsWith(this.a) ? this : TOP;
        }
        if (this.kind == Kind.SUFFIX && other.kind == Kind.SUFFIX) {
            if (this.b.endsWith(other.b)) {
                return other;
            }
            return other.b.endsWith(this.b) ? this : TOP;
        }
        return TOP;
    }

    /** 字符串拼接：left + right。无法用一个通配段表示时退化为 TOP。 */
    public static StrVal concat(StrVal left, StrVal right) {
        if (left == null || right == null) {
            return TOP;
        }
        if (left.kind == Kind.BOTTOM || right.kind == Kind.BOTTOM) {
            return BOTTOM;
        }
        if (left.kind == Kind.TOP) {
            return TOP;
        }
        if (right.kind == Kind.TOP) {
            // 已知前缀 + 未知字符串：还能说"以这个前缀开头"
            return switch (left.kind) {
                case CONST -> prefix(left.a);
                case PREFIX -> prefix(left.a);
                default -> TOP;
            };
        }
        if (left.kind == Kind.CONST && right.kind == Kind.CONST) {
            return of(left.a + right.a);
        }
        if (left.kind == Kind.CONST && right.kind == Kind.PREFIX) {
            return prefix(left.a + right.a);
        }
        if (left.kind == Kind.PREFIX && right.kind == Kind.CONST) {
            return prefix(left.a + right.a);
        }
        if (left.kind == Kind.CONST && right.kind == Kind.SUFFIX) {
            return pattern(left.a, right.b);
        }
        if (left.kind == Kind.SUFFIX && right.kind == Kind.CONST) {
            return suffix(left.b + right.a);
        }
        if (left.kind == Kind.CONST && right.kind == Kind.PATTERN) {
            return pattern(left.a + right.a, right.b);
        }
        if (left.kind == Kind.PATTERN && right.kind == Kind.CONST) {
            return pattern(left.a, left.b + right.a);
        }
        if (left.kind == Kind.PREFIX && right.kind == Kind.PATTERN) {
            return pattern(left.a + right.a, right.b);
        }
        return TOP;
    }

    /** 人读的文本形式，用于报告。 */
    public String text() {
        return switch (kind) {
            case BOTTOM -> "<无>";
            case TOP -> "*";
            case CONST -> a;
            case PREFIX -> a + "*";
            case SUFFIX -> "*" + b;
            case PATTERN -> a + "*" + b;
        };
    }

    @Override
    public String toString() {
        return text();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof StrVal other)) {
            return false;
        }
        return kind == other.kind && a.equals(other.a) && b.equals(other.b);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, a, b);
    }
}
