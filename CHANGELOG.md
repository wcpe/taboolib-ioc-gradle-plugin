# 更新日志

本文件记录 `top.wcpe.taboolib.ioc` Gradle 插件的所有重要变更。

格式基于 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

## [0.2.2] - 2026-12-27

### 修复

- **兼容新的 TabooLib Gradle 插件 ID**：自动接管、依赖钩子、relocate 校验和诊断任务现在同时识别
  `top.wcpe.taboolib` 与旧的 `io.izzel.taboolib`。已补充两个 ID 的回归测试，避免已发布插件继续把新工程误判为未应用 TabooLib。

### 变更

- **保留 Bean 静态分析**：旧 ID 校验不再要求下游关闭 `verifyTaboolibIoc`，静态 Bean 分析与打包接管可以同时运行。
- **支持共享 TabooLib 框架的 IoC 隔离校验**：`sharedTabooLib=true` 时，IoC runtime 仍由每个消费者独立嵌入并 relocate，目标包不能占用 `taboolib.*` 框架命名空间，也不能与已有 IoC relocate 目标重复。

## [0.2.1] - 2026-10-23

### 修复

- **`analyzeTaboolibIocBeans` 因依赖类无法加载而中断构建**：解析注入点泛型元数据时会用
  `Class.forName` 加载依赖类，而 `ClassNotFoundException` **不是** `LinkageError` 的子类
  （两者互不相干），此前未被 `safelyResolveMetadata` 捕获，直接穿透导致整个任务失败、构建中断。
  真机可复现：reactor-core 的 `BoundedElasticThreadPerTaskScheduler$SchedulerTask` 只存在于
  多版本 JAR 的 `META-INF/versions/21/` 下，在 JVM 17 运行时用普通 `Class.forName` 根本看不到，
  于是构建在 `:analyzeTaboolibIocBeans` 阶段报 `ClassNotFoundException`。这类类只参与元数据比对，
  取不到时按「未知类型」回退即可，不应中断分析；现补上 `ClassNotFoundException` 捕获。

### 变更

- **发版工作流接入远端 Maven 发布**：`release.yml` 新增发布步骤，凭据经仓库密钥
  `WCPE_MAVEN_USERNAME` / `WCPE_MAVEN_PASSWORD` 注入为 Gradle 属性（构建脚本用 `findProperty`
  读取，**裸环境变量它看不到**，照写会静默回退成空串、以匿名凭据发布），并在缺失时显式报错中止。
  该步骤刻意排在产物校验**之后**：`maven-releases` 是不可变仓库，先发布再校验会让空壳 jar
  在校验失败前就被推上去，只能改版本号补救。
- **`mc-testkit` 0.8.0 → 0.15.0**：新版要求 JVM 17（旧版要求 21），本仓库构建与整套集成测试
  因此可在 JDK 17 下跑通。CI 仍同时安装 17 与 21 —— 21 用于覆盖更高版本的运行时兼容性，
  不是硬性要求。

## [0.2.0] - 2026-10-13

### 新增

- **`taboolib.ioc.manualBeans`：声明运行期手动注册的 Bean 类型**（逗号分隔的 FQCN）。
  `BeanContainer.registerBean(name, instance)` 是受支持的公开装配路径，典型场景是**需要外部参数、
  无法自动装配**的构件（例如平台实现需要 `Plugin` 实例，只能由插件壳显式构造后注册）。
  这类 Bean 在字节码里没有组件注解，静态扫描看不到，于是所有依赖它的注入点都会被误报
  `missing-bean`（ERROR，默认阻断构建）。与 `taboolib.ioc.knownScopes` 同一范式：
  静态无法推断的事实由使用方显式声明。声明的是**注入点上写的那个类型本身**
  （通常即被注入的接口 FQCN，而非实现类）。未声明时行为逐字不变。

### 修复

- **多模块（`taboolib.subproject = true`）下静态诊断假阳性阻断构建**：
  `analyzeTaboolibIocBeans` 此前完全不受 `subproject` 语义约束，而子模块的扫描根
  （本模块编译输出 + 本模块 classpath + 本模块 `taboo` 配置，后者为空）**天然看不到其他被一并打包的模块**。
  于是「只依赖中立契约、实现位于平台模块」这类完全合法的跨模块注入点，会被判为 `missing-bean`（ERROR）
  并中断子模块构建。现在该任务与 `verifyTaboolibIoc` / `taboolibIocDoctor` 的既有语义对齐：
  在 `subproject = true` 时，依赖可见性诊断会**按成因**降级为 WARNING 并在消息中说明原因，
  同时随报告落盘 `visibilityDegradations` 留痕；
  **结构性规则**（构造器不可解析、类型不可实例化、生命周期签名非法、重复 Bean 名、切点表达式非法等）
  **保持 ERROR** —— 它们只依赖本模块自身字节码，与跨模块可见性无关，在子模块依然必须拦截。
  诊断的权威判定留给能看到全部模块的组装层。

- **收窄多模块可见性降级的范围**：本版初版实现按**规则名**一刀切降级，只要规则命中就放过，
  于是「候选已在本地可见、纯本地即可判定」的真实错误也被一并降级，门禁在子模块形同虚设。
  现改为按**成因**降级，判据取自诊断自身携带的事实（不依赖消息文案），分两类：
  - **一个可赋值候选都没看见**（候选列表为空）→ 降级为 WARNING：候选完全可能整体位于其他模块，
    该结论本就不成立。适用无候选的 `missing-bean` 与无同名 Bean 的 `named-bean-not-found`；
  - **候选被扫到了、但条件判为不满足** → 同样降级：条件求值同样看不见扫描根之外
    （`@ConditionalOnClass` 走类索引 + 扫描 ClassLoader、`@ConditionalOnBean` 只看本模块 Bean 列表），
    目标类/Bean 位于其他模块时会被误判并连锁产出 `missing-bean`。该类诊断的候选**非空**，
    是单看候选是否为空会遗漏的一类，故在产出点显式记录成因（`candidatesDisabledByCondition`）；
  - **其余情形保持 ERROR**：泛型实参不匹配（运行期抛 `ClassCastException`，属硬错误，必须继续拦截）、
    限定名称对应的 Bean 类型不兼容（`named-bean-type-mismatch`，此时同名 Bean 已在本地，
    候选恒非空，因此**永远不会被降级**）、本地存在多个候选（重复 `@Primary` / 未限定多候选，属装配歧义）。

- **可见性降级摘要输出到构建日志**：降级此前只落在报告的 `visibilityDegradations` 字段里，
  用户只会看到 warnings 计数变了、构建不再拦截，却无从知道原因。现在构建日志会额外输出一行摘要
  （条数 + 原因 + 权威判定在组装层的提示）。降级会改变门禁行为，默认就该被看见。

- **修正 `taboolib.ioc.manualBeans` 的匹配语义**：原先按**原始字符串精确等值**匹配，
  用户按源码习惯写类型名（如嵌套类写 `com.x.Outer.Inner`）匹配不上字节码里的形态，
  声明会**静默失效** —— 不报错，用户只看到一条被归因到别处的 error，极难定位。
  现改为「类型名精确等值 + **两侧规范化**」，声明值与注入点类型先做同样的折叠再比较：
  嵌套类 `com.x.Outer.Inner` 与 `com.x.Outer$Inner` 都能命中（`$` 统一折成 `.`）、
  数组 `com.x.Foo` 与 `com.x.Foo[]` 都能命中（剥掉数组维度）、`com.x.Foo<T>` 能命中（剥掉泛型实参）、
  `com.x.Foo?` 能命中（剥掉可空标记），且大小写不敏感（避免仅大小写不同导致的静默失效）。
  同时明确边界：规范化不做类型层次推导，声明的必须是**注入点上写的那个类型本身**——
  注入点声明接口/父类型时写实现类不会命中。例外：**泛型实参不匹配**的 ERROR 不会被该声明放行，
  因为该声明的语法是纯 FQCN 列表、无法表达泛型实参，没有能力消除这份歧义，
  且该错误在运行期会抛 `ClassCastException`。

## [0.1.0] - 2026-10-06

### 新增

- **编译期 AOP 织入**：新增 `weaving(true)` 开关与 `planTaboolibIocAop` / `weaveTaboolibIocAop` 两个任务。
  被切点命中的 public 实例方法会被改写为转发到运行期入口，原方法体搬到同名的 `$ioc$original` 合成方法 ——
  于是**具体类（不实现接口）也能被切面命中**，且不再创建运行期代理。默认关闭。
- **织入计划**（`build/taboolib-ioc/aop-weave-plan.json`）：记录每个类的织入决策与真实被转发的方法名，
  是诊断侧抑制的唯一事实来源。

### 变更

- **`aop-target-not-proxied` 的抑制改为读织入计划事实**，不再由方法级谓词预测。结论因此**可复现**，
  不再随构建历史漂移。
- **织入失败一律中止构建**（切面索引构建失败同样中止）：此前只记 warn 后跳过，会导致「构建成功 +
  报告干净 + 运行期切面不生效」这种最难排查的组合。
- 仓库文档规范化：新增 MIT LICENSE 与分支/PR/提交规范，README 补齐配置项、诊断规则清单与排障。

### 修复

- 源码作用域扫描器改按掩码 + 花括号深度表定位：旧实现用「下一匹配行减一」推算类体边界，嵌套类
  识别不了，内层/匿名对象/伴生对象的同名字段初值会被算到外层字段头上，**让真实漏注入被静默抑制**。
- 源文件带 UTF-8 BOM 时整份文件丢包名，导致诊断的抑制全面失效、合法字段被误报为缺失注入。
- 残渣态下 `*` 通配被计入已实现，新增的通配切点永不补织且报告干净。
- 泛型父类型只取直接父类型，二层参数化层级被判「实参不一致」而误报（默认阻断构建）。
- 切点写父类型、Bean 是子类时全程静默。
- example 的插件仓库顺序导致 CI 验的是远端已发布插件而非本次构建产物。

## [0.0.11] - 2026-09-29

### 变更

- **静态诊断任务支持 Gradle build cache**：`analyzeTaboolibIocBeans` 此前被标记为不可缓存，clean 构建每次都要重新扫描全部依赖 jar。现已改为可缓存任务：
  - **报告中的源码路径改为相对源码根**（如 `fixture/Foo.java`）—— 这是缓存可复用的前提：绝对路径会随缓存条目一起被复用，指向构建机上的错误位置；
  - 本地实测：clean 构建时四个模块的分析任务全部 `FROM-CACHE`，整次 clean build 14.8s → 3s；
  - 注意：CI 若未配置 build cache 持久化（`gradle/actions/setup-gradle`），则不会获得该收益。

## [0.0.10] - 2026-09-29

### 变更

- **静态分析性能优化**：`analyzeTaboolibIocBeans` 在依赖较多的工程上耗时明显偏高，本次去掉三处可避免的开销，诊断结果不变：
  - **泛型层级按需解析**：此前对 classpath 上**全部**扫描到的类逐个 `Class.forName` 读取泛型父类型，其中绝大多数与 IoC 无关（实测某工程 19437 个类中 81% 来自两份内容等价的 NMS jar）。现在只预解析会被查询的 Bean 暴露类型，其余类型由 `TypeHierarchy` 在真正被查询时用扫描类加载器补齐并缓存。
  - **跨条目去重前置**：jar 先只读 zip 中央目录拿到条目名，按类名去重后再解压 —— 同一类名出现在多个扫描根时（如 NMS 的 mapped / universal 两份等价 jar），此前要把后一份整份解析后才由 `putIfAbsent` 丢弃。
  - **条目级并行扫描**：以「一个条目」为并行单元（jar 只打开一次），合并仍按原始顺序，保持「先出现优先」语义。注意：不要把全部类摊平后按类数分块，这会让同一个大 jar 被反复打开，实测反而比串行更慢。
- 实测（冷构建、配置缓存热态）：四个模块的 analyze 合计 23.0s → 13.4s，整次 clean build 19.4s → 14.8s。

## [0.0.9] - 2026-09-28

### 修复

- **Gradle 配置缓存兼容**：此前开启 `--configuration-cache` 时本插件会因任务状态不可序列化而报错（`org.gradle.configuration-cache.problems=fail` 下直接中断构建）。现在三个任务在执行阶段都不再访问 `Project` / resolver：
  - `analyzeTaboolibIocBeans`：工程路径改由配置阶段写入的 `@Input` 属性提供（原实现在 `@TaskAction` 中读取 `project.path`）；
  - `verifyTaboolibIoc`：由匿名 `DefaultTask` + 捕获 `Project` 的 `doLast` 闭包改为 `VerifyTaboolibIocTask`，校验所需的 relocate 快照（是否已应用 taboolib、期望与实际 relocate 目标）在配置阶段采集；
  - `taboolibIocDoctor`：改为 `TaboolibIocDoctorTask`，诊断文本在配置阶段生成、执行阶段只负责输出；
  - `PackagingBackend.verify` 的入参由 `Project` / resolver 改为只读快照 `BackendVerificationInput`。
- 新增配置缓存回归测试：完整 consumer 构建须在 `--configuration-cache --configuration-cache-problems=fail` 下成功，并存储与复用缓存条目。

## [0.0.8] - 2026-09-15

### 新增

- **编译期 AOP 织入（可选，默认关闭）**：新增 `taboolibIoc { weaving(true) }` 开关（等价项目属性 `taboolib.ioc.weaving=true`）与 `weaveTaboolibIocAop` 任务（挂在 `jar` / `assemble` / `build` / `taboolibMainTask` 之前）。开启后被切点命中的 public 实例方法在**构建期**被 ASM 改写为转发到 `AopWeavingRuntime`，原方法体搬到合成方法 `xxx$ioc$original`：
  - **具体类（不实现任何接口）也能被切面命中，且不创建任何代理**；
  - 织入后的类被加上 `WovenTarget` 标记接口（随字节码一并 relocate，天然 relocate 安全），运行期容器见到它即跳过代理，避免通知执行两次；
  - **运行期入口零反射**：woven 方法传入的 key（**方法名 + 描述符**）在**构建期**算好，运行期按表查缓存，不再每次调用反射解析方法或拼接字符串 —— 实测该缺陷会让真机稳态从 63.5 ns/op 劣化到 886 ns/op；
  - 幂等；不改写 `static` / `private` / `abstract` / `native` / 合成方法与构造器；带 `@NoAspect` 的类与方法跳过；
  - 只用 ASM（`asm` + `asm-tree`，**构建期依赖**，不进消费者插件 jar）。

## [0.0.7] - 2026-09-13

### 新增

- 静态诊断新增 AOP 规则组（5 条）：
  - `aop-target-not-proxied`：被通知的 Bean 未实现任何接口，JDK 动态代理无法包装（WARNING）；
  - `aop-factory-bean-interface-return`：`@Bean` 工厂方法声明返回接口类型且被切面命中，运行时按声明类型收集接口必为空（WARNING）；
  - `advice-signature-invalid`：通知签名非法（`@Around` 为 ERROR，`@AfterReturning` / `@AfterThrowing` 为 WARNING）；
  - `pointcut-target-not-found`：切点目标类/方法在扫描范围内不存在（WARNING）；
  - `aop-private-method-pointcut`：切点仅命中 private 方法（WARNING）。
- 新增 `aop-static-method-pointcut`：切点仅命中 static 方法时告警（WARNING）。

### 修复

- 修复 3 个 Kotlin 元数据缺陷（`$annotations` 载体被 `ACC_SYNTHETIC` 一刀切过滤、含 `$` 的嵌套类被整体跳过、`companion object` 注入点跨类不可见），静态规则召回率此前因之减半。
- 修复静态诊断引擎规则缺陷：`@Lazy` 断边判据改为「`lazy` 且依赖类型为接口」（此前完全忽略 `@Lazy`，对已断开的环误报 ERROR，而 `failOnError` 默认开启等于误阻断正确工程）；修正 Kotlin `typealias` 漏判；`duplicate-bean-name` 由 ERROR 降为 WARNING。
- 修复失效的测试门禁：`PaperServerPluginLoadTest` 此前 catch 掉 `UnexpectedBuildFailure` 后仅断言输出含 PASS，「服务端先打印 PASS、随后崩溃」的窄窗口仍判绿；现构建非零退出即判失败。
- 修复 verify 挂载（新增 `isTakeoverEffective` 守护，避免「插件在 taboolib 之后 apply」时误报阻断打包）、relocate 目标包判据（消除自 relocate 与父包收窄）、诊断采集 ClassLoader 遮蔽。

### 变更

- 补齐静态引擎与采集层测试：此前 3 个测试文件从未纳入 git（`git ls-files` 为空），引擎约 15 条规则名义上有测试、实际零门禁，现入库（`:test` 142 tests / 0 failures）。
- 依赖仓库顺序修正（阿里云 / wcpe 镜像前置于 `mavenLocal()`），修复 `~/.m2` 半落盘模块导致的 jacoco 工具链解析死锁。
- `io.izzel.taboolib` 插件统一至 `2.0.38-wcpe.1`，并将 wcpe maven-releases 前置。
- CI 提交触发即构建 + 测试（`build ciTest`），覆盖率门禁在同一 Gradle 调用中去重只运行一次。
- 构建 JVM 升至 JDK 21（嵌套 `GradleRunner` 构建需 JDK 21+ 才能解析 mc-testkit；插件本体仍以 Java 17 toolchain 编译）。
- E2E fixture 用 `taboo` 配置接入 harness-core，`PaperServerPluginLoadTest` 改判 mc-testkit 结果文件（`:runServer` → `:e2eSmoke`，判定真源为 `smoke.properties` 的 `status=PASS`）。

## [0.0.6] - 2026-05-28

### 新增

- 静态分析现在支持 `@Service`、`@Repository`、`@Controller`、`@Aspect` 注解，将其视为与 `@Component` 等价的 Bean 注解，与运行时 `ClassScanner.isComponent` 行为对齐。
- 新增 `StereotypeAnnotationsRegressionTest` 回归测试，确保上述注解被正确识别。

### 修复

- 修复 `analyzeTaboolibIocBeans` 任务在遇到 Groovy DSL 扩展对象（如 `TabooLibExtension`）时抛出 `NoClassDefFoundError: org/codehaus/groovy/runtime/FormatHelper` 的问题。现在会安全地捕获 `toString()` 异常并回退到类名。

## [0.0.5] - 2026-05-05

### 新增

- 新增编译时注入问题扫描规则，支持检测缺失 Bean、类型不兼容、多个 `@Primary` 等问题。
- 新增真实插件集成测试模块，覆盖 Groovy DSL 和 Kotlin DSL 两种消费方式。
- 补充 IoC 注入问题诊断规则测试用例。

### 变更

- 优化 CI 测试报告上传路径匹配规则。
- 添加全量测试与报告发布流程。

## [0.0.4] - 2026-04-13

### 修复

- 修复缺失外部类型导致静态扫描失败的问题。

### 变更

- 对齐官方依赖坐标并打通示例 CI 验证。

## [0.0.1] - 2026-04-02

### 新增

- 初始化 Taboolib IoC Gradle 插件工程。
- 自动向 `taboo` 配置注入 IoC 依赖。
- 自动推导目标包并追加 IoC relocate 规则。
- 支持本仓库联调时改用本地项目依赖。
- 预留 `StandaloneBackend` 扩展位，当前版本只实现 `TABOOLIB` 后端。
- 新增 `taboolibIocDoctor`、`verifyTaboolibIoc`、`analyzeTaboolibIocBeans` 诊断任务。
- 新增静态 Bean 诊断任务，支持缺失 Bean、类型不兼容、多个 `@Primary` 等错误检测。
- 接入静态诊断质量门，`analysisFailOnError` 默认开启，`analysisFailOnWarning` 默认关闭。
- 支持泛型注入匹配，降低原始类型导致的误报。
- 支持 Kotlin `typealias` 索引。
- 支持 `ConditionalOnProperty`、`ConditionalOnClass`、`ConditionalOnMissingClass`、`ConditionalOnBean`、`ConditionalOnMissingBean` 的静态启停判断。
- 集成 Gradle Problems API，结构化问题信息可在 IDEA 中查看。
- 完善发布流程，支持 `publishToMavenLocal`、远端 Maven 仓库和 Plugin Portal。
- 启用覆盖率质量门（行覆盖率 ≥ 75%，分支覆盖率 ≥ 55%）。
- 新增 Groovy DSL 和 Kotlin DSL 示例工程。
- 新增 CI 工作流，覆盖根工程测试与 example 联调校验。
