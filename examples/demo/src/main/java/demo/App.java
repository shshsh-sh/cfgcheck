package demo;

import org.springframework.core.env.Environment;

public class App {

    interface ConfigAccessor {
        String read(Environment env, String subKey);
    }

    static final class CacheAccessor implements ConfigAccessor {
        @Override
        public String read(Environment env, String subKey) {
            return env.getProperty(EnvKeys.CACHE + "." + subKey);
        }
    }

    public static void main(String[] args) {
        Environment env = null;
        ConfigAccessor accessor = new CacheAccessor();
        String region = args.length > 0 ? args[0] : "cn";

        String a = env.getProperty("payment.timeout");
        String b = accessor.read(env, "mode");
        String c = env.getProperty("db." + region + ".url");
        String e = System.getenv("DB_URL");
        String f = System.getProperty("java.io.tmpdir");
        System.out.println(a + b + c + e + f);
    }
}
