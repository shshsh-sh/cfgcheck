package cfgcheck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RelaxedNamesTest {

    @Test
    void camelSnakeAndAcronymToKebab() {
        assertEquals("my-app.foo-bar", RelaxedNames.canonical("myApp.fooBar"));
        assertEquals("my-app.foo-bar", RelaxedNames.canonical("my_app.foo_bar"));
        assertEquals("my-app.foo-bar", RelaxedNames.canonical("MY_APP.FOO_BAR"));
        assertEquals("my-app.foo-bar", RelaxedNames.canonical("my-app.foo-bar"));
        assertEquals("my-app.http-url", RelaxedNames.canonical("myApp.httpURL"));
        assertEquals("http-server.ssl-port", RelaxedNames.canonical("HTTPServer.SSLPort"));
    }

    @Test
    void upperSnakeEnvKeyEquivalenceWithoutDots() {
        // 真实环境变量不含点号（MY_APP_FOO_BAR），必须与点分属性键等价匹配
        assertTrue(RelaxedNames.isUpperSnakeEnvKey("MY_APP_FOO_BAR"));
        assertTrue(RelaxedNames.isUpperSnakeEnvKey("DB_POOL_MAX_SIZE2"));
        assertFalse(RelaxedNames.isUpperSnakeEnvKey("MY_APP.FOO_BAR"));
        assertFalse(RelaxedNames.isUpperSnakeEnvKey("my_app_foo_bar"));

        assertTrue(RelaxedNames.equivalent("my-app.foo-bar", "MY_APP_FOO_BAR"));
        assertTrue(RelaxedNames.equivalent("myApp.fooBar", "MY_APP_FOO_BAR"));
        assertTrue(RelaxedNames.equivalent("MY_APP_FOO_BAR", "my_app.foo_bar"));

        // 非环境变量风格的普通属性键之间不应混淆点号与连字符层级
        assertFalse(RelaxedNames.equivalent("my.app.foo", "my-app.foo"));
    }

    @Test
    void listIndicesPreservedAndNormalized() {
        assertEquals("app.servers[0].host-name", RelaxedNames.canonical("app.servers[0].hostName"));
        assertEquals("app.servers[*].host-name",
                RelaxedNames.eraseIndices(RelaxedNames.canonical("app.servers[12].hostName")));
        assertEquals("app.whitelist",
                RelaxedNames.stripTrailingIndices("app.whitelist[0]"));
    }

    @Test
    void fieldNamesToKebab() {
        assertEquals("pool-size", RelaxedNames.toKebab("poolSize"));
        assertEquals("timeout-ms", RelaxedNames.toKebab("timeoutMs"));
        assertEquals("oauth2-client", RelaxedNames.toKebab("oauth2Client"));
    }
}
