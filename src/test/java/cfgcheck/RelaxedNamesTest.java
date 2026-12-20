package cfgcheck;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class RelaxedNamesTest {

    @Test
    void camelCaseToKebab() {
        assertEquals("my-app.foo-bar", RelaxedNames.canonical("myApp.fooBar"));
    }

    @Test
    void snakeCaseToKebab() {
        assertEquals("my-app.foo-bar", RelaxedNames.canonical("my_app.foo_bar"));
    }

    @Test
    void upperSnakeToKebab() {
        assertEquals("my-app.foo-bar", RelaxedNames.canonical("MY_APP.FOO_BAR"));
    }

    @Test
    void kebabStays() {
        assertEquals("my-app.foo-bar", RelaxedNames.canonical("my-app.foo-bar"));
        assertEquals("my-app.foo-bar", RelaxedNames.canonical("my-app.foo-bar"));
    }

    @Test
    void fieldNames() {
        assertEquals("pool-size", RelaxedNames.toKebab("poolSize"));
        assertEquals("timeout-ms", RelaxedNames.toKebab("timeoutMs"));
        assertEquals("url", RelaxedNames.toKebab("url"));
    }
}
