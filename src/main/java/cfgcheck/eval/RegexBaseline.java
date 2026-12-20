package cfgcheck.eval;

import cfgcheck.KeyRead;
import cfgcheck.StrVal;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 朴素源码正则基线工具（Regex / Grep Baseline）：
 *
 * <p>模拟传统工程脚本仅使用正则表达式扫描 {@code .java} 源文件里的
 * {@code @Value("${key:default}")} 与 {@code .getProperty("key")} 字面量。
 * 用于在评测实验中与 {@code cfgcheck} 的字节码抽象解释 + CHA/SCC 过程间分析进行定量对比。
 */
public final class RegexBaseline {

    private static final Pattern VALUE_LITERAL =
            Pattern.compile("@Value\\s*\\(\\s*\"\\$\\{([A-Za-z0-9_.-]+)(:[^}\"]*)?\\}\"\\s*\\)");
    private static final Pattern GET_PROP_LITERAL =
            Pattern.compile("\\bget(?:Required)?Property\\s*\\(\\s*\"([A-Za-z0-9_.-]+)\"\\s*(?:,\\s*([^)]+))?\\)");

    private RegexBaseline() {
    }

    public static List<KeyRead> scanDirectory(Path srcRoot) throws IOException {
        List<KeyRead> reads = new ArrayList<>();
        if (srcRoot == null || !Files.isDirectory(srcRoot)) {
            return reads;
        }
        try (Stream<Path> walk = Files.walk(srcRoot)) {
            List<Path> javaFiles = walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                    .sorted()
                    .toList();
            for (Path file : javaFiles) {
                reads.addAll(scanSource(file.getFileName().toString(),
                        Files.readString(file, StandardCharsets.UTF_8)));
            }
        }
        return reads;
    }

    public static List<KeyRead> scanSource(String fileName, String sourceText) {
        List<KeyRead> out = new ArrayList<>();
        String[] lines = sourceText.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int lineNo = i + 1;
            Matcher mv = VALUE_LITERAL.matcher(line);
            while (mv.find()) {
                String key = mv.group(1).trim();
                boolean hasDef = mv.group(2) != null;
                out.add(new KeyRead(key, StrVal.of(key), KeyRead.Kind.VALUE,
                        hasDef, fileName + ":" + lineNo));
            }
            Matcher mp = GET_PROP_LITERAL.matcher(line);
            while (mp.find()) {
                String key = mp.group(1).trim();
                boolean hasDef = mp.group(2) != null && !mp.group(2).trim().endsWith(".class");
                out.add(new KeyRead(key, StrVal.of(key), KeyRead.Kind.ENVIRONMENT,
                        hasDef, fileName + ":" + lineNo));
            }
        }
        return out;
    }
}
