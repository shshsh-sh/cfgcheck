package demo;

import org.springframework.core.env.Environment;

public class App {
    static String load(Environment env, String suffix) {
        return env.getProperty(suffix);
    }

    public static void main(String[] args) {
        Environment env = null;
        String a = env.getProperty("payment.timeout");
        String b = env.getProperty(EnvKeys.CACHE + ".mode");
        String c = env.getProperty("dynamic." + args.length);
        String d = load(env, "app.pool-size");
        String e = System.getenv("DB_URL");
        String f = System.getProperty("java.io.tmpdir");
        System.out.println(a + b + c + d + e + f);
    }
}
