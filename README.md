# cfgcheck — Java/Spring 配置契约检查

> 给定一个 Java 仓库（class 文件 + 配置文件），自动找出「代码读的键 / 配置提供的键 / 代码声明的需求」三者之间对不上的地方。

选题与设计的完整说明见 [docs/PROPOSAL.md](docs/PROPOSAL.md)。

## 它能查什么

| 类别 | 含义 | 例子 |
|---|---|---|
| `missing` | 代码读了一个字面量键，所有 profile 都没有，且没有默认值 | `@Value("${payment.timeout}")` 但配置里是 `timeout-ms` |
| `defaulted` | 同上，但代码写了默认值 | `@Value("${payment.retrycount:1}")` |
| `dead` | 配置里有这个键，但没有任何代码读它 | `legacy.gateway` 没人用 |
| `drift` | 这个键只在部分 profile 里存在 | `cache.ttl` 只在 `application-prod.yml` |
| `unknown` | 键是动态算出来的，静态判断不了（诚实标注，不瞎报） | `"feature." + name`、`${app.${region}.timeout}` |

`System.getProperty` / `System.getenv` / `Properties.getProperty` 属于**外部键源**，单独列出，不参与 yml 比对。

## 快速开始

```bash
# 1. 下载 Tai-e 0.5.4 发行版 jar（约 30MB）到 lib/
./tools/get-tai-e.sh

# 2. 跑测试
./gradlew test

# 3. 分析示例工程（先把它编译一下）
javac -d examples/demo/build/classes $(find examples/demo/src/main/java -name '*.java')
./gradlew run --args="--cp examples/demo/build/classes --main demo.App \
    --config-dir examples/demo/src/main/resources --format text"
```

输出示例：

```
cfgcheck 0.1.0 — Java 配置契约检查

配置文件: 3 个
profile: default
读取点: 12 个（Spring 契约 10，外部键源 2）

汇总: 配置键 8 个，被读 5 (62.5%)，缺键 0，缺键(有默认) 1，死键 3，漂移 1，无法判定 2

== 缺键(有默认) (defaulted) [1] ==
  [likely] payment.retrycount
      at demo.PaymentConfig#retryCount
      缺少于 profile: [default, prod]，来源=Value 注解

== 死键 (dead) [3] ==
  [likely] payment.retry-count
  [likely] legacy.gateway
  [likely] cache.ttl

== 漂移 (drift) [1] ==
  [likely] cache.ttl
      只在部分 profile 中存在，缺少: [default]

== 无法判定 (unknown) [2] ==
  [possible] app.${region}.timeout
      at demo.PaymentConfig#nested
  [possible] dynamic.*
      at demo.App#main:14
```

## 命令行

```
cfgcheck --cp <classes 或 jar> [选项]

  --cp <path>          要分析的 classpath（可重复）；目录或 jar
  --main <class>       主类（建议给，Tai-e 用它做入口）
  --config-dir <dir>   配置目录（默认在 --cp 的目录里找 application*.*）
  --config <file>      额外指定配置文件（可重复）
  --profile <name>     指定激活的 profile（可重复；默认读 spring.profiles.active）
  --api <Class.method> 自定义配置读取器（可重复），第一个参数视为键
  --format <text|json|sarif>  输出格式，默认 text
  --out <file>         输出文件（默认 stdout）
  --fail-on <missing|dead|any|none>  命中时退出码为 1，默认 none
```

`--format sarif` 输出 SARIF 2.1.0，可以直接喂给 GitHub Code Scanning / GitLab。

## 设计

```
┌──────────────────────────┐        ┌───────────────────────────┐
│ 代码侧（Tai-e 的 IR）      │        │ 配置侧                     │
│ @Value / @ConfigurationProperties │ properties / yml / .env   │
│ Environment.getProperty  │        │ profile 合并 / import      │
│ 常量传播 + 字符串抽象域    │        │ 展平成点号键               │
│        ↓                 │        │        ↓                  │
│ K_code = 字面量 ∪ 模式    │        │ K_conf(p)                  │
└───────────┬──────────────┘        └─────────────┬─────────────┘
            └──────────────┬────────────────────────┘
                           ▼
       matching（relaxed binding 规范化 + 模式匹配 + 默认值）
                           ▼
       分类：missing / dead / drift / unknown + 置信度
```

### 核心分析

- **字符串抽象域** [`StrVal`](src/main/java/cfgcheck/StrVal.java)：`⊥ ⊑ 字面量 ⊑ 前缀/后缀/单通配 ⊑ ⊤`。
  只允许一个通配段 ⇒ 格高度有限 ⇒ 数据流一定收敛。
- **过程内常量传播** [`ConstStrings`](src/main/java/cfgcheck/ConstStrings.java)：在 Tai-e IR 上做前向 may 数据流，
  处理字面量、拷贝、`static final` 常量、`String.valueOf`、`String.format`（全常量时）
  以及 Java 9+ 的 `invokedynamic` 字符串拼接（`StringConcatFactory`）。
- **过程间摘要** [`KeyExtractor`](src/main/java/cfgcheck/KeyExtractor.java)：配置读取经常经过包装器（`Config.get(k)`），
  先记录"参数 → 配置读取"的摘要，再在调用点代入实参（最多 4 轮，支持嵌套包装器）。
- **配置侧** [`ConfigLoader`](src/main/java/cfgcheck/ConfigLoader.java)：properties / yml / `.env`，
  `application-{profile}.*` 覆盖 `application.*`，支持 `spring.profiles.active/include`。
- **匹配** [`Checker`](src/main/java/cfgcheck/Checker.java)：Spring relaxed binding 规范化
  （`my-app.foo-bar` ≡ `myApp.fooBar` ≡ `MY_APP_FOO_BAR`）+ 模式匹配 + 默认值 + 三档置信度。

### 为什么这不是 grep

```java
@ConfigurationProperties(prefix = "app.datasource")
class Props { int poolSize; }              // 源码里没有 "app.datasource.pool-size" 这个字符串

env.getProperty(PREFIX + "." + env + ".url");   // db.*.url：要抽象域才拿得到模式
```

## 模块一览

| 文件 | 职责 |
|---|---|
| `Main.java` | CLI、驱动 Tai-e world 构建、调度分析与输出 |
| `KeyExtractor.java` | 注解 + API + 白名单 → 读取点；包装器摘要 |
| `ConstStrings.java` | 过程内字符串常量传播 |
| `StrVal.java` | 字符串抽象域 |
| `ConfigLoader.java` | 配置文件解析与 profile 合并 |
| `RelaxedNames.java` | relaxed binding 规范化 |
| `Checker.java` | 比对与分类 |
| `Report.java` | text / JSON / SARIF |
| `KeyRead.java` | 读取点模型 |

依赖：Tai-e 0.5.4（分析前端 IR/注解/常量）、SnakeYAML、Jackson（都在 Tai-e 的 fat jar 里）。
运行环境：JDK 17+。

## 已知限制（未来工作）

- 只做**单模块**工程；多模块聚合未实现。
- 不支持**配置值的类型校验**（`server.port: abc`）。
- 不支持**自动修复**。
- 外部键源（环境变量 / 配置中心 / `-D`）只列出，不参与比对。
- 反射 / 自定义 `Properties.load()` 产生的键不建模（在报告里会归入"无法判定"或忽略）。
- 嵌套 `@ConfigurationProperties` 内部类、Spring 的 profile 组（`profile group`）未处理。
- 只做 context-insensitive 的包装器摘要（没有 1-call-site 对比实验）。

## 测试

```bash
./gradlew test
```

覆盖：抽象域的 join/concat/match、relaxed binding、properties/yml/.env 解析、profile 合并、
五类结论的分类逻辑。
