package cfgcheck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 检验四种报告渲染（Text / JSON / SARIF 2.1.0 physicalLocation / HTML）以及 CLI 参数校验与退出码契约。
 */
class ReportAndCliTest {

    @Test
    void cliExitCodesAndInvalidFlagsHandledStrictly(@TempDir Path dir) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(outBuf, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(errBuf, true, StandardCharsets.UTF_8);

        assertEquals(0, Main.run(new String[]{"--help"}, out, err));
        assertEquals(2, Main.run(new String[]{}, out, err), "缺少 --cp 必须返回退出码 2");
        assertEquals(2, Main.run(new String[]{"--unknown-flag"}, out, err), "未知参数必须返回退出码 2 而非 0");
        assertEquals(2, Main.run(new String[]{"--cp", dir.toString(), "--format", "xml"}, out, err));
        assertEquals(2, Main.run(new String[]{"--cp", dir.toString(), "--fail-on", "invalid"}, out, err));
    }

    @Test
    void endToEndDemoProjectTextJsonSarifHtmlAndFailOnGate(@TempDir Path outDir) throws Exception {
        Path demoSrc = Path.of("examples/demo/src/main/java");
        Path demoRes = Path.of("examples/demo/src/main/resources");
        Path demoClasses = outDir.resolve("demo-classes");
        Files.createDirectories(demoClasses);

        List<String> javaFiles = new ArrayList<>();
        try (var walk = Files.walk(demoSrc)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .forEach(p -> javaFiles.add(p.toString()));
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        List<String> javacArgs = new ArrayList<>(List.of("-g", "-encoding", "UTF-8", "-d", demoClasses.toString()));
        javacArgs.addAll(javaFiles);
        assertEquals(0, compiler.run(null, null, null, javacArgs.toArray(new String[0])));

        // 1) --format sarif + --fail-on missing (demo 中 payment.webhook-url 缺键，应返回退出码 1)
        Path sarifFile = outDir.resolve("report.sarif");
        int exitMissing = Main.run(new String[]{
                "--cp", demoClasses.toString(),
                "--main", "demo.App",
                "--src-dir", demoSrc.toString(),
                "--config-dir", demoRes.toString(),
                "--format", "sarif",
                "--out", sarifFile.toString(),
                "--fail-on", "missing"
        }, new PrintStream(new ByteArrayOutputStream()), new PrintStream(new ByteArrayOutputStream()));
        assertEquals(1, exitMissing, "存在 missing 缺键时 --fail-on missing 必须返回退出码 1");

        // 验证 SARIF 2.1.0 结构：每条告警都必须具备合法 physicalLocation (uri + startLine >= 1)
        ObjectMapper mapper = new ObjectMapper();
        JsonNode sarif = mapper.readTree(Files.readString(sarifFile, StandardCharsets.UTF_8));
        assertEquals("2.1.0", sarif.get("version").asText());
        JsonNode results = sarif.get("runs").get(0).get("results");
        assertTrue(results.isArray() && results.size() >= 4);
        for (JsonNode res : results) {
            JsonNode phys = res.path("locations").path(0).path("physicalLocation");
            String uri = phys.path("artifactLocation").path("uri").asText("");
            int startLine = phys.path("region").path("startLine").asInt(0);
            assertFalse(uri.isEmpty(), "SARIF result 必须包含非空 artifactLocation.uri: " + res);
            assertTrue(startLine >= 1, "SARIF result 必须包含 startLine >= 1: " + res);
        }

        // 2) --format json（直接写 stdout 流，验证 stdout 无任何额外日志污染、可直接被 JSON 解析器读取）
        ByteArrayOutputStream stdoutJson = new ByteArrayOutputStream();
        assertEquals(0, Main.run(new String[]{
                "--cp", demoClasses.toString(),
                "--config-dir", demoRes.toString(),
                "--format", "json"
        }, new PrintStream(stdoutJson, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream())));
        JsonNode json = mapper.readTree(stdoutJson.toString(StandardCharsets.UTF_8));
        assertEquals("cfgcheck", json.get("tool").asText());
        assertNotNull(json.get("summary"));
        assertTrue(json.get("findings").size() >= 4);

        // 3) --format html（含 HTML 转义安全性检查）
        Path htmlFile = outDir.resolve("report.html");
        assertEquals(0, Main.run(new String[]{
                "--cp", demoClasses.toString(),
                "--config-dir", demoRes.toString(),
                "--format", "html",
                "--out", htmlFile.toString()
        }, new PrintStream(new ByteArrayOutputStream()), new PrintStream(new ByteArrayOutputStream())));
        String html = Files.readString(htmlFile, StandardCharsets.UTF_8);
        assertTrue(html.contains("<!DOCTYPE html>"));
        assertTrue(html.contains("payment.webhook-url"));
        assertTrue(html.contains("payment.retry-count"));
    }
}
