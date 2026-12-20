# `cfgcheck` — Java / Spring 配置契约静态检查器

> 基于 Tai-e 静态程序分析框架，直接分析编译后的 JVM 字节码与多环境配置文件，自动发现**缺键（`missing`）**、**默认值掩盖拼写错误（`defaulted`）**、**废弃死键（`dead`）**、**多环境漂移（`drift`）**，并对**动态计算键（`unknown`）**给出精确模式边界。支持输出终端文本、JSON、可直接接入 GitHub Code Scanning 的 **SARIF 2.1.0** 以及自包含 **HTML 可视化覆盖率看板**。

完整的形式化模型、抽象域设计与可靠性分析见 [docs/PROPOSAL.md](docs/PROPOSAL.md)。

---

## 核心特性

- **有界析取 + 单通配字符串抽象域**：精确追踪字面量、`static final` 跨类常量、`if/else` 多分支有限候选集（$K=4$）、`String.format`、`StringBuilder.append` 与 Java 9+ `invokedynamic` 字符串拼接，自动推导出 `feature.*`、`*.url`、`db.*.url` 等模式且保证循环有限步收敛。
- **CHA 调用图 + Tarjan SCC 多态过程间摘要**：通过形式参数符号模板（$p \cdot \$i \cdot s$）合成方法的返回值摘要与配置读取摘要，支持跨多层辅助函数、拼接前缀包装器以及接口/虚方法多态分发的配置读取追踪。
- **全覆盖 Spring / JDK 读取建模**：
  - `@Value`（支持多占位符、`:` 默认值、`${new.key:${old.key:def}}` 嵌套回退拆解、`${app.${region}.url}` 动态模式提取）；
  - `@ConfigurationProperties`（支持类、Record、`@Bean` 方法、`@EnableConfigurationProperties`，递归展开嵌套 POJO、`List<T>` / 数组 `[*]` 与 `Map<String, V>` `.*`）；
  - `@ConditionalOnProperty`、`Environment`、`Binder.bind / bindOrCreate`、自定义 `--api Class.method` 白名单，以及 `System.getenv` / `System.getProperty` / `Properties.getProperty` 外部源审计。
- **真实 Spring Boot 配置拓扑解析**：支持 `.properties`、**`---` 多文档 YAML**（含 `spring.config.activate.on-profile`）、**`spring.config.import` 导入链**、`.env` 跨源环境变量关联降级、完整 Relaxed Binding（含 `MY_APP_FOO_BAR` $\equiv$ `my-app.foo-bar`）及 Levenshtein 编辑距离近似键纠错建议。
- **CI 友好输出**：`text`、`json`、带源码与配置文件精确定义行号（`physicalLocation`）的 `sarif`（SARIF 2.1.0）、零外部依赖的单文件 `html` 覆盖率看板，以及 `--fail-on` 退出码门禁。

---

## 五类诊断速览

| 类别 | 判定条件 | 典型场景 |
|---|---|---|
| `missing` | 代码无默认值读取字面量键，且所有目标 Profile 均未定义 | `@Value("${payment.timeout}")`，配置误写为 `payment.timeout-ms` |
| `defaulted` | 代码带默认值（或条件开关）读取字面量键，所有目标 Profile 均未定义 | `@Value("${payment.retrycount:1}")` 拼写错误被 `:1` 静默掩盖 |
| `dead` | 配置文件定义了该键，但没有任何字面量或规范化模式覆盖它 | 业务下线遗留的 `legacy.gateway` |
| `drift` | 配置键仅在部分目标 Profile 中存在，在其余 Profile 中缺失 | `cache.ttl` 仅存在于 `application-prod.yml` 而 `default` 缺失 |
| `unknown` | 键名含运行期动态输入，静态提取出通配模式并诚实标注 | `env.getProperty("db." + region + ".url")` $\to$ `db.*.url` |

---

## 快速开始

环境要求：**JDK 17+**（Gradle Wrapper 已内置）。

```bash
# 1. 确保 Tai-e 0.5.4 依赖就绪（若 lib/tai-e-all-0.5.4.jar 已存在会自动跳过）
./tools/get-tai-e.sh

# 2. 运行全部单元测试、端到端字节码测试与动态 Oracle 基准评测
./gradlew test

# 3. 编译并检查内置示例工程 examples/demo
mkdir -p examples/demo/build/classes
javac -g -d examples/demo/build/classes $(find examples/demo/src/main/java -name '*.java')

./gradlew -q run --args="--cp examples/demo/build/classes \
    --main demo.App \
    --src-dir examples/demo/src/main/java \
    --config-dir examples/demo/src/main/resources \
    --format text"
```

终端实际输出：

```text
cfgcheck 0.2.0 — Java/Spring 配置契约静态检查报告

配置文件: 3 个
  examples/demo/src/main/resources/.env
  examples/demo/src/main/resources/application-prod.yml
  examples/demo/src/main/resources/application.yml
目标 profile: default, prod
读取点: 15 个（Spring 契约 13，外部键源 2）
.env 环境变量: 1 个 [DB_URL]

汇总: 业务配置键 13 个，已被代码覆盖 10 (76.9%)，缺键 1，缺键(有默认) 1，死键 3，漂移 1，无法判定 2

== 缺键 (missing) [1] ==
  [definite] payment.webhook-url
      at demo.PaymentConfig#webhookUrl
      所有目标 profile [default, prod] 均未定义，来源=Value 注解

== 缺键(有默认) (defaulted) [1] ==
  [likely] payment.retrycount
      at demo.PaymentConfig#retryCount
      所有目标 profile [default, prod] 均未定义，来源=Value 注解；疑似拼写偏差，建议核对配置键 `payment.retry-count`

== 死键 (dead) [3] ==
  [likely] payment.retry-count
      in examples/demo/src/main/resources/application.yml:3
      没有任何代码字面量或模式读取该配置键
  [likely] legacy.gateway
      in examples/demo/src/main/resources/application.yml:21
      没有任何代码字面量或模式读取该配置键
  [likely] cache.ttl
      in examples/demo/src/main/resources/application-prod.yml:2
      没有任何代码字面量或模式读取该配置键

== 漂移 (drift) [1] ==
  [likely] cache.ttl
      in examples/demo/src/main/resources/application-prod.yml:2
      仅在 profile [prod] 中存在，缺少于: [default]

== 无法判定 (unknown) [2] ==
  [possible] app.${region:cn}.endpoint
      at demo.PaymentConfig#regionalEndpoint
      动态计算键（动态占位符，抽象模式=app.*.endpoint），无法折叠为单一字面量
  [possible] db.*.url
      at demo.App#main:25
      动态计算键（Environment API，抽象模式=db.*.url），无法折叠为单一字面量

== 外部键源（独立审计，不混入 application 配置空间） [2] ==
  [system_env] DB_URL  at demo.App#main:26  [.env 已定义]
  [system_property] java.io.tmpdir  at demo.App#main:27
```

也可以一键导出 HTML 覆盖率看板或 SARIF 2.1.0 报告：

```bash
# 生成单文件 HTML 覆盖率看板
./gradlew -q run --args="--cp examples/demo/build/classes --src-dir examples/demo/src/main/java \
    --config-dir examples/demo/src/main/resources --format html --out build/cfgcheck-report.html"

# 生成 SARIF 2.1.0 代码扫描报告，并在存在缺键时返回退出码 1
./gradlew -q run --args="--cp examples/demo/build/classes --src-dir examples/demo/src/main/java \
    --config-dir examples/demo/src/main/resources --format sarif --out build/cfgcheck.sarif --fail-on missing"
```

---

## 命令行参考

```text
用法:
  cfgcheck --cp <classes目录或jar> [选项]

选项:
  --cp <path>                        待分析字节码路径（目录或 jar，可重复指定）
  --main <class>                     主类名（可选，传给 Tai-e 作为入口提示）
  --src-dir <dir>                    源码根目录（可选，用于在 SARIF/报告中定位物理源码文件路径，可重复）
  --config-dir <dir>                 配置文件搜索目录（默认扫描 --cp 目录；可重复）
  --config <file>                    额外显式指定配置文件（可重复）
  --profile <name>                   仅审查指定激活 Profile（可重复；未指定时默认审查全仓所有 Profile 并检测漂移）
  --api <Class.method>               注册自定义配置读取 API（默认首参为键、次参可选为默认值；可重复）
  --format <text|json|sarif|html>    输出报告格式（默认: text）
  --out <file>                       报告写入路径（默认输出到标准输出 stdout）
  --fail-on <missing|dead|drift|any|none>
                                     命中指定类别问题时以退出码 1 结束（默认: none；参数错误返回退出码 2）
  -h, --help                         显示帮助信息
```

---

## 模块结构

```text
src/main/java/cfgcheck/
├── Main.java                 # CLI 解析、Tai-e World 构建与退出码编排
├── StrVal.java               # 单通配字符串格（LCP/LCS join、Galois 最优 concat、模式匹配）
├── AbstractStr.java          # K-有界字面量集合析取域与形式参数符号模板 (p · $i · s)
├── IntraStringAnalysis.java  # Tai-e IR 过程内前向数据流分析（常量、StringBuilder、invokedynamic 等）
├── InterSummaryEngine.java   # CHA 调用图构建 + Tarjan SCC 逆拓扑不动点多态摘要求解
├── KeyExtractor.java         # Spring 注解族、Environment、Binder、外部源与自定义 API 提取
├── KeyRead.java              # 读取点模型与位置/调用链信息
├── RelaxedNames.java         # Spring Boot Relaxed Binding 规范化与跨源 UPPER_SNAKE 等价匹配
├── ConfigLoader.java         # properties / 多文档 YAML / .env / spring.config.import 解析与行号追踪
├── Checker.java              # 契约比对、非对称三档置信度与 Levenshtein 编辑距离近似键建议
├── Report.java               # text / json / sarif (2.1.0 physicalLocation) / html 报告生成
└── eval/
    ├── DynamicOracle.java    # 运行时属性拦截 Oracle（用于计算静态提取 Recall / Precision）
    └── RegexBaseline.java    # 朴素源码正则扫描基线（用于消融与收益对比）
```

---

## 已知边界

- 仅校验配置**键的引用契约**，不校验配置**值**的数据类型或业务合法性（如 `server.port: abc`）。
- 不求值任意复杂 SpEL 脚本（`#{...}`）；仅解析 `${...}` 属性占位符体系。
- 不在线连接 Nacos / Apollo 等远程配置中心服务端（可将导出的快照文件通过 `--config` 纳入检查）。
