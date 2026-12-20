package cfgcheck;

import java.util.Objects;

/**
 * 单通配字符串抽象域（Single-Wildcard String Lattice）：
 *
 * <pre>
 *          ⊤  (Σ*)
 *       /   |   \
 *   p·Σ*  p·Σ*·s  Σ*·s   (PREFIX / PATTERN / SUFFIX)
 *       \   |   /
 *        CONST(c)
 *           |
 *           ⊥  (∅)
 * </pre>
 *
 * <p>核心数学性质：
 * <ol>
 *   <li><b>规范唯一性</b>：{@code prefix("") == suffix("") == pattern("", "") == TOP}，
 *       {@code pattern(p, "") == prefix(p)}，{@code pattern("", s) == suffix(s)}；</li>
 *   <li><b>Galois 最优拼接</b>：{@code concat(a, b) == α(γ(a) · γ(b))}，特别地
 *       {@code PREFIX("db.") + CONST(".url") == PATTERN("db.", ".url")}，
 *       {@code TOP + CONST(".url") == SUFFIX(".url")}；</li>
 *   <li><b>精确 LCP/LCS 汇合与有限升链终止</b>：{@code join} 通过最长公共前缀与非重叠最长公共后缀计算最小上界，
 *       严格递增链长度受限于 {@code |p| + |s| + 3}，确保循环不动点迭代必在有限步收敛。</li>
 * </ol>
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
        if (value == null) {
            return TOP;
        }
        return new StrVal(Kind.CONST, value, "");
    }

    /** 构造规范化单通配抽象值 {@code p · Σ* · s}。 */
    public static StrVal wildcard(String prefix, String suffix) {
        String p = prefix == null ? "" : prefix;
        String s = suffix == null ? "" : suffix;
        if (p.isEmpty() && s.isEmpty()) {
            return TOP;
        }
        if (s.isEmpty()) {
            return new StrVal(Kind.PREFIX, p, "");
        }
        if (p.isEmpty()) {
            return new StrVal(Kind.SUFFIX, "", s);
        }
        return new StrVal(Kind.PATTERN, p, s);
    }

    public static StrVal prefix(String prefix) {
        return wildcard(prefix, "");
    }

    public static StrVal suffix(String suffix) {
        return wildcard("", suffix);
    }

    public static StrVal pattern(String prefix, String suffix) {
        return wildcard(prefix, suffix);
    }

    public Kind kind() {
        return kind;
    }

    public String prefixPart() {
        return switch (kind) {
            case CONST, PREFIX, PATTERN -> a;
            default -> "";
        };
    }

    public String suffixPart() {
        return switch (kind) {
            case SUFFIX, PATTERN -> b;
            default -> "";
        };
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

    /** 仅当 {@code kind == CONST} 时返回精确字符串，否则返回 {@code null}。 */
    public String value() {
        return kind == Kind.CONST ? a : null;
    }

    /** 具体化包含测试：{@code key ∈ γ(this)}。 */
    public boolean matches(String key) {
        if (key == null) {
            return false;
        }
        return switch (kind) {
            case BOTTOM -> false;
            case TOP -> true;
            case CONST -> a.equals(key);
            case PREFIX -> key.startsWith(a);
            case SUFFIX -> key.endsWith(b);
            case PATTERN -> key.length() >= a.length() + b.length()
                    && key.startsWith(a)
                    && key.endsWith(b);
        };
    }

    /**
     * 将当前抽象值按 Spring Relaxed Binding 规范化（例如 {@code PREFIX("myApp.") -> PREFIX("my-app.")}）。
     */
    public StrVal canonicalize() {
        return switch (kind) {
            case BOTTOM, TOP -> this;
            case CONST -> of(RelaxedNames.canonical(a));
            case PREFIX -> prefix(RelaxedNames.canonical(a));
            case SUFFIX -> suffix(RelaxedNames.canonical(b));
            case PATTERN -> pattern(RelaxedNames.canonical(a), RelaxedNames.canonical(b));
        };
    }

    /**
     * 偏序关系测试：{@code this ⊑ other}（即 {@code γ(this) ⊆ γ(other)}）。
     */
    public boolean lessOrEqual(StrVal other) {
        if (other == null || this.kind == Kind.BOTTOM || other.kind == Kind.TOP) {
            return other != null;
        }
        if (this.equals(other)) {
            return true;
        }
        if (other.kind == Kind.BOTTOM || this.kind == Kind.TOP) {
            return false;
        }
        if (this.kind == Kind.CONST) {
            return other.matches(this.a);
        }
        if (other.kind == Kind.CONST) {
            return false;
        }
        // 两者均为通配形式 W(p1, s1) 与 W(p2, s2)
        return this.prefixPart().startsWith(other.prefixPart())
                && this.suffixPart().endsWith(other.suffixPart());
    }

    /**
     * 最小上界（LCP + 非重叠 LCS）：{@code this ⊔ other}。
     */
    public StrVal join(StrVal other) {
        if (other == null) {
            return TOP;
        }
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
        if (this.kind == Kind.CONST && other.kind == Kind.CONST) {
            String p = lcp(this.a, other.a);
            String s = lcs(this.a.substring(p.length()), other.a.substring(p.length()));
            return wildcard(p, s);
        }
        if (this.kind == Kind.CONST) {
            return joinConstWithWildcard(this.a, other.prefixPart(), other.suffixPart());
        }
        if (other.kind == Kind.CONST) {
            return joinConstWithWildcard(other.a, this.prefixPart(), this.suffixPart());
        }
        String p = lcp(this.prefixPart(), other.prefixPart());
        String s = lcs(this.suffixPart(), other.suffixPart());
        return wildcard(p, s);
    }

    private static StrVal joinConstWithWildcard(String c, String wp, String ws) {
        String p = lcp(c, wp);
        String rem = c.substring(p.length());
        String s = lcs(rem, ws);
        return wildcard(p, s);
    }

    /**
     * Galois 最优抽象字符串拼接：{@code concat(left, right) = α(γ(left) · γ(right))}。
     */
    public static StrVal concat(StrVal left, StrVal right) {
        if (left == null || right == null) {
            return TOP;
        }
        if (left.kind == Kind.BOTTOM || right.kind == Kind.BOTTOM) {
            return BOTTOM;
        }
        if (left.kind == Kind.CONST && right.kind == Kind.CONST) {
            return of(left.a + right.a);
        }
        if (left.kind == Kind.CONST) {
            // {c} · {p2 · w · s2} = {(c + p2) · w · s2}
            return wildcard(left.a + right.prefixPart(), right.suffixPart());
        }
        if (right.kind == Kind.CONST) {
            // {p1 · w · s1} · {c} = {p1 · w · (s1 + c)}
            return wildcard(left.prefixPart(), left.suffixPart() + right.a);
        }
        // {p1 · w1 · s1} · {p2 · w2 · s2} ⊆ {p1 · u · s2}
        return wildcard(left.prefixPart(), right.suffixPart());
    }

    static String lcp(String x, String y) {
        int n = Math.min(x.length(), y.length());
        int i = 0;
        while (i < n && x.charAt(i) == y.charAt(i)) {
            i++;
        }
        return x.substring(0, i);
    }

    static String lcs(String x, String y) {
        int nx = x.length();
        int ny = y.length();
        int n = Math.min(nx, ny);
        int i = 0;
        while (i < n && x.charAt(nx - 1 - i) == y.charAt(ny - 1 - i)) {
            i++;
        }
        return x.substring(nx - i);
    }

    /** 面向人类阅读的模式文本表示。 */
    public String text() {
        return switch (kind) {
            case BOTTOM -> "<⊥>";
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
