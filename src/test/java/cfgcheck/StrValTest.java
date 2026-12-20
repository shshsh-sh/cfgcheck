package cfgcheck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class StrValTest {

    @Test
    void joinSameLiteral() {
        assertEquals(StrVal.of("a.b"), StrVal.of("a.b").join(StrVal.of("a.b")));
    }

    @Test
    void joinDifferentLiteralIsTop() {
        assertEquals(StrVal.top(), StrVal.of("a").join(StrVal.of("b")));
    }

    @Test
    void joinLiteralAndPrefixCoveringIt() {
        assertEquals(StrVal.prefix("db."), StrVal.of("db.pool").join(StrVal.prefix("db.")));
        assertEquals(StrVal.prefix("db."), StrVal.prefix("db.").join(StrVal.of("db.pool")));
    }

    @Test
    void joinPrefixesKeepsShorter() {
        assertEquals(StrVal.prefix("db."), StrVal.prefix("db.").join(StrVal.prefix("db.pool")));
        assertEquals(StrVal.top(), StrVal.prefix("db.").join(StrVal.prefix("cache.")));
    }

    @Test
    void joinBottomIdentity() {
        assertEquals(StrVal.of("x"), StrVal.of("x").join(StrVal.bottom()));
        assertEquals(StrVal.of("x"), StrVal.bottom().join(StrVal.of("x")));
    }

    @Test
    void concatConsts() {
        assertEquals(StrVal.of("db.pool"), StrVal.concat(StrVal.of("db."), StrVal.of("pool")));
    }

    @Test
    void concatConstAndPrefix() {
        assertEquals(StrVal.prefix("a.b."), StrVal.concat(StrVal.of("a.b"), StrVal.prefix(".")));
        assertEquals(StrVal.prefix("cache."),
                StrVal.concat(StrVal.of("cache."), StrVal.prefix("")));
    }

    @Test
    void concatConstAndTopIsPrefix() {
        // "dynamic." + unknown  =>  dynamic.*
        assertEquals(StrVal.prefix("dynamic."), StrVal.concat(StrVal.of("dynamic."), StrVal.top()));
    }

    @Test
    void concatTwoWildcardsIsTop() {
        assertEquals(StrVal.top(), StrVal.concat(StrVal.prefix("a."), StrVal.prefix("b.")));
    }

    @Test
    void messagesMatch() {
        assertTrue(StrVal.of("a.b").matches("a.b"));
        assertFalse(StrVal.of("a.b").matches("a.c"));
        assertTrue(StrVal.prefix("a.").matches("a.b.c"));
        assertFalse(StrVal.prefix("a.").matches("b.a"));
        assertTrue(StrVal.pattern("a.", ".z").matches("a.mid.z"));
        assertFalse(StrVal.pattern("a.", ".z").matches("a.z"));
        assertTrue(StrVal.top().matches("anything"));
        assertFalse(StrVal.bottom().matches("anything"));
    }

    @Test
    void textForm() {
        assertEquals("*", StrVal.top().text());
        assertEquals("db.*", StrVal.prefix("db.").text());
        assertEquals("*.url", StrVal.suffix(".url").text());
        assertEquals("a.*.b", StrVal.pattern("a.", ".b").text());
    }
}
