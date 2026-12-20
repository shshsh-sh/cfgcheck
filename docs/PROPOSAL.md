# 配置契约检查器（Config Contract Checker）——项目提案

> **一句话**：给定一个 Java 仓库（代码 + 配置文件），自动找出「代码读的键 / 配置提供的键 / 代码声明的需求」三者之间的对不上，输出可进 CI 的报告。

状态：**选题已定（Java + 配置契约检查）**，本文件用于确认范围与方法。工具名暂用 `cfgcheck`。

---

## 1. 背景：配置键是字符串，编译器管不着

Java 项目的配置是**字符串**：代码里 `"payment.timeout"`，配置里 `payment.timeout`，两边靠人对齐。写错了不会有编译错误，运行时静默落到默认值或 `null`。四个真实场景：

```yaml
# application.yml
payment:
  timeout: 3000
  retry-count: 3
```

```java
@Value("${payment.timeout}")        int timeout;   // ✅
@Value("${payment.retrycount:1}")   int retry;     // ❌ 配置里是 retry-count，这里是 retrycount
                                                   //    → 永远走默认值 1
```

1. **死键**：配了 `payment.gate-way` 但代码没人读（读的是 `gateway`）→ 运维改了不生效
2. **缺键**：代码读 `db.pool.size`，配置里没有 → 靠默认值掩盖，环境间行为不一致
3. **Profile 漂移**：`cache.ttl` 只在 `application-prod.yml` 里 → staging 与线上不同
4. **计算键**：`getProperty("feature." + name)` → 静态工具不能简单说 `feature.*` 没人读

### 现有工具的覆盖与空白

| 手段 | 做了什么 | 差在哪 |
|---|---|---|
| IDE（IntelliJ）的 unresolved property 检查 | `@Value` / `@ConfigurationProperties` 的缺键提示 | 只覆盖注解式；不做死键；不进 CI |
| Spring Boot metadata processor | 生成配置元数据给 IDE | 生成元数据 ≠ 检查 |
| `spring-boot-properties-migrator` | 运行时提示废弃键 | 需要应用能启动 |
| SpotBugs / SonarQube | 通用缺陷检查 | 没有配置键引用完整性规则 |

**空白点**：跨框架、双向（缺键 + 死键）、按 profile 查漂移、对计算键诚实标注、仓库级覆盖率、能进 CI。

---

## 2. 目标（Scope）

### 做什么

- 诊断**五类问题**：缺键 / 缺键但有默认 / 死键 / profile 漂移 / 无法判定
- 输出仓库级**覆盖率报告**
- 输出 **SARIF**（GitHub Code Scanning / GitLab 可直接读）+ CLI 退出码
- 在 3~5 个真实 Spring Boot 项目上跑通，并做**动态 oracle** 验证精度

### 不做什么（明确写进"未来工作"）

- 配置值的类型校验（`server.port: abc`）
- 自动修复 / 自动补配置
- 配置中心协议对接（Nacos / Apollo / K8s ConfigMap）
- 反射 / SPI 读取建模
- 跨仓库的键共享分析

---

## 3. 五类诊断的精确定义

设：

- `K_code` = 代码里读取的键（字面量 + 模式，如 `feature.*`）
- `K_conf(p)` = profile `p` 下所有配置文件的键集合
- `J(p) = K_conf(base) ∪ K_conf(p)` = 该 profile 的有效键集合

| 类别 | 定义 | 例子 |
|---|---|---|
| **缺键 missing** | `k ∈ K_code` 为字面量，`k ∉ J(p)`，且代码无默认值 | 读 `payment.timeout`，配置里没有 |
| **缺键有默认 defaulted** | 同上，但代码写了 `:默认值` | `@Value("${k:1}")` |
| **死键 dead** | `k ∈ J(p)`，且没有任何字面量或模式读取它 | `payment.gate-way` 无人读 |
| **漂移 drift** | `k` 只在部分 profile 里 | `cache.ttl` 只在 prod |
| **无法判定 unknown** | 键是动态算出来的 | `"feature." + name`、`${app.${region}.timeout}` |

置信度三档：

| 置信度 | 条件 |
|---|---|
| `definite` | 字面量、无默认值、无通配覆盖、项目里没有 unknown 读取 |
| `likely` | 有默认值，或存在同前缀通配，或项目里有 unknown |
| `possible` | 涉及反射 / 自定义 loader / 外部键源 |

---

## 4. 方法

### 4.1 总体流程

```
┌──────────────────────────┐        ┌───────────────────────────┐
│ 代码侧（Java）            │        │ 配置侧                     │
│ 读取点提取（注解/API/白名单）│      │ properties / yml / .env    │
│ 常量传播 + 字符串抽象域    │        │ profile 合并 / import 链   │
│        ↓                 │        │        ↓                  │
│ K_code = 字面量 ∪ 模式    │        │ K_conf(p)（每个 profile）  │
└───────────┬──────────────┘        └─────────────┬─────────────┘
            └──────────────┬────────────────────────┘
                           ▼
        绑定匹配（relaxed binding 规范化 + 模式匹配 + 默认值）
                           ▼
        分类：missing / dead / drift / unknown + 置信度
                           ▼
                 报告：JSON / SARIF / HTML 覆盖率
```

### 4.2 代码侧：把键挖出来

**来源层次**

| 层次 | 内容 |
|---|---|
| 注解 | `@Value("${k:def}")`、`@ConfigurationProperties(prefix)`、`@ConditionalOnProperty` |
| API | `Environment.getProperty/getRequiredProperty`、`System.getProperty/getenv`、`Properties.getProperty`、`Binder` |
| 自定义 | 签名白名单（如 `Config.get(String)`），可手工登记 |

**值分析三级**：字面量（约 80%）→ 常量传播（`static final`、`PREFIX + ".timeout"`、复用时 Tai-e 的 `InterConstantPropagation`）→ 字符串抽象域（自己实现，约 150 行）。

**字符串抽象域**（本项目的核心设计）：

```
StrVal = ⊥ | Literal(s) | Prefix(p) | Suffix(s) | Pattern(p, s) | ⊤
```

- `γ(Prefix(p)) = { p·w }`；`γ(⊤) = Σ*`
- join：`Literal("a") ⊔ Prefix("a") = Prefix("a")`；`Prefix("a") ⊔ Prefix("b") = ⊤`
- concat：`Prefix(p) + Literal(b) = Prefix(p·b)`
- **终止性**：限制通配段数（最多 1 个 `*`）→ 有限高度；否则超长就加宽到 `⊤`

### 4.3 配置侧：展开键空间

- 格式：`.properties`、`.yml`（嵌套展平、列表 `k[0]`）、`.env`
- Profile 合并：`application.yml` ∪ `application-{p}.yml` ∪ `spring.config.import` 链
- 外部键源（环境变量 / 配置中心 / `-D`）：标记为"外部提供"，不算缺键，相关死键降级

### 4.4 匹配

1. **relaxed binding 规范化**：`my-app.foo-bar` ≡ `myApp.fooBar` ≡ `MY_APP_FOO_BAR`（统一成 kebab-case 小写）
2. **模式匹配**：`feature.*` 覆盖 `feature.a`，但不覆盖 `feature` 本身
3. **默认值识别**：`@Value("${k:1}")`、`getProperty("k","1")` → `defaulted`
4. **外部源与 unknown**：降级为 `possible`

### 4.5 输出示例

```
[missing][definite] PaymentConfig.java:42
  read    payment.timeout
  证据    @Value("${payment.timeout}")
  配置    application.yml 有 payment.timeout-ms；application-prod.yml 无
  建议    改为 ${payment.timeout-ms}，或在配置中补 payment.timeout
```

汇总：

```
配置键 187：被读 121 (64.7%) | 死键 39 | 缺键 4 | 默认值兜住 11 | 仅部分 profile 12 | 无法判定 23
```

---

## 5. 系统设计与实现

| 模块 | 职责 | 规模（行） |
|---|---|---|
| `ConfigKeyAnalysis` | 入口，遍历应用类，调度各模块 | ~100 |
| `KeyExtractor` | 注解 / API / 白名单 → 读取点 | ~300 |
| `StringPattern` | 字符串抽象域与求值 | ~200 |
| `ConfigFileParser` | properties / yml / .env → 展平键 | ~250 |
| `ProfileResolver` | profile 合并、import 链 | ~100 |
| `Matcher` | relaxed binding + 模式 + 置信度 | ~200 |
| `Report` | JSON / SARIF / HTML | ~200 |

合计约 **1300~1500 行**。

复用 Tai-e：`InterConstantPropagation`（常量传播）、IR 与符号解析（`JClass`/`JMethod`/`FieldRef`）、方法调用图（CHA）。与 lab 的 A2/A4 共享"从入口出发做过程间分析"的骨架。

---

## 6. 对应课程知识点

| 讲次 | 知识点 | 在本项目中的体现 |
|---|---|---|
| 3/4 | 数据流分析框架（格、传递函数、worklist） | 变量 → `StrVal` 的前向 may 分析 |
| 5 | 抽象解释、α/γ、加宽 | `StrVal` 域设计与终止性处理 |
| 7 | 过程间分析 | 配置包装器的方法摘要；1-call-site 上下文敏感对比 |
| 8 | 过程间加速 | 摘要复用、按需分析、SCC 不动点 |
| 11 | SSA / 稀疏分析 | def-use 稀疏传播（与稠密版本做对比实验） |
| 2 | PL 基础 | 注解常量、import 解析、字段展开 |
| 6 | 多角度理解 | 死键要求"证明没读"，即 soundness 边界 |

未使用（报告里明确说明）：指针分析、SAT/SMT、符号执行、资源分析、关系域、程序合成。

---

## 7. 评测方案

1. **手工基准**：25~30 个样例，覆盖五类问题 × 正反例 × 精度陷阱（解构、拼接、嵌套占位符、通配、多 profile）
2. **真实项目**：3~5 个 Spring Boot 项目，覆盖不同配置风格
3. **动态 oracle**（核心亮点）：用 `EnvironmentPostProcessor` / 自定义 `PropertySource` 记录应用启动 + 测试期间所有 `getProperty` 调用，得到 `K_dyn`：
   - 静态 `K_code` vs 动态 `K_dyn` → 提取的召回率 / 精确率
   - 动态读到但配置没有 → 真实缺键
   - 配置有、动态没读、静态也没读 → 真实死键
4. **基线对比**：grep 注解 + 正则的朴素脚本，比"多找出多少死键 / 漂移"
5. **指标**：precision / recall、发现数、分析耗时

---

## 8. 里程碑

| 周 | 交付物 |
|---|---|
| 1 | 字面量提取（`@Value` / `getProperty` / `getenv`）+ properties/yml 解析 + 精确匹配 → 能出缺键 / 死键 |
| 2 | 常量传播 + 字符串抽象域 + relaxed binding + profile 合并 |
| 3 | 动态 oracle 对照 + 误报治理（白名单、外部键源、unknown 降级）+ SARIF |
| 4 | HTML 覆盖率报告 + 真实项目评测 + 报告与演示 |

---

## 9. 风险与边界

| 风险 | 对策 |
|---|---|
| 创新性被质疑（IDE 已有类似检查） | 差异化落在死键、漂移、计算键、跨框架、CI |
| 技术深度偏浅 | 深度放在字符串抽象域 + 过程间摘要 + 动态 oracle 对照 |
| 框架魔法导致误报 | 白名单 + 外部键源 + 按置信度分级，并显式列出未覆盖项 |
| 配置格式太多 | 只做 properties / yml / env，其余报"未解析" |

---

## 10. 待你确认的三点

1. **主目标**：Spring Boot 项目为主，同时覆盖纯 JDK 的 `System.getProperty/getenv`？（建议都要）
2. **动态 oracle 实验**是否做？（约多花 3~4 天，但评测说服力明显更强；建议做）
3. **多模块聚合**要不要支持？（建议先做单模块，留接口）

确认后我可以按这份提案拆出 lab 风格的 skeleton（目录、类、方法签名 + TODO）。
