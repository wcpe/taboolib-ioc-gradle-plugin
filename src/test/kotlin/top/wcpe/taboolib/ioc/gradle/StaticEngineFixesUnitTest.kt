package top.wcpe.taboolib.ioc.gradle

import java.nio.file.Files
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.DisplayName
import org.objectweb.asm.Opcodes
import top.wcpe.taboolib.ioc.gradle.analysis.AspectAdviceDefinition
import top.wcpe.taboolib.ioc.gradle.analysis.AspectDefinition
import top.wcpe.taboolib.ioc.gradle.analysis.BeanDefinition
import top.wcpe.taboolib.ioc.gradle.analysis.BeanKind
import top.wcpe.taboolib.ioc.gradle.analysis.BytecodeAnalysisIndex
import top.wcpe.taboolib.ioc.gradle.analysis.BytecodeBeanIndexBuilder
import top.wcpe.taboolib.ioc.gradle.analysis.ClassIndexEntry
import top.wcpe.taboolib.ioc.gradle.analysis.CollectedMethodInfo
import top.wcpe.taboolib.ioc.gradle.analysis.ConstructorMetadata
import top.wcpe.taboolib.ioc.gradle.analysis.ConditionDescriptor
import top.wcpe.taboolib.ioc.gradle.analysis.CycleDependencyDetector
import top.wcpe.taboolib.ioc.gradle.analysis.DiagnosticSeverity
import top.wcpe.taboolib.ioc.gradle.analysis.FieldInfo
import top.wcpe.taboolib.ioc.gradle.analysis.InjectionPointDefinition
import top.wcpe.taboolib.ioc.gradle.analysis.InjectionPointKind
import top.wcpe.taboolib.ioc.gradle.analysis.StaticAnalysisReport
import top.wcpe.taboolib.ioc.gradle.analysis.StaticDiagnosisEngine
import top.wcpe.taboolib.ioc.gradle.analysis.TypeAliasDefinition

/**
 * E6 静态引擎修复批次的回归测试（K6 / K25 / K23 / K21 / C-P2-05 / B-P1-04 / B-P1-10）。
 *
 * 每一条都对应一个「本应为红」的真实缺陷：先构造能触发缺陷的输入，再断言修复后的行为。
 */
class StaticEngineFixesUnitTest {

    // ==================== K6：@Lazy 断边（P0） ====================

    /**
     * fixture ①：接口类型 @Lazy 环 → 运行时由 LazyProxyFactory 代理断开，
     * 静态侧必须**不报 ERROR**（降级为 WARNING）。
     */
    @Test
    fun lazyInterfaceCycleIsNotBlockingError() {
        val beans = listOf(
            bean("a", "com.example.A"),
            bean("b", "com.example.B"),
        )
        val injections = listOf(
            injection("com.example.A", "b", "com.example.B", lazy = true),
            injection("com.example.B", "a", "com.example.A", lazy = false),
        )
        // classIndex 判定 B 是接口
        val classIndex = listOf(
            classEntry("com.example.A", isInterface = false),
            classEntry("com.example.B", isInterface = true),
        )

        val cycles = CycleDependencyDetector.detectCycles(beans, injections, classIndex)
        assertEquals(1, cycles.size, "接口 @Lazy 环仍应被检测到（只是不阻断）")
        assertTrue(cycles.single().resolvable, "接口 @Lazy 断开的环应标记为可解析")

        val report = StaticDiagnosisEngine.analyze(":test", index(beans, injections, classIndex))
        val cycleDiags = report.diagnostics.filter { it.rule == "circular-dependency-detected" }
        assertEquals(1, cycleDiags.size)
        assertFalse(
            cycleDiags.any { it.severity == DiagnosticSeverity.ERROR },
            "接口 @Lazy 已断开的环不得触发 ERROR（否则 failOnError 会误阻断正确工程）",
        )
    }

    /**
     * fixture ②：**非接口**类型 @Lazy 环 → 运行时 warning + 回退立即注入，环并未断开，
     * 静态侧必须**仍报 ERROR**（陷阱 1：不能只判 ip.lazy）。
     *
     * 这里用 prototype 作用域（非 singleton）使得早期暴露无法解析，强制暴露真实强度：
     * 若静态只按 ip.lazy 过滤，该真环会被漏报。
     */
    @Test
    fun lazyConcreteClassCycleStillBlocks() {
        val beans = listOf(
            bean("a", "com.example.A", scope = "prototype"),
            bean("b", "com.example.B", scope = "prototype"),
        )
        val injections = listOf(
            injection("com.example.A", "b", "com.example.B", lazy = true),
            injection("com.example.B", "a", "com.example.A", lazy = false),
        )
        // 两者都是具体类，@Lazy 无法创建代理 → 环未断开
        val classIndex = listOf(
            classEntry("com.example.A", isInterface = false),
            classEntry("com.example.B", isInterface = false),
        )

        val cycles = CycleDependencyDetector.detectCycles(beans, injections, classIndex)
        assertEquals(1, cycles.size, "非接口 @Lazy 环仍必须被检测到（不得被过滤掉）")
        assertFalse(cycles.single().resolvable, "非接口 @Lazy 回退立即注入，环不可解析")

        val report = StaticDiagnosisEngine.analyze(":test", index(beans, injections, classIndex))
        val cycleDiags = report.diagnostics.filter { it.rule == "circular-dependency-detected" }
        assertEquals(1, cycleDiags.size)
        assertEquals(
            DiagnosticSeverity.ERROR,
            cycleDiags.single().severity,
            "非接口 @Lazy 未断开真环，必须保持 ERROR —— 否则引入漏报",
        )
    }

    /**
     * fixture ③：@Lazy(false) 环 → 语义是「不延迟」，采集层必须读出 value=false（陷阱 2），
     * 静态侧必须**仍报**（不得被当延迟边过滤掉）。
     *
     * 这里直接用采集层产物语义（ip.lazy=false）验证；`lazyFlag` 读 value 的行为由
     * `collectsLazyFlagFromAnnotationValue` 编译夹具测试覆盖。
     */
    @Test
    fun lazyFalseCycleStillBlocks() {
        val beans = listOf(
            bean("a", "com.example.A", scope = "prototype"),
            bean("b", "com.example.B", scope = "prototype"),
        )
        val injections = listOf(
            injection("com.example.A", "b", "com.example.B", lazy = false),
            injection("com.example.B", "a", "com.example.A", lazy = false),
        )
        val classIndex = listOf(
            classEntry("com.example.B", isInterface = true),
        )

        val cycles = CycleDependencyDetector.detectCycles(beans, injections, classIndex)
        assertEquals(1, cycles.size, "@Lazy(false) 环不得因误判为延迟而漏报")
        assertFalse(cycles.single().resolvable, "@Lazy(false) 等价于不延迟，环不可解析")

        val report = StaticDiagnosisEngine.analyze(":test", index(beans, injections, classIndex))
        val cycleDiags = report.diagnostics.filter { it.rule == "circular-dependency-detected" }
        assertEquals(1, cycleDiags.size)
        assertEquals(DiagnosticSeverity.ERROR, cycleDiags.single().severity)
    }

    /** 陷阱 2：采集层必须读 @Lazy 的 value 属性，而非只判注解存在（@Lazy(false) 不延迟）。 */
    @Test
    fun collectsLazyFlagFromAnnotationValue() {
        val classesDir = StaticEngineFixtureCompiler.compileLazyFixtures(tempDirPath())
        val index = top.wcpe.taboolib.ioc.gradle.analysis.BytecodeBeanIndexBuilder.build(listOf(classesDir))

        val lazyTrue = index.injectionPointIndex.single {
            it.ownerClassName == "fixture.lazy.LazyTrueHolder" && it.declarationName == "dep"
        }
        assertTrue(lazyTrue.lazy, "@Lazy（默认 value=true）应采集为 lazy=true")

        val lazyFalse = index.injectionPointIndex.single {
            it.ownerClassName == "fixture.lazy.LazyFalseHolder" && it.declarationName == "dep"
        }
        assertFalse(lazyFalse.lazy, "@Lazy(false) 语义为不延迟，必须采集为 lazy=false（不是仅判注解存在）")

        val lazyConstructor = index.injectionPointIndex.single {
            it.ownerClassName == "fixture.lazy.LazyCtorHolder" && it.kind == InjectionPointKind.CONSTRUCTOR_PARAMETER
        }
        assertTrue(lazyConstructor.lazy, "构造器参数上的 @Lazy 也应被采集")
    }

    // ==================== K25：static 切点（P1） ====================

    @Test
    fun flagsStaticOnlyMethodPointcut() {
        val report = StaticDiagnosisEngine.analyze(
            ":test",
            BytecodeAnalysisIndex(
                classIndex = listOf(
                    classEntry(
                        "com.example.StaticWorker",
                        isInterface = false,
                        methods = listOf(CollectedMethodInfo("ping", access = Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC)),
                    ),
                ),
                beanIndex = listOf(bean("staticWorker", "com.example.StaticWorker")),
                injectionPointIndex = emptyList(),
                missingInjectCandidateIndex = emptyList(),
                componentBeanTypes = emptyList(),
                componentScans = emptyList(),
                aspectIndex = listOf(
                    AspectDefinition(
                        aspectClassName = "com.example.LogAspect",
                        packageName = "com.example",
                        sourceFile = null,
                        pointcutMethods = emptyMap(),
                        advices = listOf(
                            AspectAdviceDefinition("Before", "onPing", "execution(com.example.StaticWorker.ping)"),
                        ),
                    ),
                ),
            ),
        )
        val staticDiags = report.diagnostics.filter { it.rule == "aop-static-method-pointcut" }
        assertEquals(1, staticDiags.size, "只匹配 static 方法的切点应告警（JDK 代理永不进入 handler）")
        assertEquals(DiagnosticSeverity.WARNING, staticDiags.single().severity)
    }

    @Test
    fun doesNotFlagInstanceMethodPointcut() {
        val report = StaticDiagnosisEngine.analyze(
            ":test",
            BytecodeAnalysisIndex(
                classIndex = listOf(
                    classEntry(
                        "com.example.InstanceWorker",
                        isInterface = false,
                        methods = listOf(CollectedMethodInfo("ping", access = Opcodes.ACC_PUBLIC)),
                    ),
                ),
                beanIndex = listOf(bean("instanceWorker", "com.example.InstanceWorker")),
                injectionPointIndex = emptyList(),
                missingInjectCandidateIndex = emptyList(),
                componentBeanTypes = emptyList(),
                componentScans = emptyList(),
                aspectIndex = listOf(
                    AspectDefinition(
                        aspectClassName = "com.example.LogAspect",
                        packageName = "com.example",
                        sourceFile = null,
                        pointcutMethods = emptyMap(),
                        advices = listOf(
                            AspectAdviceDefinition("Before", "onPing", "execution(com.example.InstanceWorker.ping)"),
                        ),
                    ),
                ),
            ),
        )
        assertTrue(
            report.diagnostics.none { it.rule == "aop-static-method-pointcut" },
            "命中实例方法的切点不得误报 static 死规则",
        )
    }

    // ==================== K23：通知签名严重度对齐（P1） ====================

    @Test
    fun aroundSignatureErrorIsError() {
        val report = analyzeAdvice("Around", "badAround", emptyList())
        val diag = report.single { it.rule == "advice-signature-invalid" }
        assertEquals(DiagnosticSeverity.ERROR, diag.severity, "@Around 签名错运行时会抛异常 → ERROR")
    }

    @Test
    fun afterReturningSignatureErrorIsWarning() {
        val methodInvocation = "top.wcpe.taboolib.ioc.bean.MethodInvocation"
        val report = analyzeAdvice("AfterReturning", "badAfter", listOf(methodInvocation, methodInvocation))
        val diag = report.single { it.rule == "advice-signature-invalid" }
        assertEquals(
            DiagnosticSeverity.WARNING,
            diag.severity,
            "@AfterReturning 签名错运行时被静默吞掉 → WARNING（不得误报为 ERROR）",
        )
    }

    @Test
    fun afterThrowingSignatureErrorIsWarning() {
        val methodInvocation = "top.wcpe.taboolib.ioc.bean.MethodInvocation"
        val report = analyzeAdvice("AfterThrowing", "badThrowing", listOf(methodInvocation, methodInvocation))
        val diag = report.single { it.rule == "advice-signature-invalid" }
        assertEquals(DiagnosticSeverity.WARNING, diag.severity)
    }

    // ==================== K21：duplicate-bean-name 降级（P1） ====================

    @Test
    fun duplicateBeanNameIsWarningNotError() {
        val beans = listOf(
            bean("dup", "com.example.a.DupBean"),
            bean("dup", "com.example.b.DupBean"),
        )
        val report = StaticDiagnosisEngine.analyze(":test", index(beans, emptyList(), emptyList()))
        val diag = report.diagnostics.single { it.rule == "duplicate-bean-name" }
        assertEquals(
            DiagnosticSeverity.WARNING,
            diag.severity,
            "运行时重名 Bean 静默跳过后者、插件仍能启动 → 静态应为 WARNING（否则 failOnError 误阻断）",
        )
    }

    // ==================== C-P2-05：ExecutorService 资源类型（P2） ====================

    @Test
    fun detectsExecutorServiceAsRefreshResource() {
        val bean = bean("poolService", "com.example.PoolService", scope = "refresh")
        val classIndex = listOf(
            ClassIndexEntry(
                className = "com.example.PoolService",
                packageName = "com.example",
                sourceFile = null,
                superClassName = null,
                interfaceNames = emptyList(),
                fields = listOf(FieldInfo("pool", "java.util.concurrent.ExecutorService", "L...;")),
            ),
        )
        val report = StaticDiagnosisEngine.analyze(
            ":test",
            BytecodeAnalysisIndex(
                classIndex = classIndex,
                beanIndex = listOf(bean),
                injectionPointIndex = emptyList(),
                missingInjectCandidateIndex = emptyList(),
                componentBeanTypes = emptyList(),
                componentScans = emptyList(),
            ),
        )
        val diag = report.diagnostics.single { it.rule == "refresh-scope-missing-predestroy" }
        assertEquals(DiagnosticSeverity.WARNING, diag.severity)
    }

    // ==================== B-P1-04：typeAlias 归一化（P1） ====================

    @Test
    fun resolvesTypeAliasForInjectionCandidate() {
        // @Component class ServerImpl implements ServerApi；依赖声明为 typealias MyServer = ServerApi
        val classIndex = listOf(
            classEntry("com.example.ServerApi", isInterface = true),
            classEntry("com.example.ServerImpl", isInterface = false, superClassName = null)
                .copy(interfaceNames = listOf("com.example.ServerApi")),
        )
        val beans = listOf(bean("serverImpl", "com.example.ServerImpl").copy(exposedType = "com.example.ServerImpl"))
        val injections = listOf(
            injection("com.example.Client", "server", "com.example.MyServer", lazy = false),
        )
        val typeAliases = listOf(
            TypeAliasDefinition(
                packageName = "com.example",
                aliasName = "MyServer",
                targetType = "com.example.ServerApi",
                sourceFile = "Client.kt",
            ),
        )
        val report = StaticDiagnosisEngine.analyze(
            ":test",
            index(beans, injections, classIndex),
            typeAliases = typeAliases,
        )
        assertTrue(
            report.diagnostics.none { it.rule == "missing-bean" },
            "typealias 应被归一化到 target 类型，从而命中接口实现 Bean（否则误报 missing-bean）",
        )
    }

    // ==================== B-P1-10：relocate 裸前缀冲突（P1） ====================

    @Test
    fun detectsSiblingPackageRelocationConflict() {
        val method = Class.forName("top.wcpe.taboolib.ioc.gradle.backend.TabooLibBackend")
        val findConflict = method.getDeclaredMethod(
            "findRelocationConflict",
            Map::class.java,
            String::class.java,
            String::class.java,
        ).apply { isAccessible = true }
        val backend = method.getField("INSTANCE").get(null)

        // 兄弟包 iocx 是 ioc 的裸前缀延伸 —— 引擎会越界替换，必须报冲突
        val conflict = findConflict.invoke(
            backend,
            mapOf("top.wcpe.taboolib.iocx" to "shadow.iocx"),
            "top.wcpe.taboolib.ioc",
            "shadow.ioc",
        ) as String?
        assertTrue(conflict != null, "裸前缀兄弟包 iocx 与 ioc 重叠，应报冲突（旧包段边界判定会漏报）")

        // 无关包不应误报
        val noConflict = findConflict.invoke(
            backend,
            mapOf("com.other.lib" to "shadow.other"),
            "top.wcpe.taboolib.ioc",
            "shadow.ioc",
        ) as String?
        assertTrue(noConflict == null, "无关包不得误报冲突")
    }

    // ==================== 辅助 ====================

    @Test
    @DisplayName("具体类依赖不应被实现的参数化接口误拒绝")
    fun acceptsConcreteDependencyWithParameterizedSupertype() {
        val diagnostics = genericDiagnostics("com.example.Impl", "com.example.Impl")
        assertFalse(diagnostics.any { it.rule == "missing-bean" }, "具体类依赖只需通过可赋值检查")
    }

    @Test
    @DisplayName("原始接口依赖不应被实现的参数化接口误拒绝")
    fun acceptsRawInterfaceDependencyWithParameterizedImplementation() {
        val diagnostics = genericDiagnostics("com.example.Port", "com.example.Port")
        assertFalse(diagnostics.any { it.rule == "missing-bean" }, "无类型参数的接口依赖应允许实现类")
    }

    @Test
    @DisplayName("兼容的参数化接口依赖继续通过")
    fun acceptsMatchingParameterizedDependency() {
        val diagnostics = genericDiagnostics("com.example.Port", "com.example.Port<java.lang.String>")
        assertFalse(diagnostics.any { it.rule == "missing-bean" }, "相同泛型实参应继续匹配")
    }

    @Test
    @DisplayName("不兼容的参数化接口依赖继续阻断")
    fun rejectsIncompatibleParameterizedDependency() {
        val diagnostics = genericDiagnostics("com.example.Port", "com.example.Port<java.lang.Long>")
        assertTrue(diagnostics.any { it.rule == "missing-bean" }, "不兼容泛型实参不能被普通类型修复放过")
    }

    @Test
    @DisplayName("泛型实参不匹配保持 ERROR 且说明使用点 ClassCastException")
    fun keepsErrorAndExplainsErasureConsequenceForGenericMismatch() {
        // 严重度裁决：运行期按擦除匹配、不读泛型（taboolib-ioc 全仓无泛型反射 API），注入这一步
        // 确实会成功；但注入的 Bean 与声明的类型实参不自洽，依赖类型实参的使用点会被编译器插入
        // checkcast → 运行期抛 ClassCastException。这属于「运行时失败」而非「静默降级」，
        // 与 README 的严重度对齐原则不冲突，因此刻意不降为 WARNING。
        val diagnostics = genericDiagnostics("com.example.Port", "com.example.Port<java.lang.Long>")
        val diagnostic = diagnostics.single { it.rule == "missing-bean" }
        assertEquals(DiagnosticSeverity.ERROR, diagnostic.severity, "泛型实参不匹配不是静默降级，不得降级为 WARNING")
        assertTrue(diagnostic.message.contains("ClassCastException"), "必须写明真实后果，否则这条 ERROR 无法操作")
        assertTrue(diagnostic.message.contains("擦除"), "必须点明运行期按擦除注入，否则用户会误以为可以忽略")
    }

    @Test
    @DisplayName("压根没有候选时的 missing-bean 不得套用泛型不匹配的说明")
    fun keepsPlainMessageWhenNoCandidateExistsAtAll() {
        // 两种失败的排查方向完全不同：一个是「泛型对不上」，一个是「没有候选」。
        val diagnostics = genericDiagnostics("com.example.Port", "com.example.Port<java.lang.Long>", emptyBeans = true)
        val diagnostic = diagnostics.single { it.rule == "missing-bean" }
        assertTrue(!diagnostic.message.contains("ClassCastException"), "无候选时不得套用泛型不匹配的说明")
    }

    @Test
    @DisplayName("不可赋值的普通类型依赖继续阻断")
    fun rejectsNonAssignableConcreteDependency() {
        val diagnostics = genericDiagnostics("com.example.Other", "com.example.Other")
        assertTrue(diagnostics.any { it.rule == "missing-bean" }, "普通类型仍须满足类型可赋值关系")
    }

    @Test
    @DisplayName("缺少组件的普通类型依赖继续阻断")
    fun rejectsConcreteDependencyWithoutBean() {
        val diagnostics = genericDiagnostics("com.example.Impl", "com.example.Impl", emptyBeans = true)
        assertTrue(diagnostics.any { it.rule == "missing-bean" }, "无候选组件不能被普通类型修复放过")
    }

    // ==================== 泛型校验口径（星投影 / 通配符边界 / 嵌套实参） ====================

    /**
     * 运行期只用擦除类型做 `Class.isAssignableFrom`，从不读泛型信息，
     * 因此 `Port<?>`（Kotlin 星投影 `Port<*>` 经反射即为 `?`）没有具体实参，
     * 必须与裸类型同样放行；否则会与候选的 `Port<String>` 判不等而误报 ERROR。
     */
    @Test
    @DisplayName("无界通配符依赖（星投影 Port<*>）必须放行")
    fun acceptsUnboundedWildcardDependency() {
        val diagnostics = genericDiagnostics("com.example.Port", "com.example.Port<?>")
        assertFalse(
            diagnostics.any { it.rule == "missing-bean" },
            "Port<?> 没有具体实参，运行期按擦除类型注入必然成功，静态不得误报 missing-bean",
        )
    }

    /**
     * 带边界的通配符不属于「无具体实参」：它携带必须参与比较的边界信息，
     * 这里按采集侧 normalizeTypeName 的口径退化为边界类型后比较。
     */
    @Test
    @DisplayName("带边界通配符按边界类型比较：边界一致放行")
    fun comparesBoundedWildcardDependencyByBound() {
        val extendsDiagnostics = genericDiagnostics("com.example.Port", "com.example.Port<? extends java.lang.String>")
        assertFalse(
            extendsDiagnostics.any { it.rule == "missing-bean" },
            "Port<? extends String> 的边界与候选实参一致，应放行",
        )
        val superDiagnostics = genericDiagnostics("com.example.Port", "com.example.Port<? super java.lang.String>")
        assertFalse(
            superDiagnostics.any { it.rule == "missing-bean" },
            "Port<? super String> 的边界与候选实参一致，应放行",
        )
    }

    @Test
    @DisplayName("带边界通配符的边界不匹配时仍然阻断")
    fun rejectsBoundedWildcardDependencyWithDifferentBound() {
        val diagnostics = genericDiagnostics("com.example.Port", "com.example.Port<? extends java.lang.CharSequence>")
        assertTrue(
            diagnostics.any { it.rule == "missing-bean" },
            "带边界的通配符不属于「无具体实参」，边界 CharSequence 与候选实参 String 不一致时应保持阻断",
        )
    }

    /**
     * 嵌套实参必须递归归一化：此前只归一化顶层实参、对嵌套实参调 canonical() 抹平类型参数，
     * 于是 `Map<String, Port<Integer>>` 与 `Map<String, Port<String>>` 被判相等（漏报），
     * 而同层 `Port<Long>` 与 `Port<String>` 却报 ERROR（口径矛盾）。
     */
    @Test
    @DisplayName("嵌套泛型实参不一致时必须阻断")
    fun rejectsNestedGenericArgumentMismatch() {
        val diagnostics = genericDiagnostics(
            type = "java.util.Map",
            genericType = "java.util.Map<java.lang.String,com.example.Port<java.lang.Long>>",
            candidateType = "com.example.NestedImpl",
            candidateInterfaces = listOf("java.util.Map"),
            candidateGenericSuperTypes = listOf("java.util.Map<java.lang.String,com.example.Port<java.lang.String>>"),
        )
        assertTrue(
            diagnostics.any { it.rule == "missing-bean" },
            "嵌套实参 Port<Long> 与候选 Port<String> 不一致，不得因内层被抹平而放行",
        )
    }

    @Test
    @DisplayName("嵌套泛型实参一致时继续通过")
    fun acceptsMatchingNestedGenericArgument() {
        val diagnostics = genericDiagnostics(
            type = "java.util.Map",
            genericType = "java.util.Map<java.lang.String,com.example.Port<java.lang.String>>",
            candidateType = "com.example.NestedImpl",
            candidateInterfaces = listOf("java.util.Map"),
            candidateGenericSuperTypes = listOf("java.util.Map<java.lang.String,com.example.Port<java.lang.String>>"),
        )
        assertFalse(
            diagnostics.any { it.rule == "missing-bean" },
            "嵌套实参完全一致时不得误报",
        )
    }

    // ==================== 泛型链路的端到端用例（真实编译 + 真实反射富化） ====================

    /**
     * 端到端：以上泛型用例都是手工拼字符串（直接给 dependencyGenericType 赋值），
     * 不经过采集层的真实反射富化。这里真实编译 Java 夹具，让
     * `BytecodeBeanIndexBuilder.build` 走一遍反射富化，再交给引擎判定：
     * 裸类型 `Port port` 与 `Port<?> wildcardPort` 放行、`Port<String>` 命中、
     * `Port<Long>` 仍被 missing-bean 拦下。
     */
    @Test
    @DisplayName("端到端：裸类型依赖放行、不兼容泛型实参仍阻断")
    fun matchesGenericsThroughRealReflectionEnrichment() {
        val classesDir = compileGenericFixtures(tempDirPath())
        val index = BytecodeBeanIndexBuilder.build(listOf(classesDir))

        // 先确认夹具确实经过了反射富化链路（否则本用例会退化成「手工拼串」测试）
        val wildcardInjection = index.injectionPointIndex.single {
            it.ownerClassName == "fixture.generic.GenericConsumer" && it.declarationName == "wildcardPort"
        }
        assertEquals(
            "fixture.generic.Port<?>",
            wildcardInjection.dependencyGenericType,
            "无界通配符字段的泛型串必须由反射富化得到，而不是 null",
        )
        val rawInjection = index.injectionPointIndex.single {
            it.ownerClassName == "fixture.generic.GenericConsumer" && it.declarationName == "rawPort"
        }
        assertEquals(
            "fixture.generic.Port",
            rawInjection.dependencyGenericType,
            "裸类型字段反射出的泛型串就是擦除类型本身，不带任何类型实参",
        )

        val missingBeans = StaticDiagnosisEngine.analyze(":test", index).diagnostics
            .filter { it.rule == "missing-bean" && it.ownerClassName == "fixture.generic.GenericConsumer" }
        assertEquals(
            listOf("longPort"),
            missingBeans.map { it.declarationName }.distinct(),
            "只有 Port<Long> 应被阻断：裸类型 Port 与 Port<?> 必须放行，Port<String> 命中 StringPort",
        )
        assertTrue(
            missingBeans.all { it.severity == DiagnosticSeverity.ERROR },
            "泛型实参不匹配仍是 ERROR",
        )
    }

    /**
     * 端到端：数组参数在反射侧是 `[Lfixture.generic.Port;`，在 ASM 侧是 `fixture.generic.Port[]`，
     * 两者直接比字符串会永远匹配不到构造器，参数泛型富化静默失效（dependencyGenericType = null）。
     */
    @Test
    @DisplayName("端到端：数组参数的泛型富化不再因类名形态差异失效")
    fun enrichesArrayParameterGenericTypeThroughRealReflection() {
        val classesDir = compileGenericFixtures(tempDirPath())
        val index = BytecodeBeanIndexBuilder.build(listOf(classesDir))

        val arrayParameter = index.injectionPointIndex.single {
            it.ownerClassName == "fixture.generic.ArrayParamHolder" && it.kind == InjectionPointKind.CONSTRUCTOR_PARAMETER
        }
        assertEquals("fixture.generic.Port[]", arrayParameter.dependencyType, "数组参数的擦除类型由 ASM 产出")
        assertEquals(
            "fixture.generic.Port<java.lang.String>[]",
            arrayParameter.dependencyGenericType,
            "数组参数必须匹配到构造器并富化出泛型串，否则泛型校验被静默跳过",
        )
    }

    private fun genericDiagnostics(
        type: String,
        genericType: String,
        emptyBeans: Boolean = false,
        candidateType: String = "com.example.Impl",
        candidateInterfaces: List<String> = listOf("com.example.Port"),
        candidateGenericSuperTypes: List<String> = listOf("com.example.Port<java.lang.String>"),
    ) =
        StaticDiagnosisEngine.analyze(
            ":test",
            index(
                beans = if (emptyBeans) emptyList() else listOf(bean("impl", candidateType)),
                injections = listOf(injection("com.example.Consumer", "service", type, lazy = false)
                    .copy(dependencyGenericType = genericType)),
                classIndex = listOf(
                    classEntry("com.example.Port", isInterface = true),
                    classEntry(candidateType).copy(
                        interfaceNames = candidateInterfaces,
                        genericSuperTypes = candidateGenericSuperTypes,
                    ),
                ),
            ),
        ).diagnostics

    /**
     * 真实编译一批 Java 夹具，供端到端用例走「反射富化 → 引擎判定」的完整链路。
     * 注解按简单名（Component / Inject）识别，与采集层规则一致，故这里用本地最小定义。
     */
    /**
     * 端到端：泛型父类型必须按**传递闭包**收集，并把每一层的实参逐层代入。
     *
     * `StringMulti extends BaseMulti<String>` 且 `BaseMulti<T> implements Multi<T>` 时，与注入点
     * 比对的那一项 `Multi<String>` 在任何一层的**直接**父类型里都不出现。只取直接父类型会把合法
     * 候选判成「泛型实参不一致」而踢出，报出阻断构建的假阳性 `missing-bean`。
     */
    @Test
    @DisplayName("端到端：二层参数化继承仍能命中泛型依赖")
    fun matchesGenericsAcrossParameterizedHierarchy() {
        val classesDir = compileGenericFixtures(tempDirPath())
        val index = BytecodeBeanIndexBuilder.build(listOf(classesDir))

        val missingBeans = StaticDiagnosisEngine.analyze(":test", index).diagnostics
            .filter { it.rule == "missing-bean" && it.ownerClassName == "fixture.generic.MultiConsumer" }
        assertEquals(
            emptyList(),
            missingBeans.map { it.declarationName },
            "StringMulti 的直接父类型是 BaseMulti<String>，其 Multi<String> 只能由传递闭包得到",
        )
    }

    private fun compileGenericFixtures(rootDir: java.nio.file.Path): java.nio.file.Path {
        val sources = linkedMapOf(
            "fixture/generic/Component.java" to """
                package fixture.generic;

                import java.lang.annotation.*;

                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.TYPE)
                public @interface Component {}
            """.trimIndent(),
            "fixture/generic/Inject.java" to """
                package fixture.generic;

                import java.lang.annotation.*;

                @Retention(RetentionPolicy.RUNTIME)
                @Target({ElementType.FIELD, ElementType.CONSTRUCTOR})
                public @interface Inject {}
            """.trimIndent(),
            "fixture/generic/Port.java" to """
                package fixture.generic;

                public interface Port<T> {}
            """.trimIndent(),
            "fixture/generic/StringPort.java" to """
                package fixture.generic;

                @Component
                public class StringPort implements Port<String> {}
            """.trimIndent(),
            "fixture/generic/GenericConsumer.java" to """
                package fixture.generic;

                @Component
                public class GenericConsumer {

                    @Inject
                    private Port rawPort;

                    @Inject
                    private Port<?> wildcardPort;

                    @Inject
                    private Port<String> stringPort;

                    @Inject
                    private Port<Long> longPort;
                }
            """.trimIndent(),
            "fixture/generic/ArrayParamHolder.java" to """
                package fixture.generic;

                @Component
                public class ArrayParamHolder {

                    @Inject
                    public ArrayParamHolder(Port<String>[] ports) {}
                }
            """.trimIndent(),
            "fixture/generic/Multi.java" to """
                package fixture.generic;

                public interface Multi<T> {}
            """.trimIndent(),
            "fixture/generic/BaseMulti.java" to """
                package fixture.generic;

                public abstract class BaseMulti<T> implements Multi<T> {}
            """.trimIndent(),
            "fixture/generic/StringMulti.java" to """
                package fixture.generic;

                @Component
                public class StringMulti extends BaseMulti<String> {}
            """.trimIndent(),
            "fixture/generic/MultiConsumer.java" to """
                package fixture.generic;

                @Component
                public class MultiConsumer {

                    @Inject
                    private Multi<String> multi;
                }
            """.trimIndent(),
        )

        val sourceDir = rootDir.resolve("src")
        val classesDir = rootDir.resolve("classes")
        sourceDir.createDirectories()
        classesDir.createDirectories()
        sources.forEach { (relativePath, content) ->
            val file = sourceDir.resolve(relativePath)
            file.parent.createDirectories()
            file.writeText(content + System.lineSeparator())
        }

        val compiler = ToolProvider.getSystemJavaCompiler()
        assertNotNull(compiler, "需要 JDK 提供的 Java 编译器")
        val fileManager = compiler.getStandardFileManager(null, null, Charsets.UTF_8)
        val diagnostics = DiagnosticCollector<JavaFileObject>()
        val javaFiles = Files.walk(sourceDir).use { stream ->
            stream.filter { it.toString().endsWith(".java") }.map { it.toFile() }.toList()
        }
        val task = compiler.getTask(
            null,
            fileManager,
            diagnostics,
            listOf("-d", classesDir.toString(), "-parameters"),
            null,
            fileManager.getJavaFileObjectsFromFiles(javaFiles),
        )
        val success = task.call() ?: false
        fileManager.close()
        assertTrue(
            success,
            "generic fixture 编译失败: " + diagnostics.diagnostics.joinToString("; ") { it.toString() },
        )
        return classesDir
    }

    private fun analyzeAdvice(annotation: String, method: String, parameterTypes: List<String>): List<top.wcpe.taboolib.ioc.gradle.analysis.StaticDiagnostic> {
        val report = StaticDiagnosisEngine.analyze(
            ":test",
            BytecodeAnalysisIndex(
                classIndex = emptyList(),
                beanIndex = emptyList(),
                injectionPointIndex = emptyList(),
                missingInjectCandidateIndex = emptyList(),
                componentBeanTypes = emptyList(),
                componentScans = emptyList(),
                aspectIndex = listOf(
                    AspectDefinition(
                        aspectClassName = "com.example.BadAspect",
                        packageName = "com.example",
                        sourceFile = null,
                        pointcutMethods = emptyMap(),
                        advices = listOf(
                            AspectAdviceDefinition(annotation, method, "execution(com.example.Svc.run)", parameterTypes),
                        ),
                    ),
                ),
            ),
        )
        return report.diagnostics.filter { it.rule == "advice-signature-invalid" }
    }

    private fun index(
        beans: List<BeanDefinition>,
        injections: List<InjectionPointDefinition>,
        classIndex: List<ClassIndexEntry>,
    ) = BytecodeAnalysisIndex(
        classIndex = classIndex,
        beanIndex = beans,
        injectionPointIndex = injections,
        missingInjectCandidateIndex = emptyList(),
        componentBeanTypes = emptyList(),
        componentScans = emptyList(),
    )

    /** 不带 `manualBeans` 声明的基线分析，用于给「声明后必须放行」类断言做前置对照。 */
    private fun analyze(
        beans: List<BeanDefinition>,
        injections: List<InjectionPointDefinition>,
        classIndex: List<ClassIndexEntry>,
    ) = StaticDiagnosisEngine.analyze(":plugin", index(beans, injections, classIndex))

    /**
     * 断言「该输入确实产出了 ERROR 级 missing-bean」。
     *
     * 这是「声明后不再报错」这类**否定式**断言的前置对照：若夹具失效或引擎不再走到缺失判定，
     * 否定式断言会退化成恒真，测试静默失去区分能力。先钉住基线，再断言声明的效果。
     */
    private fun assertMissingBean(
        report: StaticAnalysisReport,
        message: String,
    ) {
        assertTrue(
            report.diagnostics.any { it.rule == "missing-bean" && it.severity == DiagnosticSeverity.ERROR },
            message,
        )
    }

    private fun bean(
        beanName: String,
        className: String,
        scope: String? = null,
        constructorMetadata: ConstructorMetadata? = null,
    ) = BeanDefinition(
        ownerClassName = className,
        declarationName = beanName,
        beanName = beanName,
        exposedType = className,
        packageName = className.substringBeforeLast('.'),
        sourceFile = null,
        kind = BeanKind.CLASS,
        exposedGenericType = null,
        primary = false,
        order = null,
        conditionalAnnotations = emptyList(),
        conditions = emptyList(),
        constructorMetadata = constructorMetadata,
        scope = scope,
    )

    private fun classEntry(
        className: String,
        isInterface: Boolean = false,
        superClassName: String? = null,
        methods: List<CollectedMethodInfo> = emptyList(),
    ) = ClassIndexEntry(
        className = className,
        packageName = className.substringBeforeLast('.'),
        sourceFile = null,
        superClassName = superClassName,
        interfaceNames = emptyList(),
        fields = emptyList(),
        isInterface = isInterface,
        methods = methods,
    )

    private fun injection(
        ownerClassName: String,
        declarationName: String,
        dependencyType: String,
        lazy: Boolean,
    ) = InjectionPointDefinition(
        ownerClassName = ownerClassName,
        declarationName = declarationName,
        dependencyType = dependencyType,
        dependencyGenericType = null,
        ownerPackage = ownerClassName.substringBeforeLast('.'),
        sourceFile = null,
        sourcePath = null,
        sourceLine = null,
        sourceColumn = null,
        kind = InjectionPointKind.FIELD,
        parameterIndex = null,
        qualifierName = null,
        required = true,
        lazy = lazy,
    )

    /**
     * 运行期手动注册的 Bean（`BeanContainer.registerBean`）在字节码里没有组件注解，
     * 静态扫描看不到。若未声明，所有依赖它的注入点都会被误报 missing-bean（ERROR）。
     * 通过 `taboolib.ioc.manualBeans` 声明后必须放行。
     */
    @Test
    @DisplayName("手动 Bean 声明：依赖被声明为运行期手动注册时不再报 missing-bean")
    fun manualBeanDeclarationSuppressesMissingBean() {
        val beans = listOf(bean("greetingService", "com.example.core.GreetingService"))
        val injections = listOf(
            injection("com.example.core.GreetingService", "constructor[0]", "com.example.spi.PlatformPort", lazy = false),
        )
        val classIndex = listOf(
            classEntry("com.example.core.GreetingService"),
            classEntry("com.example.spi.PlatformPort", isInterface = true),
        )

        val undeclared = StaticDiagnosisEngine.analyze(":plugin", index(beans, injections, classIndex))
        assertMissingBean(undeclared, "未声明时该注入点应报 missing-bean（证明测试确实触发了原缺陷）")

        val declared = StaticDiagnosisEngine.analyze(
            ":plugin",
            index(beans, injections, classIndex),
            projectProperties = mapOf("taboolib.ioc.manualBeans" to "com.example.spi.PlatformPort"),
        )
        assertFalse(
            declared.diagnostics.any { it.rule == "missing-bean" },
            "已声明为手动注册的依赖必须放行——这是「显式构造 + registerBean」这条受支持路径的必需条件",
        )
        // 断言该注入点**零诊断**，而不只是「没有 missing-bean」：
        // 若短路被改成「只压掉某几条规则」，只查 missing-bean 的断言会静默通过。
        assertTrue(
            declared.diagnostics.isEmpty(),
            "声明命中后该注入点不应再产出任何诊断，实际：${declared.diagnostics.map { it.rule }}",
        )
    }

    /**
     * 声明只应放行**被声明的那个类型**，不得顺带放过其他缺失依赖。
     */
    @Test
    @DisplayName("手动 Bean 声明：只放行被声明的类型，不波及其他缺失依赖")
    fun manualBeanDeclarationDoesNotMaskOtherMissingBeans() {
        val beans = listOf(bean("greetingService", "com.example.core.GreetingService"))
        val injections = listOf(
            injection("com.example.core.GreetingService", "port", "com.example.spi.PlatformPort", lazy = false),
            // 另一个缺失依赖，**未**被声明
            injection("com.example.core.GreetingService", "other", "com.example.spi.OtherPort", lazy = false),
        )
        val classIndex = listOf(
            classEntry("com.example.core.GreetingService"),
            classEntry("com.example.spi.PlatformPort", isInterface = true),
            classEntry("com.example.spi.OtherPort", isInterface = true),
        )

        val report = StaticDiagnosisEngine.analyze(
            ":plugin",
            index(beans, injections, classIndex),
            projectProperties = mapOf("taboolib.ioc.manualBeans" to "com.example.spi.PlatformPort"),
        )
        val missing = report.diagnostics.filter { it.rule == "missing-bean" }

        assertEquals(1, missing.size, "只应剩下未被声明的那个缺失依赖")
        assertEquals("com.example.spi.OtherPort", missing.single().dependencyType)
    }

    private fun tempDirPath(): java.nio.file.Path =
        java.nio.file.Files.createTempDirectory("static-engine-fixes")

    // ==================== 多模块：扫描根可见性受限（subproject） ====================

    /**
     * 多模块回归（核心）：子模块的扫描根看不到其他模块的 Bean，跨模块注入点会被判为
     * `missing-bean`。此时该结论**不成立**（容器扫的是最终 JAR 的全部类），必须降级为
     * WARNING 而非阻断构建。
     */
    @Test
    @DisplayName("可见性受限：跨模块注入的 missing-bean 降级为 WARNING，不阻断构建")
    fun missingBeanIsDowngradedWhenScanVisibilityLimited() {
        // core 模块：只有 GreetingService，注入 spi 的 PlatformPort（实现位于 platform 模块，不在扫描根内）
        val beans = listOf(bean("greetingService", "com.example.core.GreetingService"))
        val injections = listOf(
            injection("com.example.core.GreetingService", "constructor[0]", "com.example.spi.PlatformPort", lazy = false),
        )
        val classIndex = listOf(
            classEntry("com.example.core.GreetingService"),
            classEntry("com.example.spi.PlatformPort", isInterface = true),
        )

        val limited = StaticDiagnosisEngine.analyze(
            ":core",
            index(beans, injections, classIndex),
            limitedScanVisibility = true,
        )
        val missingBeanDiagnostics = limited.diagnostics.filter { it.rule == "missing-bean" }

        assertEquals(1, missingBeanDiagnostics.size, "依赖可见性规则仍应产出诊断（只是降级）")
        assertEquals(
            DiagnosticSeverity.WARNING,
            missingBeanDiagnostics.single().severity,
            "子模块里 missing-bean 不成立，必须是 WARNING——否则 failOnError 会误阻断正确工程",
        )
        assertTrue(
            missingBeanDiagnostics.single().message.contains("subproject"),
            "降级消息必须说明原因，否则用户无从理解为何 ERROR 变成 WARNING",
        )
        assertEquals(
            1,
            limited.visibilityDegradations.size,
            "降级必须随报告留痕，否则「某条 error 为什么没拦住构建」无从解释",
        )
        // 标记必须置位：下游 `buildSolution` 靠它改写修复建议，漏置会让 Problems 报告的
        // details 与 solution 自相矛盾（message 说「不成立」，建议却说「去补 Bean」）。
        assertTrue(
            missingBeanDiagnostics.single().visibilityDegraded,
            "被降级的诊断必须带 visibilityDegraded 标记，供下游改写修复建议",
        )
    }

    /**
     * 降级集合里的第二条规则 `named-bean-not-found` 必须有断言钉住：它同样属于
     * 「该名称的 Bean 可能位于其他模块」，子模块里不该阻断构建。
     */
    @Test
    @DisplayName("可见性受限：限定名称找不到 Bean 的 named-bean-not-found 也降级为 WARNING")
    fun namedBeanNotFoundIsDowngradedWhenScanVisibilityLimited() {
        val beans = listOf(bean("greetingService", "com.example.core.GreetingService"))
        val injections = listOf(
            injection("com.example.core.GreetingService", "port", "com.example.spi.PlatformPort", lazy = false)
                .copy(qualifierName = "platformPort"),
        )
        val classIndex = listOf(
            classEntry("com.example.core.GreetingService"),
            classEntry("com.example.spi.PlatformPort", isInterface = true),
        )

        val limited = StaticDiagnosisEngine.analyze(
            ":core",
            index(beans, injections, classIndex),
            limitedScanVisibility = true,
        )
        val diagnostic = limited.diagnostics.single { it.rule == "named-bean-not-found" }

        assertEquals(
            DiagnosticSeverity.WARNING,
            diagnostic.severity,
            "该名称的 Bean 可能整体位于其他模块，子模块里不得阻断构建",
        )
        assertTrue(diagnostic.visibilityDegraded, "必须带降级标记")
        assertEquals(1, limited.visibilityDegradations.size, "必须留痕")

        // 反向对照：组装层里同一输入必须仍是 ERROR，证明降级只由可见性开关驱动。
        val normal = StaticDiagnosisEngine.analyze(":plugin", index(beans, injections, classIndex))
        assertEquals(
            DiagnosticSeverity.ERROR,
            normal.diagnostics.single { it.rule == "named-bean-not-found" }.severity,
            "组装层能看到全部模块，该名称确实不存在，必须保持 ERROR",
        )
    }

    /**
     * 条件 Bean 被判 DISABLED 时产出的 `missing-bean` 也属可见性假阳性，必须降级。
     *
     * 这条容易漏：它的 `candidateBeans` **非空**（候选确实被扫到了），只看候选是否为空会漏掉它。
     * 而条件求值同样看不见扫描根之外——`ConditionalOnClass` 走 `hasClass`（索引 + 扫描
     * ClassLoader）、`ConditionalOnBean` 只看本模块 Bean 列表，目标类/Bean 位于其他模块时
     * 就会被误判 DISABLED 并连锁报错。
     */
    @Test
    @DisplayName("可见性受限：候选因条件被判不满足而缺失的 missing-bean 也降级")
    fun conditionDisabledMissingBeanIsDowngradedWhenScanVisibilityLimited() {
        // 候选 Bean 带一个必然判为 DISABLED 的条件（ConditionalOnClass 指向不存在的类）
        val conditionalBean = bean("portImpl", "com.example.core.PortImpl").copy(
            conditions = listOf(
                ConditionDescriptor(
                    annotationName = "ConditionalOnClass",
                    attributes = mapOf("value" to "com.example.platform.MissingClass"),
                ),
            ),
        )
        val injections = listOf(
            injection("com.example.core.Consumer", "port", "com.example.core.Port", lazy = false),
        )
        val classIndex = listOf(
            classEntry("com.example.core.Consumer"),
            classEntry("com.example.core.Port", isInterface = true),
            classEntry("com.example.core.PortImpl").copy(interfaceNames = listOf("com.example.core.Port")),
        )

        val limited = StaticDiagnosisEngine.analyze(
            ":core",
            index(listOf(conditionalBean), injections, classIndex),
            limitedScanVisibility = true,
        )
        val diagnostic = limited.diagnostics.single { it.rule == "missing-bean" }

        assertTrue(diagnostic.candidateBeans.isNotEmpty(), "前提：该分支的候选非空，否则测不到目标场景")
        assertEquals(
            DiagnosticSeverity.WARNING,
            diagnostic.severity,
            "条件判定依赖扫描根可见性，子模块里该结论同样不成立",
        )
        assertTrue(diagnostic.visibilityDegraded, "必须带降级标记")
    }

    /**
     * `manualBeans` 的放行**不得**顺带吞掉同一注入点上的其他本地错误。
     *
     * 回归背景：短路曾位于多候选检查之前，导致「本地已有多个可用候选」这类纯本地装配歧义
     * 被静默压掉——用户为放行运行期注册的 Bean 而声明类型，却连带失去了重复 `@Primary`
     * 这道真实门禁。
     */
    @Test
    @DisplayName("手动 Bean 声明：不放行本地重复 @Primary 的装配歧义")
    fun manualBeanDeclarationDoesNotSuppressMultiplePrimary() {
        val beans = listOf(
            bean("portA", "com.example.core.PortA").copy(primary = true),
            bean("portB", "com.example.core.PortB").copy(primary = true),
        )
        val injections = listOf(
            injection("com.example.core.Consumer", "port", "com.example.core.Port", lazy = false),
        )
        val classIndex = listOf(
            classEntry("com.example.core.Consumer"),
            classEntry("com.example.core.Port", isInterface = true),
            classEntry("com.example.core.PortA").copy(interfaceNames = listOf("com.example.core.Port")),
            classEntry("com.example.core.PortB").copy(interfaceNames = listOf("com.example.core.Port")),
        )

        val report = StaticDiagnosisEngine.analyze(
            ":test",
            index(beans, injections, classIndex),
            projectProperties = mapOf("taboolib.ioc.manualBeans" to "com.example.core.Port"),
        )
        val multiplePrimary = report.diagnostics.filter { it.rule == "multiple-primary-beans" }

        assertEquals(1, multiplePrimary.size, "本地装配歧义与「运行期另有手动实例」无关，必须照常报出")
        assertEquals(DiagnosticSeverity.ERROR, multiplePrimary.single().severity)
    }

    /**
     * 反向对照：**同一份输入**在非 subproject（组装层）下必须仍为 ERROR。
     * 这证明降级只由可见性开关驱动，而不是把规则改弱了。
     */
    @Test
    @DisplayName("可见性正常：同一输入仍是 ERROR（证明降级只由开关驱动）")
    fun missingBeanStaysErrorWhenScanVisibilityNormal() {
        val beans = listOf(bean("greetingService", "com.example.core.GreetingService"))
        val injections = listOf(
            injection("com.example.core.GreetingService", "constructor[0]", "com.example.spi.PlatformPort", lazy = false),
        )
        val classIndex = listOf(
            classEntry("com.example.core.GreetingService"),
            classEntry("com.example.spi.PlatformPort", isInterface = true),
        )

        val normal = StaticDiagnosisEngine.analyze(":plugin", index(beans, injections, classIndex))
        val diagnostics = normal.diagnostics.filter { it.rule == "missing-bean" }

        assertEquals(1, diagnostics.size)
        assertEquals(
            DiagnosticSeverity.ERROR,
            diagnostics.single().severity,
            "组装层能看到全部模块，缺失 Bean 是真实错误，必须保持 ERROR 以拦截",
        )
        assertTrue(normal.visibilityDegradations.isEmpty(), "非可见性受限时不得产生降级记录")
    }

    /**
     * 关键边界：降级**只**作用于依赖可见性规则，结构性规则在子模块必须原样拦截。
     *
     * 若为了消除跨模块假阳性而整体跳过诊断，这些只依赖本模块字节码的真实缺陷会一并漏过。
     */
    @Test
    @DisplayName("可见性受限：结构性规则（构造器不可解析）仍为 ERROR，不被一并降级")
    fun structuralRulesStayErrorWhenScanVisibilityLimited() {
        // bean-no-resolvable-constructor：多个构造器、无 @Inject、无无参构造器
        val beans = listOf(
            bean(
                "badService",
                "com.example.core.BadService",
                constructorMetadata = ConstructorMetadata(
                    hasExplicitInjectConstructor = false,
                    totalConstructorCount = 2,
                    runtimeSelectedConstructorHasParameters = true,
                    runtimeSelectedConstructorHasNonNullableParameters = true,
                    hasNoArgConstructor = false,
                ),
            ),
        )

        val limited = StaticDiagnosisEngine.analyze(
            ":core",
            index(beans, emptyList(), listOf(classEntry("com.example.core.BadService"))),
            limitedScanVisibility = true,
        )
        val structural = limited.diagnostics.filter { it.rule == "bean-no-resolvable-constructor" }

        assertEquals(1, structural.size, "结构性规则必须照常报出")
        assertEquals(
            DiagnosticSeverity.ERROR,
            structural.single().severity,
            "构造器不可解析只依赖本模块字节码，与跨模块可见性无关，必须保持 ERROR",
        )
    }

    /**
     * 降级判据是「**一个候选都没看见**」（`candidateBeans` 为空），不是「命中规则名」。
     *
     * 泛型实参不匹配是反例：候选 Bean **已在本地存在**，只是实参对不上，纯本地即可判定，
     * 且运行期会抛 ClassCastException，属硬错误。降级必须放过它。
     */
    @Test
    @DisplayName("可见性受限：泛型实参不匹配（候选在本地）仍为 ERROR，不被降级")
    fun genericMismatchStaysErrorWhenScanVisibilityLimited() {
        // 与既有 rejectsIncompatibleParameterizedDependency 同一构造口径：
        // 候选 Impl 确实实现了 Port<String>，而依赖声明 Port<Long> → 命中泛型不匹配分支
        val limited = StaticDiagnosisEngine.analyze(
            ":core",
            index(
                beans = listOf(bean("impl", "com.example.Impl")),
                injections = listOf(
                    injection("com.example.Consumer", "service", "com.example.Port", lazy = false)
                        .copy(dependencyGenericType = "com.example.Port<java.lang.Long>"),
                ),
                classIndex = listOf(
                    classEntry("com.example.Port", isInterface = true),
                    classEntry("com.example.Impl").copy(
                        interfaceNames = listOf("com.example.Port"),
                        genericSuperTypes = listOf("com.example.Port<java.lang.String>"),
                    ),
                ),
            ),
            limitedScanVisibility = true,
        )
        val missingBean = limited.diagnostics.filter { it.rule == "missing-bean" }

        assertEquals(1, missingBean.size, "泛型不匹配必须照常报出")
        assertEquals(
            DiagnosticSeverity.ERROR,
            missingBean.single().severity,
            "候选已在本地存在、纯本地可判定，且运行期抛 ClassCastException，不得借可见性降级放过",
        )
        assertFalse(missingBean.single().visibilityDegraded, "未被降级的诊断不得带降级标记")
        assertTrue(limited.visibilityDegradations.isEmpty(), "该情形不产生降级记录")
    }

    // ==================== 手动 Bean 声明的类型名形态 ====================

    /**
     * 声明按「两侧规范化后的类型名等值」匹配，因此用户按**源码习惯写法**也能命中。
     *
     * 回归背景：原先实现是原始字符串等值，写 `Outer.Inner` 匹配不上字节码里的 `Outer$Inner`，
     * 声明**静默失效**（不报错，用户只看到一条归因到别处的 error），极难定位。
     */
    @Test
    @DisplayName("手动 Bean 声明：嵌套类两种写法（Outer.Inner / Outer\$Inner）都能命中")
    fun manualBeanDeclarationMatchesNestedClassInBothNotations() {
        val beans = listOf(bean("consumer", "com.example.core.Consumer"))
        val injections = listOf(
            injection("com.example.core.Consumer", "port", "com.example.core.Outer\$Inner", lazy = false),
        )
        val classIndex = listOf(
            classEntry("com.example.core.Consumer"),
            classEntry("com.example.core.Outer\$Inner"),
        )

        // 前置对照：未声明时该注入点必须真的报 missing-bean。否则下面的 assertFalse 会在
        // 夹具失效或引擎行为变化后退化为恒真断言，测试形同虚设。
        assertMissingBean(analyze(beans, injections, classIndex), "未声明时该注入点必须报 missing-bean（前置对照）")

        // 源码习惯写法（点号分隔）
        val dotNotation = StaticDiagnosisEngine.analyze(
            ":plugin",
            index(beans, injections, classIndex),
            projectProperties = mapOf("taboolib.ioc.manualBeans" to "com.example.core.Outer.Inner"),
        )
        assertFalse(
            dotNotation.diagnostics.any { it.rule == "missing-bean" },
            "按源码习惯写 Outer.Inner 必须命中字节码里的 Outer\$Inner，否则声明会静默失效",
        )

        // 字节码原样写法（$ 分隔）
        val dollarNotation = StaticDiagnosisEngine.analyze(
            ":plugin",
            index(beans, injections, classIndex),
            projectProperties = mapOf("taboolib.ioc.manualBeans" to "com.example.core.Outer\$Inner"),
        )
        assertFalse(
            dollarNotation.diagnostics.any { it.rule == "missing-bean" },
            "字节码原样写法也必须命中",
        )
    }

    /**
     * 数组依赖的 `dependencyType` 是 `Foo[]` 形态，而用户通常只写元素类型 `Foo`——
     * 两者必须都能命中。
     */
    @Test
    @DisplayName("手动 Bean 声明：数组依赖写元素类型或数组形态都能命中")
    fun manualBeanDeclarationMatchesArrayDependency() {
        val beans = listOf(bean("consumer", "com.example.core.Consumer"))
        val injections = listOf(
            injection("com.example.core.Consumer", "ports", "com.example.core.Port[]", lazy = false),
        )
        val classIndex = listOf(
            classEntry("com.example.core.Consumer"),
            classEntry("com.example.core.Port", isInterface = true),
        )

        // 前置对照：未声明时必须报错，证明该数组注入点确实走到了缺失判定。
        assertMissingBean(analyze(beans, injections, classIndex), "未声明时数组依赖必须报 missing-bean（前置对照）")

        for (declaration in listOf("com.example.core.Port", "com.example.core.Port[]")) {
            val report = StaticDiagnosisEngine.analyze(
                ":plugin",
                index(beans, injections, classIndex),
                projectProperties = mapOf("taboolib.ioc.manualBeans" to declaration),
            )
            assertFalse(
                report.diagnostics.any { it.rule == "missing-bean" },
                "声明 '$declaration' 应命中数组依赖 com.example.core.Port[]",
            )
        }
    }

    /**
     * 大小写容错：FQCN 本应大小写敏感，但声明失效是静默的，容错可避免极难定位的误配。
     */
    @Test
    @DisplayName("手动 Bean 声明：大小写不同也能命中（声明失效是静默的，故做容错）")
    fun manualBeanDeclarationIsCaseInsensitive() {
        val beans = listOf(bean("consumer", "com.example.core.Consumer"))
        val injections = listOf(
            injection("com.example.core.Consumer", "port", "com.example.core.Port", lazy = false),
        )
        val classIndex = listOf(
            classEntry("com.example.core.Consumer"),
            classEntry("com.example.core.Port", isInterface = true),
        )

        assertMissingBean(analyze(beans, injections, classIndex), "未声明时必须报 missing-bean（前置对照）")

        val report = StaticDiagnosisEngine.analyze(
            ":plugin",
            index(beans, injections, classIndex),
            projectProperties = mapOf("taboolib.ioc.manualBeans" to "COM.Example.Core.PORT"),
        )
        assertFalse(
            report.diagnostics.any { it.rule == "missing-bean" },
            "仅大小写不同不应导致声明静默失效",
        )
    }

    /**
     * 声明**不得**压掉「泛型实参不匹配」这条 ERROR：它的语法是纯 FQCN 列表，无法表达泛型实参，
     * 因此没有能力消除该歧义，让声明顺带放过它属于静默吞掉硬错误。
     */
    @Test
    @DisplayName("手动 Bean 声明：不放行泛型实参不匹配的硬错误")
    fun manualBeanDeclarationDoesNotSuppressGenericMismatch() {
        val report = StaticDiagnosisEngine.analyze(
            ":test",
            index(
                beans = listOf(bean("impl", "com.example.Impl")),
                injections = listOf(
                    injection("com.example.Consumer", "service", "com.example.Port", lazy = false)
                        .copy(dependencyGenericType = "com.example.Port<java.lang.Long>"),
                ),
                classIndex = listOf(
                    classEntry("com.example.Port", isInterface = true),
                    classEntry("com.example.Impl").copy(
                        interfaceNames = listOf("com.example.Port"),
                        genericSuperTypes = listOf("com.example.Port<java.lang.String>"),
                    ),
                ),
            ),
            projectProperties = mapOf("taboolib.ioc.manualBeans" to "com.example.Port"),
        )
        val missingBean = report.diagnostics.filter { it.rule == "missing-bean" }

        assertEquals(1, missingBean.size, "泛型实参不匹配必须照常报出")
        assertEquals(
            DiagnosticSeverity.ERROR,
            missingBean.single().severity,
            "纯 FQCN 声明无法表达泛型实参，不得顺带压掉这条硬错误",
        )
        // 钉死「确实命中泛型分支」：否则该用例可能因为走了「压根没有候选」那条分支而通过，
        // 而那正是声明本应放行的场景——两者结论相反，必须区分。
        assertTrue(
            missingBean.single().message.contains("类型实参"),
            "必须走泛型实参不匹配分支，而不是「没有候选」分支；实际消息：${missingBean.single().message}",
        )
        assertTrue(
            missingBean.single().candidateBeans.isNotEmpty(),
            "泛型分支的候选非空（候选在本地，只是实参不符）",
        )
    }

    /**
     * `named-bean-type-mismatch` **刻意不参与降级**：它的候选恒非空（同名 Bean 已在本地），
     * 属可本地判定的事实,不该被可见性维度掩盖。
     *
     * 钉死这条是有价值的：一旦有人把它加回降级集合，子模块会静默放过一个真实的类型错误。
     */
    @Test
    @DisplayName("可见性受限：named-bean-type-mismatch 不被降级（候选恒在本地）")
    fun namedBeanTypeMismatchIsNotDowngradedWhenScanVisibilityLimited() {
        val beans = listOf(bean("myBean", "com.example.OtherService"))
        val injections = listOf(
            injection("com.example.Consumer", "svc", "com.example.ServiceA", lazy = false)
                .copy(qualifierName = "myBean"),
        )
        val classIndex = listOf(
            classEntry("com.example.Consumer"),
            classEntry("com.example.ServiceA", isInterface = true),
            classEntry("com.example.OtherService"),
        )

        val limited = StaticDiagnosisEngine.analyze(
            ":core",
            index(beans, injections, classIndex),
            limitedScanVisibility = true,
        )
        val diagnostic = limited.diagnostics.single { it.rule == "named-bean-type-mismatch" }

        assertTrue(diagnostic.candidateBeans.isNotEmpty(), "前提：同名 Bean 已在本地，候选非空")
        assertEquals(
            DiagnosticSeverity.ERROR,
            diagnostic.severity,
            "同名 Bean 已在本地，类型不符是本地可判定的真实错误，不得借可见性降级放过",
        )
        assertFalse(diagnostic.visibilityDegraded, "不得带降级标记")
        assertTrue(limited.visibilityDegradations.isEmpty(), "不得产生降级记录")
    }
}