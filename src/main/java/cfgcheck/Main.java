package cfgcheck;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import pascal.taie.WorldBuilder;
import pascal.taie.config.Options;

/**
 * 命令行入口。
 *
 * <pre>
 * cfgcheck --cp target/classes [--config-dir src/main/resources] [--profile prod]
 *          [--api com.acme.Config.get] [--format text|json|sarif] [--out report.sarif]
 *          [--fail-on missing|dead|any|none]
 * </pre>
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        Cli cli = Cli.parse(args);
        if (cli == null) {
            return;
        }
        if (cli.help) {
            Cli.printUsage();
            return;
        }
        if (cli.cp.isEmpty()) {
            System.err.println("错误：至少需要一个 --cp <classes 或 jar>");
            Cli.printUsage();
            System.exit(2);
            return;
        }

        // 1) 用 Tai-e 构建 World（读 class 文件）
        List<String> taiEArgs = new ArrayList<>();
        for (String path : cli.cp) {
            taiEArgs.add("-cp");
            taiEArgs.add(path);
            // -acp 会把 classpath 里所有类登记为 input-class，
            // 这样配置类（Spring 扫描发现、不被 main 直接引用）也会进 World。
            taiEArgs.add("-acp");
            taiEArgs.add(path);
        }
        if (cli.mainClass != null) {
            taiEArgs.add("-m");
            taiEArgs.add(cli.mainClass);
        }
        Path worldOut = Files.createTempDirectory("cfgcheck-world");
        taiEArgs.add("--output-dir");
        taiEArgs.add(worldOut.toString());
        // 配置类往往不会被 main 直接引用（Spring 是扫描出来的），
        // 所以这里用 closed-world builder，把 classpath 里的类都装进来。
        Options options = Options.parse(taiEArgs.toArray(new String[0]));
        WorldBuilder builder = options.getWorldBuilderClass().getConstructor().newInstance();
        builder.build(options);

        // 2) 抽取读取点
        List<KeyRead> reads = new KeyExtractor(cli.apis).extract();

        // 3) 解析配置
        List<Path> configDirs = new ArrayList<>(cli.configDirs);
        if (configDirs.isEmpty() && cli.configFiles.isEmpty()) {
            // 默认在 classpath 目录里找 application*.*
            for (String cp : cli.cp) {
                Path p = Path.of(cp);
                if (Files.isDirectory(p)) {
                    configDirs.add(p);
                }
            }
        }
        ConfigLoader.Loaded config = ConfigLoader.load(configDirs, cli.configFiles, cli.profiles);

        // 4) 比对
        List<Checker.Finding> findings = Checker.check(reads, config);

        // 5) 输出
        String output = switch (cli.format) {
            case "json" -> Report.json(reads, config, findings);
            case "sarif" -> Report.sarif(reads, config, findings);
            default -> Report.text(reads, config, findings);
        };
        if (cli.out != null) {
            Files.writeString(cli.out, output);
            System.out.println("报告已写入: " + cli.out);
        } else {
            System.out.print(output);
        }

        // 6) 退出码
        if (!cli.failOn.equals("none")) {
            boolean fail = findings.stream().anyMatch(f -> {
                return switch (cli.failOn) {
                    case "missing" -> f.category().equals(Checker.MISSING);
                    case "dead" -> f.category().equals(Checker.DEAD);
                    case "any" -> true;
                    default -> false;
                };
            });
            if (fail) {
                System.exit(1);
            }
        }
    }

    // ------------------------------------------------------------------

    static final class Cli {
        List<String> cp = new ArrayList<>();
        List<Path> configDirs = new ArrayList<>();
        List<Path> configFiles = new ArrayList<>();
        List<String> profiles = new ArrayList<>();
        List<String> apis = new ArrayList<>();
        String mainClass;
        String format = "text";
        Path out;
        String failOn = "none";
        boolean help;

        static Cli parse(String[] args) {
            Cli cli = new Cli();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "-h", "--help" -> cli.help = true;
                    case "--cp" -> cli.cp.add(next(args, ++i, arg));
                    case "--config-dir" -> cli.configDirs.add(Path.of(next(args, ++i, arg)));
                    case "--config" -> cli.configFiles.add(Path.of(next(args, ++i, arg)));
                    case "--profile" -> cli.profiles.add(next(args, ++i, arg));
                    case "--api" -> cli.apis.add(next(args, ++i, arg));
                    case "--main" -> cli.mainClass = next(args, ++i, arg);
                    case "--format" -> cli.format = next(args, ++i, arg);
                    case "--out" -> cli.out = Path.of(next(args, ++i, arg));
                    case "--fail-on" -> cli.failOn = next(args, ++i, arg);
                    default -> {
                        System.err.println("未知参数: " + arg);
                        printUsage();
                        return null;
                    }
                }
            }
            return cli;
        }

        private static String next(String[] args, int i, String arg) {
            if (i >= args.length) {
                throw new IllegalArgumentException("参数缺少取值: " + arg);
            }
            return args[i];
        }

        static void printUsage() {
            System.out.println("""
                    cfgcheck — Java/Spring 配置契约检查

                    用法:
                      cfgcheck --cp <classes 或 jar> [选项]

                    选项:
                      --cp <path>          要分析的 classpath（可重复）；目录或 jar
                      --config-dir <dir>   配置目录（默认在 --cp 的目录里找 application*.*）
                      --config <file>      指定配置文件（可重复）
                      --profile <name>     指定激活的 profile（可重复；默认读 spring.profiles.active）
                      --api <Class.method> 自定义配置读取器（可重复），第一个参数视为键
                      --main <class>       主类（可选，传给 Tai-e）
                      --format <text|json|sarif>  输出格式，默认 text
                      --out <file>         输出文件（默认 stdout）
                      --fail-on <missing|dead|any|none>  命中时退出码为 1，默认 none
                      -h, --help           帮助

                    示例:
                      ./gradlew run --args="--cp ../demo/build/classes/java/main --format text"
                    """);
        }
    }

    private Main() {
    }
}
