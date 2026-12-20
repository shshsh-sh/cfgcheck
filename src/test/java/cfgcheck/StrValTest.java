package cfgcheck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class StrValTest {

    @Test
    void canonicalNormalizationUnifiesDegeneratePatterns() {
        assertEquals(StrVal.top(), StrVal.prefix(""));
        assertEquals(StrVal.top(), StrVal.suffix(""));
        assertEquals(StrVal.top(), StrVal.pattern("", ""));
        assertEquals(StrVal.prefix("db."), StrVal.pattern("db.", ""));
        assertEquals(StrVal.suffix(".url"), StrVal.pattern("", ".url"));
    }

    @Test
    void joinComputesExactLcpAndNonOverlappingLcs() {
        assertEquals(StrVal.of("a.b"), StrVal.of("a.b").join(StrVal.of("a.b")));
        // 两条具体分支共享前后缀时，精确提取单通配夹心模式而非盲目退化为 TOP
        assertEquals(StrVal.pattern("db.", ".url"),
                StrVal.of("db.primary.url").join(StrVal.of("db.replica.url")));
        assertEquals(StrVal.prefix("db."), StrVal.of("db.host").join(StrVal.of("db.user")));
        assertEquals(StrVal.pattern("db.", "t"), StrVal.of("db.host").join(StrVal.of("db.port")));
        assertEquals(StrVal.suffix(".timeout"),
                StrVal.of("pay.timeout").join(StrVal.of("order.timeout")));
        assertEquals(StrVal.suffix("a"), StrVal.of("alpha").join(StrVal.of("omega")));
        assertEquals(StrVal.top(), StrVal.of("foo").join(StrVal.of("bar")));
    }

    @Test
    void joinSatisfiesLatticeLawsAndMonotonicity() {
        List<StrVal> samples = List.of(
                StrVal.bottom(),
                StrVal.of("db.primary.url"),
                StrVal.of("db.replica.url"),
                StrVal.prefix("db."),
                StrVal.suffix(".url"),
                StrVal.pattern("db.", ".url"),
                StrVal.top()
        );
        for (StrVal x : samples) {
            assertEquals(x, x.join(StrVal.bottom()));
            assertEquals(x, StrVal.bottom().join(x));
            assertEquals(x, x.join(x));
            assertEquals(StrVal.top(), x.join(StrVal.top()));
            for (StrVal y : samples) {
                StrVal lub = x.join(y);
                assertEquals(lub, y.join(x), "join 必须满足交换律: " + x + " vs " + y);
                assertTrue(x.lessOrEqual(lub), x + " 必须 <= " + lub);
                assertTrue(y.lessOrEqual(lub), y + " 必须 <= " + lub);
            }
        }
    }

    @Test
    void concatIsGaloisOptimalForAllWildcardCombinations() {
        // 核心回归验证：PREFIX("db.") + CONST(".url") 必须生成 PATTERN("db.", ".url") 即 db.*.url
        assertEquals(StrVal.pattern("db.", ".url"),
                StrVal.concat(StrVal.prefix("db."), StrVal.of(".url")));

        // TOP + CONST(".url") 必须保留已知后缀 SUFFIX(".url") 即 *.url
        assertEquals(StrVal.suffix(".url"),
                StrVal.concat(StrVal.top(), StrVal.of(".url")));

        // CONST("dynamic.") + TOP => PREFIX("dynamic.")
        assertEquals(StrVal.prefix("dynamic."),
                StrVal.concat(StrVal.of("dynamic."), StrVal.top()));

        // 多段动态拼接自动折叠中间通配、保留外层前后缀: "db." + region + "." + role + ".url" => db.*.url
        StrVal step1 = StrVal.concat(StrVal.of("db."), StrVal.top());
        StrVal step2 = StrVal.concat(step1, StrVal.of("."));
        StrVal step3 = StrVal.concat(step2, StrVal.top());
        StrVal step4 = StrVal.concat(step3, StrVal.of(".url"));
        assertEquals(StrVal.pattern("db.", ".url"), step4);

        // 两通配拼接
        assertEquals(StrVal.pattern("a.", ".z"),
                StrVal.concat(StrVal.prefix("a."), StrVal.suffix(".z")));
        assertEquals(StrVal.prefix("a."),
                StrVal.concat(StrVal.prefix("a."), StrVal.prefix("b.")));
        assertEquals(StrVal.top(),
                StrVal.concat(StrVal.suffix(".a"), StrVal.prefix("b.")));
        assertEquals(StrVal.bottom(),
                StrVal.concat(StrVal.bottom(), StrVal.of("x")));
    }

    @Test
    void patternMatchingAndRelaxedCanonicalization() {
        assertTrue(StrVal.of("a.b").matches("a.b"));
        assertFalse(StrVal.of("a.b").matches("a.c"));
        assertTrue(StrVal.prefix("a.").matches("a.b.c"));
        assertTrue(StrVal.suffix(".url").matches("db.url"));
        assertTrue(StrVal.pattern("a.", ".z").matches("a.mid.z"));
        assertTrue(StrVal.pattern("a.", ".z").matches("a..z"));
        assertFalse(StrVal.pattern("a.", ".z").matches("a.z"));
        assertFalse(StrVal.bottom().matches("anything"));

        StrVal camelPat = StrVal.pattern("myApp.", ".hostName").canonicalize();
        assertEquals(StrVal.pattern("my-app.", ".host-name"), camelPat);
        assertTrue(camelPat.matches("my-app.primary.host-name"));
    }

    @Test
    void abstractStrBoundedSetAndWideningAndParamTemplates() {
        // <= 4 个分支常量精确保留集合，不丢失具体键名
        AbstractStr b1 = AbstractStr.of("pay.alipay").join(AbstractStr.of("pay.wechat"));
        AbstractStr full = AbstractStr.concat(b1, AbstractStr.of(".url"));
        assertTrue(full.isConstSet());
        assertEquals(Set.of("pay.alipay.url", "pay.wechat.url"), full.consts());

        // 超出 K=4 容量时自动加宽折叠为单通配模式 pay.*.url
        AbstractStr widened = full
                .join(AbstractStr.of("pay.stripe.url"))
                .join(AbstractStr.of("pay.paypal.url"))
                .join(AbstractStr.of("pay.apple.url"));
        assertFalse(widened.isConstSet());
        assertEquals(StrVal.pattern("pay.", ".url"), widened.toStrVal());

        // 形式参数符号模板复合与调用点实例化: ("app." + $0 + ".ms") 代入 "timeout" => "app.timeout.ms"
        AbstractStr tmpl = AbstractStr.concat(
                AbstractStr.concat(AbstractStr.of("app."), AbstractStr.param(0)),
                AbstractStr.of(".ms"));
        assertTrue(tmpl.isParam());
        AbstractStr inst = tmpl.instantiate(List.of(AbstractStr.of("timeout")));
        assertEquals(Set.of("app.timeout.ms"), inst.consts());
    }
}
