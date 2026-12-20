package cfgcheck;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import pascal.taie.World;
import pascal.taie.WorldBuilder;
import pascal.taie.config.Options;

/**
 * {@code cfgcheck} 命令行驱动入口。
 *
 * <p>退出码契约：
 * <ul>
 *   <li>{@code 0}：正常完成且未触发 {@code --fail-on} 门禁；</li>
 *   <li>{@code 1}：分析发现命中 {@code --fail-on} 门禁的问题；</li>
 *   <li>{@code 2}：命令行参数错误或缺少必要输入。</li>
 * </ul>
 */
public final class Main {

    private static final Set<String> VALID_FORMATS = Set.of("text", "json", "sarif", "html");
    private static final Set<String> VALID_FAIL_ON = Set.of("missing", "dead", "drift", "any", "none");

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != 0) {
            System.exit(code);
        }
    }

    /**
     * 可嵌入 JUnit 自动化测试的无 {@code System.exit} 执行入口。
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        Cli cli;
        try {
            cli = Cli.parse(args, err);
        } catch (IllegalArgumentException ex) {
            err.println("参数错误：" + ex.getMessage());
            Cli.printUsage(err);
            return 2;
        }
        if (cli == null) {
            return 2;
        }
        if (cli.help) {
            Cli.printUsage(out);
            return 0;
        }
        if (cli.cp.isEmpty()) {
            err.println("错误：至少需要指定一个 --cp <classes目录或jar>");
            Cli.printUsage(err);
            return 2;
        }
        for (String cpEntry : cli.cp) {
            if (!Files.exists(Path.of(cpEntry))) {
                err.println("错误：指定的 --cp 路径不存在: " + cpEntry);
                return 2;
            }
        }

        Path worldOut = null;
        try {
            worldOut = Files.createTempDirectory("cfgcheck-world");
            buildTaiEWorld(cli.cp, cli.mainClass, worldOut);

            // 1) 静态分析抽取全部代码侧读取点
            List<KeyRead> reads = new KeyExtractor(cli.apis).extract();

            // 2) 加载与合并多环境配置文件
            List<Path> configDirs = new ArrayList<>(cli.configDirs);
            if (configDirs.isEmpty() && cli.configFiles.isEmpty()) {
                for (String cp : cli.cp) {
                    Path p = Path.of(cp);
                    if (Files.isDirectory(p)) {
                        configDirs.add(p);
                    }
                }
            }
            ConfigLoader.Loaded config = ConfigLoader.load(configDirs, cli.configFiles, cli.profiles);

            // 3) 执行配置契约比对
            List<Checker.Finding> findings = Checker.check(reads, config);

            // 4) 渲染输出报告
            String rendered = switch (cli.format) {
                case "json" -> Report.json(reads, config, findings);
                case "sarif" -> Report.sarif(reads, config, findings, cli.srcDirs);
                case "html" -> Report.html(reads, config, findings);
                default -> Report.text(reads, config, findings);
            };

            if (cli.out != null) {
                if (cli.out.getParent() != null) {
                    Files.createDirectories(cli.out.getParent());
                }
                Files.writeString(cli.out, rendered);
                out.println("报告已写入: " + cli.out);
            } else {
                out.print(rendered);
            }

            // 5) 评估 CI 门禁退出码
            if (!cli.failOn.equals("none")) {
                boolean triggered = findings.stream().anyMatch(f -> switch (cli.failOn) {
                    case "missing" -> f.category().equals(Checker.MISSING);
                    case "dead" -> f.category().equals(Checker.DEAD);
                    case "drift" -> f.category().equals(Checker.DRIFT);
                    case "any" -> true;
                    default -> false;
                });
                if (triggered) {
                    return 1;
                }
            }
            return 0;
        } catch (Exception ex) {
            err.println("执行失败：" + ex.getMessage());
            return 2;
        } finally {
            deleteRecursively(worldOut);
        }
    }

    /** 构建封闭世界 Tai-e World（自动重置全局单例并抑制底层 INFO 日志污染 stdout，确保 JSON/SARIF 标准输出纯净）。 */
    public static void buildTaiEWorld(List<String> classPaths, String mainClass, Path outputDir)
            throws Exception {
        org.apache.logging.log4j.core.config.Configurator.setRootLevel(
                org.apache.logging.log4j.Level.WARN);
        World.reset();
        List<String> taiEArgs = new ArrayList<>();
        for (String path : classPaths) {
            taiEArgs.add("-cp");
            taiEArgs.add(path);
            taiEArgs.add("-acp");
            taiEArgs.add(path);
        }
        if (mainClass != null && !mainClass.isBlank()) {
            taiEArgs.add("-m");
            taiEArgs.add(mainClass);
        }
        taiEArgs.add("--output-dir");
        taiEArgs.add(outputDir.toString());
        Options options = Options.parse(taiEArgs.toArray(new String[0]));
        WorldBuilder builder = options.getWorldBuilderClass().getConstructor().newInstance();
        PrintStream origOut = System.out;
        System.setOut(new PrintStream(java.io.OutputStream.nullOutputStream()));
        try {
            builder.build(options);
        } finally {
            System.setOut(origOut);
        }
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 忽略临时文件清理异常
                }
            });
        } catch (IOException ignored) {
            // 忽略临时目录遍历异常
        }
    }

    static final class Cli {
        final List<String> cp = new ArrayList<>();
        final List<Path> srcDirs = new ArrayList<>();
        final List<Path> configDirs = new ArrayList<>();
        final List<Path> configFiles = new ArrayList<>();
        final List<String> profiles = new ArrayList<>();
        final List<String> apis = new ArrayList<>();
        String mainClass;
        String format = "text";
        Path out;
        String failOn = "none";
        boolean help;

        static Cli parse(String[] args, PrintStream err) {
            Cli cli = new Cli();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "-h", "--help" -> cli.help = true;
                    case "--cp" -> cli.cp.add(next(args, ++i, arg));
                    case "--src-dir" -> cli.srcDirs.add(Path.of(next(args, ++i, arg)));
                    case "--config-dir" -> cli.configDirs.add(Path.of(next(args, ++i, arg)));
                    case "--config" -> cli.configFiles.add(Path.of(next(args, ++i, arg)));
                    case "--profile" -> cli.profiles.add(next(args, ++i, arg));
                    case "--api" -> cli.apis.add(next(args, ++i, arg));
                    case "--main" -> cli.mainClass = next(args, ++i, arg);
                    case "--format" -> {
                        String fmt = next(args, ++i, arg).toLowerCase();
                        if (!VALID_FORMATS.contains(fmt)) {
                            err.println("不支持的输出格式 --format: " + fmt + "（可选: text|json|sarif|html）");
                            printUsage(err);
                            return null;
                        }
                        cli.format = fmt;
                    }
                    case "--out" -> cli.out = Path.of(next(args, ++i, arg));
                    case "--fail-on" -> {
                        String mode = next(args, ++i, arg).toLowerCase();
                        if (!VALID_FAIL_ON.contains(mode)) {
                            err.println("不支持的门禁策略 --fail-on: " + mode
                                    + "（可选: missing|dead|drift|any|none）");
                            printUsage(err);
                            return null;
                        }
                        cli.failOn = mode;
                    }
                    default -> {
                        err.println("未知命令行参数: " + arg);
                        printUsage(err);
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

        static void printUsage(PrintStream stream) {
            stream.println("""
                    cfgcheck — Java/Spring 配置契约静态检查器

                    用法:
                      cfgcheck --cp <classes目录或jar> [选项]

                    选项:
                      --cp <path>                        待分析字节码路径（目录或 jar，可重复）
                      --main <class>                     主类名（可选，传给 Tai-e）
                      --src-dir <dir>                    源码根目录（可选，用于 SARIF 物理定位，可重复）
                      --config-dir <dir>                 配置目录（默认扫描 --cp 目录；可重复）
                      --config <file>                    显式指定配置文件（可重复）
                      --profile <name>                   仅审查指定 Profile（可重复；默认审查全仓所有 Profile）
                      --api <Class.method>               注册自定义配置读取器（可重复）
                      --format <text|json|sarif|html>    输出格式，默认 text
                      --out <file>                       输出文件（默认 stdout）
                      --fail-on <missing|dead|drift|any|none>
                                                         命中时退出码为 1，默认 none
                      -h, --help                         显示帮助
                    """);
        }
    }

    private Main() {
    }
}
