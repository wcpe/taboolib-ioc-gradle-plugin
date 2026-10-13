package top.wcpe.taboolib.ioc.gradle

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.io.TempDir
import top.wcpe.taboolib.ioc.gradle.analysis.AnalyzeTaboolibIocBeansTask
import top.wcpe.taboolib.ioc.gradle.analysis.BytecodeBeanIndexBuilder
import top.wcpe.taboolib.ioc.gradle.weaving.AopWeavePlanner
import top.wcpe.taboolib.ioc.gradle.weaving.AopWeaver
import top.wcpe.taboolib.ioc.gradle.weaving.ClassWeaveDecision
import top.wcpe.taboolib.ioc.gradle.weaving.WeaveOutcome
import top.wcpe.taboolib.ioc.gradle.weaving.WeavePlan
import top.wcpe.taboolib.ioc.gradle.weaving.WeavePlanJson
import top.wcpe.taboolib.ioc.gradle.weaving.WovenMethod

class AnalyzeTaboolibIocBeansTaskUnitTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun writesStructuredStaticDiagnosisReport() {
        val classesDir = StaticDiagnosisFixtureSources.compileJavaSources(tempDir.resolve("compiled"))
        val project = ProjectBuilder.builder()
            .withName("analysis-task")
            .withProjectDir(Files.createTempDirectory("analysis-task").toFile())
            .build()

        val task = project.tasks.create("analyzeTaboolibIocBeans", AnalyzeTaboolibIocBeansTask::class.java)
        val reportFile = tempDir.resolve("report.json").toFile()
        task.classDirectories.from(classesDir.toFile())
        task.sourceDirectories.from(tempDir.resolve("compiled/src").toFile())
        task.failOnError.set(false)
        task.failOnWarning.set(false)
        task.projectPropertiesInput.put("feature.enabled", "on")
        task.projectPath.set(project.path)
        task.reportFile.set(reportFile)

        task.generateReport()

        val report = reportFile.readText()
        assertContains(report, "beanIndex")
        assertContains(report, "injectionPointIndex")
        // 抑制与降级必须随报告落盘：否则「报告里为什么少了某条诊断」无从追溯。
        assertContains(report, "suppressedMissingInjections")
        assertContains(report, "sourceIndexDegradations")
        assertContains(report, "missing-bean")
        assertContains(report, "named-bean-not-found")
        assertContains(report, "named-bean-type-mismatch")
        assertContains(report, "multiple-primary-beans")
        assertContains(report, "multiple-candidates-unqualified")
        assertContains(report, "conditional-bean-only")
        assertContains(report, "runtime-manual-bean-only")
        assertContains(report, "component-scan-may-exclude")
        assertContains(report, "missing-inject-annotation")
        assertContains(report, "dependencyGenericType")
        assertContains(report, "conditions")
        assertContains(report, "sourcePath")
        assertContains(report, "sourceLine")
    }

    /**
     * §2.4 第 2 条（任务级）：把 `planTaboolibIocAop` 的产物接到诊断任务 `weavePlanFile` 后，
     * `weaving=true` 时 `aop-target-not-proxied` 必须被抑制（证明诊断确实在读计划，而非另做预测）。
     */
    @Test
    fun suppressesTargetNotProxiedWhenWeavePlanProvided() {
        val classesDir = StaticDiagnosisFixtureSources.compileAopWeavingSources(tempDir.resolve("weaving-plan"))
        val sourceDir = tempDir.resolve("weaving-plan/src")
        val index = BytecodeBeanIndexBuilder.build(listOf(classesDir), listOf(sourceDir))
        val advices = AopWeavePlanner.resolve(index.aspectIndex)
        val decisions = Files.walk(classesDir).use { stream ->
            stream
                .filter { Files.isRegularFile(it) && it.toString().endsWith(".class") }
                .map { file -> AopWeaver.plan(Files.readAllBytes(file), advices) }
                .filter { it != null }
                .map { it!! }
                .toList()
        }
        val planFile = tempDir.resolve("aop-weave-plan.json")
        WeavePlanJson.write(WeavePlan(adviceCount = advices.size, classes = decisions), planFile)

        val project = ProjectBuilder.builder()
            .withName("analysis-weaving-plan")
            .withProjectDir(Files.createTempDirectory("analysis-weaving-plan").toFile())
            .build()

        val task = project.tasks.create("analyzeTaboolibIocBeans", AnalyzeTaboolibIocBeansTask::class.java)
        task.classDirectories.from(classesDir.toFile())
        task.sourceDirectories.from(sourceDir.toFile())
        task.failOnError.set(false)
        task.failOnWarning.set(false)
        task.projectPath.set(project.path)
        task.weaving.set(true)
        task.weavePlanFile.set(planFile.toFile())
        val reportFile = tempDir.resolve("weaving-plan-report.json").toFile()
        task.reportFile.set(reportFile)

        task.generateReport()

        val report = reportFile.readText()
        assertFalse(
            report.contains("\"rule\": \"aop-target-not-proxied\""),
            "有计划时不应报 aop-target-not-proxied（诊断读计划事实）",
        )
    }

    /**
     * 残渣态（`WOVEN` + `alreadyWoven=true`）下，若计划无法确定织入了哪些方法（`wovenMethods` 为空，
     * 即哨兵情形），诊断必须**保守上报**，而不是把该类的全部命中通知一律当成已实现。
     *
     * 旧实现把 `realized` 整体替换为「该 bean 的全部命中通知」，等价于对该类无条件抑制：
     * 方法级 `@NoAspect`、父类声明而子类未覆写这类永远不会被织入的方法所命中的通知会被一起压掉；
     * 更严重的是源码未改时「第一次构建报、第二次不报」—— 结论随构建历史漂移。
     *
     * 夹具特意带上一个 `execution(*.*)` 全通配切点：`*` 在诊断侧无条件匹配，若允许它在
     * `forwarded` 为空（哨兵态）时短路，哨兵态仍会被整类抑制 —— 那条路径与精确方法名不同源，
     * 必须一并钉住。
     */
    @Test
    fun keepsTargetNotProxiedWhenResiduePlanCannotTellWhatWasWoven() {
        val classesDir = StaticDiagnosisFixtureSources.compileAopWeavingWildcardSources(tempDir.resolve("residue-plan"))
        val sourceDir = tempDir.resolve("residue-plan/src")
        val index = BytecodeBeanIndexBuilder.build(listOf(classesDir), listOf(sourceDir))
        val advices = AopWeavePlanner.resolve(index.aspectIndex)
        val decisions = Files.walk(classesDir).use { stream ->
            stream
                .filter { Files.isRegularFile(it) && it.toString().endsWith(".class") }
                .map { file -> AopWeaver.plan(Files.readAllBytes(file), advices) }
                .filter { it != null }
                .map { it!! }
                .map { decision ->
                    if (decision.outcome == WeaveOutcome.WOVEN) {
                        // 残渣态 + 计划无法确定方法清单：只有计划自报的方法名才允许当作已实现。
                        ClassWeaveDecision(
                            className = decision.className,
                            outcome = decision.outcome,
                            alreadyWoven = true,
                            wovenMethods = emptyList(),
                        )
                    } else {
                        decision
                    }
                }
                .toList()
        }
        val planFile = tempDir.resolve("aop-weave-plan-residue.json")
        WeavePlanJson.write(WeavePlan(adviceCount = advices.size, classes = decisions), planFile)

        val project = ProjectBuilder.builder()
            .withName("analysis-residue-plan")
            .withProjectDir(Files.createTempDirectory("analysis-residue-plan").toFile())
            .build()

        val task = project.tasks.create("analyzeTaboolibIocBeans", AnalyzeTaboolibIocBeansTask::class.java)
        task.classDirectories.from(classesDir.toFile())
        task.sourceDirectories.from(sourceDir.toFile())
        task.failOnError.set(false)
        task.failOnWarning.set(false)
        task.projectPath.set(project.path)
        task.weaving.set(true)
        task.weavePlanFile.set(planFile.toFile())
        val reportFile = tempDir.resolve("residue-plan-report.json").toFile()
        task.reportFile.set(reportFile)

        task.generateReport()

        val report = reportFile.readText()
        assertTrue(
            report.contains("\"rule\": \"aop-target-not-proxied\""),
            "残渣态下计划无法确定织入了什么时必须保守上报，不得整类抑制",
        )
        // 只断言「有这条规则」是不够的：旧写法允许 `*` 通配短路，而同类里往往还有别的精确切点
        // 通知仍会被报出，报告照样非空、测试照样绿。必须断言**通配通知本身**也在未实现清单里。
        assertTrue(
            report.contains("WildcardAspect#any"),
            "`*` 通配通知不得在 forwarded 为空（哨兵态）时被当作已实现",
        )
    }
    /**
     * `forwarded` **非空**时 `*` 通配同样不得计入已实现 —— 这是独立于哨兵态的另一条分支。
     *
     * `*` 匹配该类的每一个方法，而计划只转发了其中一部分。只要有一个被 `*` 命中的方法没被转发，
     * 这条通知就没有被完整实现：典型场景是本地残渣只转发过 save()，之后新增全通配切点，它还会
     * 命中从未转发过的 load()。旧写法在这里直接放行 `*`，于是新增切点永不补织、报告一片干净。
     */
    @Test
    fun keepsWildcardAdviceUnrealizedWhenResiduePlanForwardedOnlySomeMethods() {
        val classesDir = StaticDiagnosisFixtureSources
            .compileAopWeavingWildcardSources(tempDir.resolve("residue-partial"))
        val sourceDir = tempDir.resolve("residue-partial/src")
        val index = BytecodeBeanIndexBuilder.build(listOf(classesDir), listOf(sourceDir))
        val advices = AopWeavePlanner.resolve(index.aspectIndex)
        val decisions = Files.walk(classesDir).use { stream ->
            stream
                .filter { Files.isRegularFile(it) && it.toString().endsWith(".class") }
                .map { file -> AopWeaver.plan(Files.readAllBytes(file), advices) }
                .filter { it != null }
                .map { it!! }
                .map { decision ->
                    if (decision.outcome == WeaveOutcome.WOVEN) {
                        ClassWeaveDecision(
                            className = decision.className,
                            outcome = decision.outcome,
                            alreadyWoven = true,
                            wovenMethods = listOf(WovenMethod("forwardedOnly", "()V", emptyList())),
                        )
                    } else {
                        decision
                    }
                }
                .toList()
        }
        val planFile = tempDir.resolve("aop-weave-plan-residue-partial.json")
        WeavePlanJson.write(WeavePlan(adviceCount = advices.size, classes = decisions), planFile)

        val project = ProjectBuilder.builder()
            .withName("analysis-residue-partial")
            .withProjectDir(Files.createTempDirectory("analysis-residue-partial").toFile())
            .build()
        val task = project.tasks.create("analyzeTaboolibIocBeans", AnalyzeTaboolibIocBeansTask::class.java)
        task.classDirectories.from(classesDir.toFile())
        task.sourceDirectories.from(sourceDir.toFile())
        task.failOnError.set(false)
        task.failOnWarning.set(false)
        task.projectPath.set(project.path)
        task.weaving.set(true)
        task.weavePlanFile.set(planFile.toFile())
        val reportFile = tempDir.resolve("residue-partial-report.json").toFile()
        task.reportFile.set(reportFile)

        task.generateReport()

        assertTrue(
            reportFile.readText().contains("WildcardAspect#any"),
            "forwarded 非空时 `*` 仍会命中未转发的方法，不得计入已实现",
        )
    }


    /**
     * 任务层把 `limitedScanVisibility` 确实交给了引擎：**同一个输入**在开启该输入时，
     * 「因一个候选都没看见」而产生的 `missing-bean` 必须落盘为 `warning`。
     *
     * 场景照搬同目录夹具里既有的 `MissingBeanConsumer` 写法（`@Component` 的构造器注入了
     * 本模块内没有任何实现可赋值的接口），只是把跨模块缺失依赖单独摘出来编译：
     * 既有全量夹具里还含 `missing-inject-annotation` 这类**与可见性无关**的 ERROR，
     * 无法用 `errorCount == 0` 守住「降级只作用于此场景」。
     */
    @Test
    fun downgradesMissingBeanWhenLimitedScanVisibilityEnabled() {
        val fixtureRoot = tempDir.resolve("visibility-limited")
        val report = generateReportForCrossModuleMissingBean(fixtureRoot, limitedScanVisibility = true)

        val missingBeanSeverities = severitiesByRule(report).filter { it.second == "missing-bean" }
        assertEquals(
            listOf("warning"),
            missingBeanSeverities.map { it.first },
            "子模块的扫描根看不到其他模块的类，跨模块缺失依赖不成立，必须降级为 warning",
        )
        // 该诊断的依赖类型正是本模块内无实现的接口：确认夹具确实触发了目标场景。
        assertContains(report, "fixture.visibility.GhostService")
        assertContains(report, "\"errorCount\": 0")
        // 降级必须随报告留痕：否则「报告里为什么少了这条 error」无从追溯。
        assertContains(report, "\"visibilityDegradations\": [")
        assertContains(report, "fixture.visibility.GhostConsumer#constructor[0]")
        // 结构化标记必须同时落盘：否则想在报告里判断「这条 warning 是降级来的还是本来就有的」，
        // 只能反解上面那条拼接字符串，格式一改即失效。
        assertContains(report, "\"visibilityDegraded\": true")
    }

    /**
     * 对照组：**同一份输入**，不设置 `limitedScanVisibility`（按 `false` 处理）时必须仍落盘为
     * `error`，且 `visibilityDegradations` 为空。
     *
     * 这条证明降级只由该输入驱动，而不是把 `missing-bean` 规则整体改弱了——否则组装层的真实
     * 缺失依赖也会被静默放过。
     */
    @Test
    fun keepsMissingBeanAsErrorWhenLimitedScanVisibilityNotSet() {
        val fixtureRoot = tempDir.resolve("visibility-normal")
        val report = generateReportForCrossModuleMissingBean(fixtureRoot, limitedScanVisibility = null)

        val missingBeanSeverities = severitiesByRule(report).filter { it.second == "missing-bean" }
        assertEquals(
            listOf("error"),
            missingBeanSeverities.map { it.first },
            "未开启可见性受限时，缺失依赖是真实错误，必须保持 error 以拦截构建",
        )
        assertContains(report, "\"errorCount\": 1")
        assertContains(report, "\"visibilityDegradations\": []")
        // 对照组里不得出现降级标记：证明该字段真的由降级驱动，而不是恒为 true。
        assertContains(report, "\"visibilityDegraded\": false")
    }

    /**
     * 编译「本模块内的 `@Component` 注入了本模块内没有任何实现可赋值的接口」这一跨模块缺失依赖场景。
     *
     * 有意**只**放这一个场景：整份样例夹具里还夹带别的 ERROR（如 `missing-inject-annotation`），
     * 会把「降级后 errorCount 是否为 0」这条断言污染成假绿。
     */
    private fun compileCrossModuleMissingBeanFixture(rootDir: Path): Path {
        return DiagnosticRulesFixtureSources.compileJavaSources(
            rootDir,
            mapOf(
                "fixture/visibility/Component.java" to annotationSource("Component", "TYPE"),
                "fixture/visibility/GhostService.java" to """
                    package fixture.visibility;

                    interface GhostService {}
                """.trimIndent(),
                "fixture/visibility/GhostConsumer.java" to """
                    package fixture.visibility;

                    @Component
                    class GhostConsumer {
                        GhostConsumer(GhostService ghostService) {}
                    }
                """.trimIndent(),
            ),
        )
    }

    /**
     * 用该场景跑一次任务并返回报告文本。
     *
     * @param limitedScanVisibility `null` 表示**完全不设置**该输入（对照组的真实形态：
     *   非子模块工程由插件传 false，未应用插件时属性无值，两者都必须保持 ERROR）。
     */
    private fun generateReportForCrossModuleMissingBean(
        rootDir: Path,
        limitedScanVisibility: Boolean?,
    ): String {
        val classesDir = compileCrossModuleMissingBeanFixture(rootDir)
        val project = ProjectBuilder.builder()
            .withName("analysis-visibility")
            .withProjectDir(Files.createTempDirectory("analysis-visibility").toFile())
            .build()

        val task = project.tasks.create("analyzeTaboolibIocBeans", AnalyzeTaboolibIocBeansTask::class.java)
        task.classDirectories.from(classesDir.toFile())
        task.sourceDirectories.from(rootDir.resolve("src").toFile())
        task.failOnError.set(false)
        task.failOnWarning.set(false)
        task.projectPath.set(project.path)
        limitedScanVisibility?.let { task.limitedScanVisibility.set(it) }
        val reportFile = rootDir.resolve("report.json").toFile()
        task.reportFile.set(reportFile)

        task.generateReport()

        return reportFile.readText()
    }

    /**
     * 从报告 JSON 文本里按出现顺序取出每条诊断的 (severity, rule)。
     *
     * 报告是固定键序的对象数组（`severity` 紧邻 `rule`），因此按文本抽取足够精确，
     * 又不必为断言引入 JSON 解析依赖——与本文件其余「读报告文本断言」的写法一致。
     */
    private fun severitiesByRule(report: String): List<Pair<String, String>> =
        Regex("\"severity\": \"([a-z]+)\",\\s*\\n\\s*\"rule\": \"([^\"]+)\"")
            .findAll(report)
            .map { match -> match.groupValues[1] to match.groupValues[2] }
            .toList()

    /** 与夹具同款的注解源码：诊断按**简单名**识别注解，因此本地最小定义即可。 */
    private fun annotationSource(name: String, targets: String): String {
        val targetList = targets.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(", ") { "ElementType.$it" }
        return """
            package fixture.visibility;

            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;

            @Retention(RetentionPolicy.CLASS)
            @Target({$targetList})
            public @interface $name {
            }
        """.trimIndent()
    }

    @Test
    fun failsWhenErrorGateEnabled() {
        val classesDir = StaticDiagnosisFixtureSources.compileJavaSources(tempDir.resolve("error-gate"))
        val project = ProjectBuilder.builder()
            .withName("analysis-error-gate")
            .withProjectDir(Files.createTempDirectory("analysis-error-gate").toFile())
            .build()

        val task = project.tasks.create("analyzeTaboolibIocBeans", AnalyzeTaboolibIocBeansTask::class.java)
        task.classDirectories.from(classesDir.toFile())
        task.sourceDirectories.from(tempDir.resolve("error-gate/src").toFile())
        task.failOnError.set(true)
        task.failOnWarning.set(false)
        task.projectPropertiesInput.put("feature.enabled", "on")
        task.projectPath.set(project.path)
        task.reportFile.set(tempDir.resolve("error-gate-report.json").toFile())

        val error = assertFailsWith<Exception> {
            task.generateReport()
        }

        assertContains(error.message ?: "", "failOnError=true")
        assertContains(error.message ?: "", "问题明细已按 IDE 可识别格式输出到上方日志")
        assertContains(error.message ?: "", "MissingBeanConsumer#constructor[0]")
        assertContains(error.message ?: "", "missing-bean")
        assertContains(error.message ?: "", "MissingInjectComponentConsumer#componentService")
        assertContains(error.message ?: "", "missing-inject-annotation")
        assertContains(error.message ?: "", "source: Consumers.java")
    }

    @Test
    fun failsWhenWarningGateEnabled() {
        val classesDir = StaticDiagnosisFixtureSources.compileJavaSources(tempDir.resolve("warning-gate"))
        val project = ProjectBuilder.builder()
            .withName("analysis-warning-gate")
            .withProjectDir(Files.createTempDirectory("analysis-warning-gate").toFile())
            .build()

        val task = project.tasks.create("analyzeTaboolibIocBeans", AnalyzeTaboolibIocBeansTask::class.java)
        task.classDirectories.from(classesDir.toFile())
        task.sourceDirectories.from(tempDir.resolve("warning-gate/src").toFile())
        task.failOnError.set(false)
        task.failOnWarning.set(true)
        task.projectPropertiesInput.put("feature.enabled", "on")
        task.projectPath.set(project.path)
        task.reportFile.set(tempDir.resolve("warning-gate-report.json").toFile())

        val error = assertFailsWith<Exception> {
            task.generateReport()
        }

        assertContains(error.message ?: "", "failOnWarning=true")
        assertContains(error.message ?: "", "问题明细已按 IDE 可识别格式输出到上方日志")
        assertContains(error.message ?: "", "conditional-bean-only")
    }
}