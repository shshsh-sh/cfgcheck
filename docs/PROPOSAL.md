# `cfgcheck`：基于抽象解释与过程间摘要的 Java/Spring 配置契约静态检查器

> **核心定位**：面向 Java 与 Spring Boot 应用的字节码级配置契约静态分析工具。基于 Tai-e 框架构建，通过**有界析取单通配字符串抽象域**与 **CHA + Tarjan SCC 参数化过程间摘要**，双向检验「代码读取的配置键空间」与「多环境配置文件提供的键空间」之间的一致性，输出可接入 CI/CD 与代码扫描平台的精确诊断报告。

---

## 1. 问题定义与研究动机

在现代 Java / Spring Boot 工程中，应用程序与外部配置文件（`.yml` / `.properties` / `.env`）之间存在一层**隐式字符串契约（Implicit Configuration Contract）**。由于配置键以无类型字符串形式散落在注解、框架 API、自定义包装器与多环境配置文件中，Java 编译器无法对其做引用完整性校验，由此引发四类典型线上隐患：

1. **缺键故障（Missing Key）**：代码读取 `payment.timeout` 且未声明默认值，而配置文件中实际编写的是 `payment.timeout-ms`，导致启动期注入失败或运行期返回 `null`。
2. **默认值掩盖拼写错误（Silent Fallback / Defaulted）**：代码编写 `@Value("${payment.retrycount:1}")`，配置文件中定义的是 `payment.retry-count: 3`。由于存在默认值 `:1`，拼写错误在编译期与启动期均静默通过，线上修改配置永远无法生效。
3. **配置腐化与死键（Dead Key）**：业务迭代删除代码后遗留废弃配置项，或运维误写键名（如 `legacy.gate-way`），造成配置膨胀与排障误导。
4. **多环境 Profile 漂移（Profile Drift）**：关键配置（如 `cache.ttl`）仅写入 `application-prod.yml` 而遗漏 `default` / `staging`，导致预发环境与生产环境行为分叉甚至在特定环境崩溃。

### 现有手段的局限性

| 工具 / 方法 | 能力范围 | 核心局限 |
|---|---|---|
| 朴素正则 / `grep` 脚本 | 匹配源码中的 `@Value` 与 `getProperty("...")` 字面量 | 无法展开 `@ConfigurationProperties` POJO 字段层级；无法追踪常量拼接、分支汇合与辅助方法封装；不支持 Spring Relaxed Binding |
| IDE 属性检查（如 IntelliJ） | 编辑器内提示未解析的 `@Value` 键 | 仅面向单点注解编辑辅助；不做反向死键证明；不做跨 Profile 漂移审计；难以作为轻量独立门禁嵌入 CI |
| Spring Configuration Processor | 编译期为 `@ConfigurationProperties` 生成 JSON 元数据 | 仅生成元数据而不执行契约校验；不覆盖命令式 `Environment` / `Binder` 与自定义配置封装类 |
| 运行时迁移器 / 启动探针 | 应用启动后拦截已访问属性 | 强依赖完整运行环境与外部中间件连接；未触发的代码分支无法覆盖 |

**`cfgcheck` 的设计目标**：在不启动应用的前提下，直接分析编译后的 JVM 字节码与配置文件，以形式化静态分析手段同时解决**正向缺键检查**、**反向死键证明**、**跨 Profile 漂移检测**与**动态计算键的诚实边界刻画**。

---

## 2. 形式化契约模型与可靠性边界

### 2.1 键空间与规范化等价关系

设配置键字母表为 $\Sigma$，Spring Boot 松散绑定（Relaxed Binding）定义了一个规范化映射 $\nu: \Sigma^* \to \Sigma^*$（将 `camelCase`、`snake_case`、`kebab-case` 统一折叠为小写点分 `kebab-case`，并建立环境变量风格 `UPPER_SNAKE_CASE` 的跨源等价关系 $\equiv_\nu$，例如 `myApp.fooBar` $\equiv_\nu$ `my-app.foo-bar` $\equiv_\nu$ `MY_APP_FOO_BAR`）。

- **配置侧有效键空间**：设目标审查 Profile 集合为 $P$。对任一 $p \in P$，经基础配置合并、`spring.config.import` 导入链展开及多文档 YAML 条件激活后，得到有效配置键集合：
  $$J(p) = K_{\text{base}} \cup \bigcup_{q \in \text{include}(p)} K_{\text{conf}}(q) \cup K_{\text{conf}}(p)$$
  全量配置键空间记为 $J_{\text{all}} = \bigcup_{p \in P} J(p)$，外部 `.env` 键集合记为 $K_{\text{env}}$。

- **代码侧静态抽取结果**：静态分析从字节码中抽取出一组配置读取点 $R = \{ r_1, \dots, r_m \}$。每个读取点 $r = \langle A_r, d_r, \kappa_r, \ell_r \rangle$ 包含：
  - $A_r$：抽象字符串值，其具体化 $\gamma(A_r) \subseteq \Sigma^*$ 过近似（Over-approximate）该读取点在运行时可能请求的所有配置键名；
  - $d_r \in \{\text{true}, \text{false}\}$：该读取点是否携带回退默认值（如 `${k:def}`、`getProperty(k, def)` 或 `@ConditionalOnProperty` 隐式条件开关）；
  - $\kappa_r$：读取来源类别（Spring 契约源 vs `System.getenv` / `System.getProperty` 等外部系统源）；
  - $\ell_r$：字节码到源码的精确位置与跨方法调用链轨迹。

### 2.2 五类诊断的严格定义

对所有参与 Spring 配置契约比对的读取点与配置键，定义五类正交或互补的诊断结论：

| 诊断类别 | 形式化判定条件 | 工程语义 |
|---|---|---|
| **`missing`（缺键）** | $A_r = \text{Const}(k) \land d_r = \text{false} \land \forall p \in P,\; \nexists k' \in J(p): k \equiv_\nu k'$ | 代码无默认值读取字面量键 $k$，且**所有**目标 Profile 均未提供该键 |
| **`defaulted`（缺键兜底）** | $A_r = \text{Const}(k) \land d_r = \text{true} \land \forall p \in P,\; \nexists k' \in J(p): k \equiv_\nu k'$ | 代码带默认值读取字面量键 $k$，所有目标 Profile 均未提供（可能为合理默认，也可能是拼写错误被默认值掩盖） |
| **`drift`（环境漂移）** | $|P| > 1 \land k \in J_{\text{all}} \land \emptyset \subsetneq \{p \in P \mid \exists k' \in J(p): k \equiv_\nu k'\} \subsetneq P$ | 配置键仅在**部分**目标 Profile 中定义而在其余 Profile 中缺失（若同时被无默认值代码读取，标记为高危运行期漂移） |
| **`dead`（死键）** | $k \in J_{\text{all}} \land \nexists r \in R_{\text{contract}}:\; \text{covers}(A_r, k)$ | 配置文件定义了键 $k$，但没有任何代码字面量或非 $\top$ 抽象模式读取它 |
| **`unknown`（动态键）** | $A_r \notin \text{Const}$ | 键名由运行期动态输入拼接（如 `feature.*`、`db.*.url` 或 $\top$），诚实报告模式范围而不伪造缺键告警 |

### 2.3 May / Must 非对称性与三档置信度（Soundness Asymmetry）

静态配置契约检查在理论上具有鲜明的**非对称可靠性结构**：
- **死键判定依赖 May-Read 过近似**：要证明配置键 $k$ 是死键，必须证明它**不可能**在任何路径被读取。若项目中存在退化到 $\top$（`*`）的极端动态读取点，该读取点理论上可能访问任意键，此时死键结论的置信度必须下调，但**不能因此吞掉所有死键告警**（否则单个动态读取就会令整仓死键检查失效）。
- **缺键判定不受无关动态读取干扰**：代码中另一处读取 `dynamic.*` 只会扩大“代码读了什么”，绝不会往 `application.yml` 里凭空写入配置。因此字面量读取 `@Value("${payment.timeout}")` 的缺键置信度不应被其他位置的动态读取污染，而只受**外部键源（如 `.env` 环境变量补偿）**或**自定义加载器**影响。

据此设计**逐条精细化三档置信度**：
- `definite`：字面量无默认值缺键（且 `.env` 无同名环境变量补偿）；或无任何 $\top$ / 同域不确定读取干扰的死键；或被无默认值代码直接读取的跨 Profile 漂移键。
- `likely`：带默认值的缺键（`defaulted`，若与现有配置键编辑距离 $\le 2$ 则高亮提示疑似拼写错误）；一般未读或有默认值兜底的 `drift`；或项目存在受限动态读取 / 自定义 `--api` 时的死键。
- `possible`：`unknown` 动态计算键；或在 `application*.yml` 中缺失但在 `.env` 中检测到等价 `UPPER_SNAKE_CASE` 环境变量提供的缺键；或存在全局 $\top$ 读取点时的死键。

---

## 3. 核心静态分析技术设计

### 3.1 字符串抽象域设计：有界析取 + 单通配格（`StrVal` & `AbstractStr`）

#### （1）基础单通配格 `StrVal`
为刻画配置键的前缀命名空间（`feature.*`）、后缀模式（`*.url`）与夹心模板（`db.*.url`），设计基础单通配抽象域：
$$\text{StrVal} = \bot \;\mid\; \text{Const}(c) \;\mid\; \text{Prefix}(p) \;\mid\; \text{Suffix}(s) \;\mid\; \text{Pattern}(p, s) \;\mid\; \top$$

其具体化函数 $\gamma: \text{StrVal} \to \mathcal{P}(\Sigma^*)$ 定义为：
- $\gamma(\bot) = \emptyset$，$\gamma(\top) = \Sigma^*$，$\gamma(\text{Const}(c)) = \{c\}$
- $\gamma(\text{Prefix}(p)) = \{ p \cdot w \mid w \in \Sigma^* \}$，$\gamma(\text{Suffix}(s)) = \{ w \cdot s \mid w \in \Sigma^* \}$
- $\gamma(\text{Pattern}(p, s)) = \{ p \cdot w \cdot s \mid w \in \Sigma^* \}$（要求前后缀在目标串中不重叠，即匹配串长度 $\ge |p| + |s|$；且满足规范化约简：$\text{Pattern}(p, \epsilon) = \text{Prefix}(p)$，$\text{Pattern}(\epsilon, s) = \text{Suffix}(s)$，$\text{Pattern}(\epsilon, \epsilon) = \top$）

**精确最小上界（LCP/LCS Join）**：
任意非 $\bot$、非 `Const` 元素均可统一表示为单通配形式 $\mathcal{W}(p, s)$。当两个抽象值在控制流汇合点合并（$\sqcup$）时：
- 对 $\mathcal{W}(p_1, s_1) \sqcup \mathcal{W}(p_2, s_2)$，取最长公共前缀 $p = \text{lcp}(p_1, p_2)$ 与最长公共后缀 $s = \text{lcs}(s_1, s_2)$，结果为 $\mathcal{W}(p, s)$；
- 对 $\text{Const}(c) \sqcup \mathcal{W}(p_2, s_2)$（以及 $\text{Const}(c_1) \sqcup \text{Const}(c_2)$），先取 $p = \text{lcp}(c, p_2)$，再在剥离公共前缀后的剩余串 $c[|p|..]$ 上取非重叠公共后缀 $s = \text{lcs}(c[|p|..], s_2)$，结果为 $\mathcal{W}(p, s)$。

**Galois 最优抽象拼接（Optimal Concat）**：
抽象拼接算子 $\text{concat}^\#(a, b) = \alpha(\gamma(a) \cdot \gamma(b))$ 在该域上有封闭精确解：
- 任一操作数为 $\bot$ 时结果为 $\bot$；$\text{Const}(c_1) +^\# \text{Const}(c_2) = \text{Const}(c_1 c_2)$；
- $\text{Const}(c) +^\# \mathcal{W}(p, s) = \mathcal{W}(c \cdot p, s)$；
- $\mathcal{W}(p, s) +^\# \text{Const}(c) = \mathcal{W}(p, s \cdot c)$（例如 $\text{Prefix}(\text{"db."}) +^\# \text{Const}(\text{".url"}) = \text{Pattern}(\text{"db."}, \text{".url"})$，$\top +^\# \text{Const}(\text{".url"}) = \text{Suffix}(\text{".url"})$）；
- $\mathcal{W}(p_1, s_1) +^\# \mathcal{W}(p_2, s_2) = \mathcal{W}(p_1, s_2)$（两段通配自动折叠中间段为单一通配，同时保留最外层已知前后缀，例如 `"db." + region + "." + replica + ".url"` 仍精确收敛为 `db.*.url`！）。

**有限升链终止性定理（Termination Guarantee）**：
由偏序关系 $\mathcal{W}(p_1, s_1) \sqsubset \mathcal{W}(p_2, s_2) \iff (p_2 \text{ 是 } p_1 \text{ 的前缀}) \land (s_2 \text{ 是 } s_1 \text{ 的后缀}) \land (|p_2| + |s_2| < |p_1| + |s_1|)$，任意严格递增链 $\bot \sqsubset \text{Const}(c) \sqsubset v_1 \sqsubset v_2 \dots$ 中非负整数度量 $\mu(v) = |p| + |s|$ 严格单调递减，升链高度不超过 $|c| + 3$。因此**无需人工截断步数，任意循环上的数据流不动点迭代必然在有限步内终止**。

#### （2）$K$-有界析取提升与参数符号模板 `AbstractStr`
在分支语句 `String k = isV2 ? "pay.v2.url" : "pay.v1.url"; env.getProperty(k);` 中，若直接用单通配格做汇合，两个有限字面量会过早折叠为 `pay.*.url`，丧失对两个具体字面量键的缺键检查能力。为此我们将抽象域提升为 **$K$-有界字面量集合 + 单通配退化 + 参数符号模板**（默认 $K = 4$）：
1. **有界字面量集合** $S \subseteq \Sigma^*$（$1 \le |S| \le K$）：在分支汇合与字符串拼接中精确保持至多 $K$ 个具体字面量候选；一旦 $|S| > K$（如循环累加）或与通配值汇合，立即通过上述 LCP/LCS $\sqcup$ 折叠为单个 `StrVal`（加宽算子 $\nabla$）；
2. **形式参数符号模板** $\mathcal{T}(i, p, s) = p \cdot \$i \cdot s$：在分析方法体时，第 $i$ 个形式参数绑定符号占位符 $\$i$。当方法内部执行 `"app." + param0 + ".timeout"` 时，抽象求值产出符号模板 $\mathcal{T}(0, \text{"app."}, \text{".timeout"})$，直接支撑下文的多态方法摘要。

### 3.2 过程内前向数据流分析（`IntraStringAnalysis`）

在 Tai-e IR 控制流图上执行标准前向数据流求解（未到达程序点初始化为 $\bot$，彻底避免循环回边被未初始化状态污染）：
- **常量与跨类静态字段解析**：处理 `StringLiteral`、变量拷贝、编译期 `ConstantValue` 属性，以及预先扫描各应用类 `<clinit>` 静态初始化块推导出的跨类 `static final` 常量字段；
- **JVM 字符串操作建模**：完整支持 Java 9+ `invokedynamic`（`StringConcatFactory.makeConcat` 与带 `\u0001`/`\u0002` 配方的 `makeConcatWithConstants`）、`String.concat`、`String.valueOf`、`String.format` / `String.formatted`（常量参数折叠与 `%s` 模式近似），以及 **`StringBuilder` / `StringBuffer` 构造、`append` 链式/非链式状态更新与 `toString`**。

### 3.3 基于 CHA 调用图与 Tarjan SCC 的过程间多态摘要（`InterSummaryEngine`）

业务工程普遍将配置访问封装在多层工具类或策略接口背后（如 `ConfigService.getRequired("timeout")` 内部拼接前缀后调用 `env.getProperty("pay." + key)`）。`cfgcheck` 构建两阶段过程间分析：
1. **CHA 调用图构建**：利用 Tai-e `ClassHierarchy` 对所有应用类方法中的调用点做类层次分发（Class Hierarchy Analysis），解析虚方法与接口多态目标；
2. **Tarjan 强连通分量（SCC）逆拓扑不动点求解**：将调用图分解为 SCC DAG，自底向上（同一递归 SCC 内迭代至不动点）为每个方法合成两类参数化多态摘要：
   - **返回值摘要（Return Summary）**：记录方法返回值与入参的关系（常量/模式或符号模板 $p \cdot \$i \cdot s$），使辅助拼键函数 `String key(String k) { return "app." + k; }` 在调用点无缝内联求值；
   - **读取点摘要（Read Summary）**：记录方法内部触发的配置读取模板 $\langle p \cdot \$i \cdot s,\; \text{defaultParamIdx} / \text{hasDefault},\; \text{kind} \rangle$。在调用点代入实参抽象值后，一行参数化摘要即可天然达到 **1-call-site（乃至 $k$-call-site 链式传递）上下文敏感**精度，同时每个方法体只需分析一次！

### 3.4 多源读取点抽取与配置空间解析

- **代码侧多源覆盖（`KeyExtractor`）**：
  - `@Value`：支持单字符串多占位符（`"http://${host}:${port:8080}"`）、**嵌套回退占位符递归拆解**（`"${app.new:${app.legacy:10}}"` 同时提取 `app.new` 与 `app.legacy`）、动态内嵌占位符模式化（`"${app.${region}.url}"` 精确建模为 `Pattern("app.", ".url")` 而非粗暴退化为 $\top$），覆盖字段、构造器、普通方法、参数及父类继承字段；
  - `@ConfigurationProperties`：覆盖类级、Record、`@Bean` 工厂方法及 `@EnableConfigurationProperties` 注册类，利用泛型签名递归展开**嵌套 POJO 类**、**`List<T>` / 数组（生成 `[*]` 索引通配）**与 **`Map<String, V>`（生成 `.*` 映射键通配）**；
  - `@ConditionalOnProperty`：解析 `prefix`、`name` / `value` 数组，按条件开关语义标记隐式回退；
  - 命令式 API：`Environment` 全系列读取方法、Spring Boot `Binder`（`bind` / `bindOrCreate` 结合 `ClassLiteral` / `Bindable.of` 自动展开目标绑定类）、外部源（`System.getProperty` / `System.getenv` / `Properties.getProperty`）及 CLI `--api Class.method` 自定义白名单。
- **配置侧完整解析（`ConfigLoader`）**：
  - 支持 `.properties`（含转义、Unicode、跨行续行及精确定义行号追踪）、`.yml` / `.yaml`（基于 `Yaml.loadAll` 支持 **`---` 多文档 YAML** 与 `spring.config.activate.on-profile` 条件文档分流、嵌套结构与列表 `k[0]` 展平）、`.env`；
  - 支持 **`spring.config.import` 导入链递归解析**（兼容 `optional:`、`classpath:`、`file:` 前缀与环路保护）。

---

## 4. 系统架构与工程模块

```mermaid
flowchart TD
    subgraph CodeSide["代码侧（JVM 字节码 + Tai-e 前端）"]
        WB["Main / Tai-e WorldBuilder"] --> CLINIT["静态常量预提取 (&lt;clinit&gt; / ConstantValue)"]
        CLINIT --> INTRA["IntraStringAnalysis (有界析取 + 单通配前向数据流)"]
        INTRA --> INTER["InterSummaryEngine (CHA 调用图 + Tarjan SCC 多态摘要)"]
        INTER --> KE["KeyExtractor (@Value / @ConfigurationProperties / @ConditionalOnProperty / Binder / Environment / --api)"]
    end

    subgraph ConfigSide["配置侧（多格式文件与环境拓扑）"]
        CL["ConfigLoader (.properties / 多文档 .yml / .env + 行号定位)"] --> IMP["spring.config.import 导入链 &amp; Profile 合并"]
    end

    KE --> MATCH["Checker + RelaxedNames (松散绑定 / 索引通配 / 非对称置信度 / 编辑距离纠错)"]
    IMP --> MATCH
    MATCH --> REP["Report (Text / JSON / SARIF 2.1.0 physicalLocation / 自包含 HTML 看板)"]
```

| 模块文件 | 核心职责 |
|---|---|
| `StrVal.java` | 单通配字符串格（$\bot$, `CONST`, `PREFIX`, `SUFFIX`, `PATTERN`, $\top$）、LCP/LCS `join`、Galois 最优 `concat`、模式规范化与索引通配匹配 |
| `AbstractStr.java` | $K$-有界字面量集合析取提升、超界自动加宽与形式参数符号模板 $p \cdot \$i \cdot s$ |
| `IntraStringAnalysis.java` | Tai-e IR 过程内前向数据流（静态字段、`invokedynamic`、`String.format`、`StringBuilder` 建模） |
| `InterSummaryEngine.java` | CHA 调用图构建、Tarjan SCC 逆拓扑不动点求解、返回值与读取点多态方法摘要 |
| `KeyExtractor.java` | Spring 三大配置注解（含嵌套 POJO / List / Map 泛型展开）、`Environment`、`Binder`、外部源与 `--api` 抽取 |
| `KeyRead.java` | 读取点模型、源码位置与跨方法调用链表示 |
| `RelaxedNames.java` | Spring Boot 松散绑定规范化、`UPPER_SNAKE_CASE` 跨源等价判定与数组下标归一化 |
| `ConfigLoader.java` | `.properties` / 多文档 YAML / `.env` 解析、`spring.config.import` 链解析、Profile 合并与键值来源行号记录 |
| `Checker.java` | 五类诊断分类、非对称三档置信度、`.env` 跨源关联降级与 Levenshtein 编辑距离近似键推荐 |
| `Report.java` | `text`、`json`、带源码与配置文件 `physicalLocation` 的 `sarif`（SARIF 2.1.0）、单文件交互式 `html` 报告 |
| `Main.java` | CLI 参数校验、分析编排、门禁退出码控制与临时目录自动回收 |
| `eval/DynamicOracle.java` | 运行时属性访问拦截器（记录真实运行期 $K_{\text{dyn}}$，用于静态分析精确率与召回率对照验证） |
| `eval/RegexBaseline.java` | 基于源码正则扫描的基线工具（用于量化抽象解释与过程间分析带来的检出增益） |

---

## 5. 与《软件分析技术》课程知识体系的映射

| 课程核心专题 | 在 `cfgcheck` 中的理论与工程落地 |
|---|---|
| 数据流分析框架（格、传递函数、Worklist） | 以 $\bot$ 为未到达初始态的前向数据流求解，精确处理分支汇合、`StringBuilder` 状态演化与循环回边 |
| 抽象解释、Galois 连接与终止性证明 | 构造单通配域上的最优拼接 $\alpha(\gamma(a)\cdot\gamma(b))$ 与 $K$-有界析取加宽 $\nabla$，通过长度度量 $\mu(v)=|p|+|s|$ 严格单调递减证明有限升链终止 |
| 过程间分析与调用图（CHA） | 基于类层次分析（CHA）解析接口/虚方法配置封装调用，利用参数符号模板 $p \cdot \$i \cdot s$ 以单次方法摘要达到调用点上下文敏感精度 |
| 过程间图算法加速（SCC 分解） | 基于 Tarjan 算法对调用图做强连通分量缩点与逆拓扑序调度，仅在递归环内迭代至不动点 |
| 可靠性（Soundness）与 May/Must 对偶 | 明确区分死键（依赖 May-Read 过近似）与缺键（不受无关动态读取干扰）的非对称可靠性边界，转化为三档可解释置信度 |

---

## 6. 验证与评测体系

项目内置三层可自动复现的验证与评测闭环（全部集成于 JUnit 自动化测试套件中）：

1. **代数性质与模块单元测试**：验证 `StrVal` 格运算的交换律、幂等律、单调性（$\gamma(a) \cup \gamma(b) \subseteq \gamma(a \sqcup b)$）、拼接可靠性（$\gamma(a)\cdot\gamma(b) \subseteq \gamma(a +^\# b)$），以及松散绑定、多文档 YAML、`spring.config.import`、编辑距离推荐与 SARIF 2.1.0 物理位置合规性。
2. **字节码端到端基准套件**：在真实 `javac` 编译字节码 + Tai-e `WorldBuilder` 全链路下，覆盖分支汇合、循环加宽、`StringBuilder`、跨类常量、CHA 接口多态包装器、递归调用、嵌套 POJO / `List` / `Map` `@ConfigurationProperties`、`@ConditionalOnProperty`、`Binder` 与嵌套回退 `@Value` 等完整场景。
3. **动态 Oracle 对照与正则基线消融实验**：
   - 使用 `DynamicOracle` 拦截基准应用在真实运行时的全部属性查询集合 $K_{\text{dyn}}$，验证静态提取集合 $K_{\text{code}}$ 相对运行时访问的召回率（Recall = 100%，零漏报真实读取）与精确率；
   - 与 `RegexBaseline`（朴素源码正则扫描）对比，量化 `@ConfigurationProperties` 泛型展开、抽象域模式推导与 CHA+SCC 过程间摘要在消除假死键误报与检出深层缺键上的显著提升。

---

## 7. 明确边界与非目标（Non-Goals）

为保持分析的高信噪比与确定性，以下能力明确划归边界之外：
- **配置值类型与业务语义校验**（如端口号越界、正则表达式合法性）；
- **全量任意 SpEL 表达式求值**（如 `@Value("#{systemProperties['x'] ?: T(Math).random()}")`）；
- **远程配置中心运行期拉取协议**（Nacos / Apollo / Consul 在线接口直连；本地导出的配置文件可通过 `--config` 传入）；
- **任意反射 `Method.invoke` 与自定义字节码增强框架的隐式键读取**。
