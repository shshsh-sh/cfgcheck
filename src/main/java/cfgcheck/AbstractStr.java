package cfgcheck;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 提升字符串抽象值（K-有界字面量集合 + 单通配退化 + 形式参数符号模板）：
 *
 * <ul>
 *   <li>{@link Kind#BOTTOM}：不可达 / 未定义（⊥）；</li>
 *   <li>{@link Kind#CONST_SET}：至多 {@link #MAX_SET_SIZE} 个具体字符串候选（例如 {@code if/else} 分支常量），
 *       超出容量时自动通过 {@link StrVal#join(StrVal)} 加宽折叠为单通配模式；</li>
 *   <li>{@link Kind#WILDCARD}：单通配抽象值 {@link StrVal}（{@code PREFIX} / {@code SUFFIX} / {@code PATTERN} / {@code TOP}）；</li>
 *   <li>{@link Kind#PARAM}：形式参数符号模板 {@code prefix + $paramIndex + suffix}，用于合成过程间多态方法摘要。</li>
 * </ul>
 */
public final class AbstractStr {

    public static final int MAX_SET_SIZE = 4;

    public enum Kind {
        BOTTOM, CONST_SET, WILDCARD, PARAM
    }

    private static final AbstractStr BOTTOM = new AbstractStr(Kind.BOTTOM, Set.of(), StrVal.bottom(), -1, "", "");
    private static final AbstractStr TOP = new AbstractStr(Kind.WILDCARD, Set.of(), StrVal.top(), -1, "", "");

    private final Kind kind;
    private final Set<String> consts;
    private final StrVal wildcard;
    private final int paramIndex;
    private final String paramPrefix;
    private final String paramSuffix;

    private AbstractStr(Kind kind, Set<String> consts, StrVal wildcard,
                        int paramIndex, String paramPrefix, String paramSuffix) {
        this.kind = kind;
        this.consts = consts;
        this.wildcard = wildcard;
        this.paramIndex = paramIndex;
        this.paramPrefix = paramPrefix;
        this.paramSuffix = paramSuffix;
    }

    public static AbstractStr bottom() {
        return BOTTOM;
    }

    public static AbstractStr top() {
        return TOP;
    }

    public static AbstractStr of(String literal) {
        if (literal == null) {
            return TOP;
        }
        return new AbstractStr(Kind.CONST_SET, Set.of(literal), StrVal.of(literal), -1, "", "");
    }

    public static AbstractStr ofSet(Set<String> literals) {
        if (literals == null || literals.isEmpty()) {
            return BOTTOM;
        }
        if (literals.size() <= MAX_SET_SIZE) {
            Set<String> copy = Collections.unmodifiableSet(new LinkedHashSet<>(literals));
            StrVal joined = StrVal.bottom();
            for (String s : copy) {
                joined = joined.join(StrVal.of(s));
            }
            return new AbstractStr(Kind.CONST_SET, copy, joined, -1, "", "");
        }
        StrVal collapsed = StrVal.bottom();
        for (String s : literals) {
            collapsed = collapsed.join(StrVal.of(s));
        }
        return fromStrVal(collapsed);
    }

    public static AbstractStr fromStrVal(StrVal val) {
        if (val == null || val.isTop()) {
            return TOP;
        }
        if (val.isBottom()) {
            return BOTTOM;
        }
        if (val.isConst()) {
            return of(val.value());
        }
        return new AbstractStr(Kind.WILDCARD, Set.of(), val, -1, "", "");
    }

    public static AbstractStr param(int index) {
        return paramTemplate(index, "", "");
    }

    public static AbstractStr paramTemplate(int index, String prefix, String suffix) {
        if (index < 0) {
            return fromStrVal(StrVal.wildcard(prefix, suffix));
        }
        return new AbstractStr(Kind.PARAM, Set.of(),
                StrVal.wildcard(prefix, suffix),
                index,
                prefix == null ? "" : prefix,
                suffix == null ? "" : suffix);
    }

    public Kind kind() {
        return kind;
    }

    public boolean isBottom() {
        return kind == Kind.BOTTOM;
    }

    public boolean isTop() {
        return kind == Kind.WILDCARD && wildcard.isTop();
    }

    public boolean isConstSet() {
        return kind == Kind.CONST_SET;
    }

    public boolean isParam() {
        return kind == Kind.PARAM;
    }

    public Set<String> consts() {
        return consts;
    }

    public int paramIndex() {
        return paramIndex;
    }

    public String paramPrefix() {
        return paramPrefix;
    }

    public String paramSuffix() {
        return paramSuffix;
    }

    /**
     * 将当前提升抽象值投影为基础 {@link StrVal}（若为符号参数模板，则将未知参数安全过近似为 Σ*）。
     */
    public StrVal toStrVal() {
        return switch (kind) {
            case BOTTOM -> StrVal.bottom();
            case CONST_SET -> consts.size() == 1 ? StrVal.of(consts.iterator().next()) : wildcard;
            case WILDCARD, PARAM -> wildcard;
        };
    }

    /**
     * 展开为一组具体或模式 {@link StrVal}（对有界常量集逐个输出字面量，保留分支精确性）。
     */
    public List<StrVal> expandStrVals() {
        return switch (kind) {
            case BOTTOM -> List.of();
            case CONST_SET -> consts.stream().map(StrVal::of).toList();
            case WILDCARD, PARAM -> List.of(wildcard);
        };
    }

    /**
     * 在调用点将形式参数模板 {@code prefix + $i + suffix} 代入实参抽象值 {@code actualArg}。
     */
    public AbstractStr instantiate(List<AbstractStr> actualArgs) {
        if (kind != Kind.PARAM) {
            return this;
        }
        AbstractStr arg = (actualArgs != null && paramIndex < actualArgs.size())
                ? actualArgs.get(paramIndex)
                : TOP;
        return concat(concat(of(paramPrefix), arg), of(paramSuffix));
    }

    /** 抽象域汇合（Join / Widening）。 */
    public AbstractStr join(AbstractStr other) {
        if (other == null) {
            return TOP;
        }
        if (this.kind == Kind.BOTTOM) {
            return other;
        }
        if (other.kind == Kind.BOTTOM) {
            return this;
        }
        if (this.equals(other)) {
            return this;
        }
        if (this.kind == Kind.CONST_SET && other.kind == Kind.CONST_SET) {
            Set<String> union = new LinkedHashSet<>(this.consts);
            union.addAll(other.consts);
            return ofSet(union);
        }
        return fromStrVal(this.toStrVal().join(other.toStrVal()));
    }

    /** 抽象拼接（保持有界集合笛卡尔积、符号参数模板复合与单通配最优折叠）。 */
    public static AbstractStr concat(AbstractStr left, AbstractStr right) {
        if (left == null || right == null) {
            return TOP;
        }
        if (left.isBottom() || right.isBottom()) {
            return BOTTOM;
        }
        // 1) 两侧都是有界常量集合：计算笛卡尔积，超界自动加宽
        if (left.kind == Kind.CONST_SET && right.kind == Kind.CONST_SET) {
            if (left.consts.size() * right.consts.size() <= MAX_SET_SIZE) {
                Set<String> prod = new LinkedHashSet<>();
                for (String a : left.consts) {
                    for (String b : right.consts) {
                        prod.add(a + b);
                    }
                }
                return ofSet(prod);
            }
            return fromStrVal(StrVal.concat(left.toStrVal(), right.toStrVal()));
        }
        // 2) 单字面量与参数模板拼接：保持符号参数模板精确复合
        if (left.kind == Kind.CONST_SET && left.consts.size() == 1 && right.kind == Kind.PARAM) {
            String c = left.consts.iterator().next();
            return paramTemplate(right.paramIndex, c + right.paramPrefix, right.paramSuffix);
        }
        if (left.kind == Kind.PARAM && right.kind == Kind.CONST_SET && right.consts.size() == 1) {
            String c = right.consts.iterator().next();
            return paramTemplate(left.paramIndex, left.paramPrefix, left.paramSuffix + c);
        }
        // 3) 其余情形投影到单通配格做 Galois 最优拼接
        return fromStrVal(StrVal.concat(left.toStrVal(), right.toStrVal()));
    }

    @Override
    public String toString() {
        return switch (kind) {
            case BOTTOM -> "<⊥>";
            case CONST_SET -> consts.size() == 1 ? consts.iterator().next() : consts.toString();
            case WILDCARD -> wildcard.text();
            case PARAM -> paramPrefix + "$" + paramIndex + paramSuffix;
        };
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof AbstractStr other)) {
            return false;
        }
        return kind == other.kind
                && paramIndex == other.paramIndex
                && consts.equals(other.consts)
                && wildcard.equals(other.wildcard)
                && paramPrefix.equals(other.paramPrefix)
                && paramSuffix.equals(other.paramSuffix);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, consts, wildcard, paramIndex, paramPrefix, paramSuffix);
    }
}
