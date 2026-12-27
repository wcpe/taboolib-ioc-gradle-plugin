package top.wcpe.taboolib.ioc.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.UnknownTaskException
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.language.base.plugins.LifecycleBasePlugin
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Jar
import top.wcpe.taboolib.ioc.gradle.analysis.AnalyzeTaboolibIocBeansTask
import top.wcpe.taboolib.ioc.gradle.backend.BackendConfigurationResult
import top.wcpe.taboolib.ioc.gradle.backend.collectBackendVerification
import top.wcpe.taboolib.ioc.gradle.backend.PackagingBackend
import top.wcpe.taboolib.ioc.gradle.backend.PackagingBackendId
import top.wcpe.taboolib.ioc.gradle.backend.StandaloneBackend
import top.wcpe.taboolib.ioc.gradle.backend.TabooLibBackend
import top.wcpe.taboolib.ioc.gradle.model.ResolvedIocConfiguration
import top.wcpe.taboolib.ioc.gradle.model.ProjectDependencySpec
import top.wcpe.taboolib.ioc.gradle.weaving.PlanTaboolibIocAopTask
import top.wcpe.taboolib.ioc.gradle.weaving.WEAVE_PLAN_RELATIVE_PATH
import top.wcpe.taboolib.ioc.gradle.task.TaboolibIocDoctorTask
import top.wcpe.taboolib.ioc.gradle.task.VerifyTaboolibIocTask
import top.wcpe.taboolib.ioc.gradle.weaving.WeaveTaboolibIocAopTask
import java.io.File

class TaboolibIocPlugin : Plugin<Project> {

    override fun apply(project: Project) {
        val extension = project.extensions.create("taboolibIoc", TaboolibIocExtension::class.java)
        applyConventions(project, extension)

        val resolver = TaboolibIocResolver(project, extension)
        val analysisTask = registerAnalysisTask(project, extension, resolver)
        attachIndexToJar(project, analysisTask)
        val planTask = registerPlanTask(project, extension)
        val weaveTask = registerWeaveTask(project, extension)
        weaveTask.configure { it.mustRunAfter(analysisTask) }
        attachWeavingHooks(project, weaveTask)
        // 关键顺序 `plan → analyze → weave`：**仅 `weaving=true` 时**建立计划依赖边与顺序，
        // `weaving=false` 时任务图与既有行为逐字一致（plan 任务 `enabled=false`，不加任何依赖）。
        //
        // 求值点必须与「`weaving` 的最终值」对齐：`weaving` 是惰性 convention（任务执行期才读），
        // 而 `afterEvaluate` 只是配置期的**某一个**瞬间。消费方在自己的 `afterEvaluate {}` 里打开
        // weaving 时，本插件的 `afterEvaluate` 早已读过 false，就会留下「weaving=true 但没有织入计划」
        // 的静默不一致（诊断按保守语义不抑制，且没有任何提示）。
        // `projectsEvaluated` 在所有工程的 `afterEvaluate` 之后、任务图计算之前触发，是配置期最后一个
        // 能读到扩展最终值的观测点：既不会漏掉晚到的开关，也不会晚到错过依赖边收集。
        project.gradle.projectsEvaluated {
            if (extension.weaving.getOrElse(false)) {
                analysisTask.configure { task ->
                    task.mustRunAfter(planTask)
                    // 计划文件在 `-x planTaboolibIocAop` / `enabled=false` 时永不产出，
                    // 因此 analyze 侧必须用「允许缺失」的输入形态接收（缺失即视为无计划）：
                    // 否则 Gradle 抛出的「输入文件不存在」会把真实原因（计划任务被排除）掩盖成输入缺失。
                    task.weavePlanFile.set(planTask.flatMap { it.reportFile })
                }
                weaveTask.configure { task ->
                    task.mustRunAfter(planTask)
                    task.planFile.set(planTask.flatMap { it.reportFile })
                }
            }
        }
        val doctorTask = registerDoctorTask(project)
        val verifyTask = registerVerifyTask(project)
        registerDependencyHooks(project, extension, resolver)

        project.afterEvaluate {
            val backend = backendFor(extension.backend.get())
            // 解析结果与后端接管结果只在本回调内使用（任务输入在此固化），无需提前声明。
            val resolvedConfiguration = runCatching { resolver.resolve() }
            val backendResult = if (!extension.autoTakeover.get()) {
                BackendConfigurationResult(
                    configured = false,
                    message = "taboolibIoc.autoTakeover=false，已跳过自动接管。",
                )
            } else {
                resolvedConfiguration.fold(
                    onSuccess = { configuration -> backend.configure(project, resolver, configuration) },
                    onFailure = { throwable ->
                        BackendConfigurationResult(
                            configured = false,
                            message = throwable.message ?: "IoC 配置解析失败。",
                        )
                    },
                )
            }
            // 诊断与校验任务的输入在此固化：执行阶段不再触碰 Project/resolver，
            // 任务状态才能被 Gradle 配置缓存序列化。
            applyDoctorInputs(doctorTask, extension, resolver, resolvedConfiguration, backendResult)
            applyVerificationInputs(verifyTask, extension, resolver, resolvedConfiguration, backendResult)
            applyAnalysisInputs(analysisTask, resolver, resolvedConfiguration)
            attachVerificationHooks(project, verifyTask)
        }
    }

    private fun applyConventions(project: Project, extension: TaboolibIocExtension) {
        extension.autoTakeover.convention(readBooleanProperty(project, "taboolib.ioc.auto-takeover") ?: true)
        extension.backend.convention(
            PackagingBackendId.parse(project.providers.gradleProperty("taboolib.ioc.backend").orNull)
                ?: PackagingBackendId.TABOOLIB,
        )
        extension.iocVersion.convention(
            project.provider {
                readStringProperty(project, TaboolibIocResolver.IOC_VERSION_PROPERTY)
                    ?: defaultIocVersion()
            },
        )
        extension.weaving.convention(
            readBooleanProperty(project, "taboolib.ioc.weaving") ?: false,
        )
        extension.analysisFailOnError.convention(
            readBooleanProperty(project, "taboolib.ioc.analysis.fail-on-error") ?: true,
        )
        extension.analysisFailOnWarning.convention(
            readBooleanProperty(project, "taboolib.ioc.analysis.fail-on-warning") ?: false,
        )
    }

    private fun registerDoctorTask(
        project: Project,
    ): TaskProvider<TaboolibIocDoctorTask> {
        return project.tasks.register("taboolibIocDoctor", TaboolibIocDoctorTask::class.java) { task ->
            task.group = "taboolib ioc"
            task.description = "Prints the resolved Taboolib IoC backend, dependency and relocation diagnostics."
        }
    }

    private fun registerVerifyTask(
        project: Project,
    ): TaskProvider<VerifyTaboolibIocTask> {
        return project.tasks.register("verifyTaboolibIoc", VerifyTaboolibIocTask::class.java) { task ->
            task.group = "taboolib ioc"
            task.description = "Verifies that Taboolib IoC auto takeover is configured before packaging tasks run."
        }
    }

    /**
     * 把诊断文本固化到 doctor 任务。
     *
     * 原先的打印逻辑写在 `doLast` 闭包里，闭包捕获了 Project，任务状态因此无法被
     * Gradle 配置缓存序列化；现在改为配置阶段生成文本、执行阶段只输出。
     */
    private fun applyDoctorInputs(
        doctorTask: TaskProvider<TaboolibIocDoctorTask>,
        extension: TaboolibIocExtension,
        resolver: TaboolibIocResolver,
        resolution: Result<ResolvedIocConfiguration>,
        backendResult: BackendConfigurationResult,
    ) {
        val lines = mutableListOf<String>()
        lines += "[taboolibIocDoctor] backend = ${extension.backend.get()}"
        lines += "[taboolibIocDoctor] autoTakeover = ${extension.autoTakeover.get()}"
        lines += "[taboolibIocDoctor] taboolibApplied = ${resolver.isTaboolibPluginApplied()}"
        lines += "[taboolibIocDoctor] taboolibSubproject = ${resolver.isTaboolibSubproject()}"
        lines += "[taboolibIocDoctor] taboolibShared = ${resolver.isTaboolibShared()}"
        resolution.onSuccess { configuration ->
            lines += "[taboolibIocDoctor] dependency = ${configuration.dependencySpec.displayName}"
            resolver.resolveTestDependencySpec(configuration.dependencySpec)?.let { testDependencySpec ->
                lines += "[taboolibIocDoctor] testDependency = ${testDependencySpec.displayName}"
            }
            lines += "[taboolibIocDoctor] relocation = ${configuration.sourcePackage} -> " +
                "${configuration.targetPackage.relocationTarget} (${configuration.targetPackage.source})"
        }.onFailure { failure ->
            lines += "[taboolibIocDoctor] resolution = FAILED: ${failure.message}"
        }
        lines += "[taboolibIocDoctor] configured = ${backendResult.configured}"
        lines += "[taboolibIocDoctor] message = ${backendResult.message}"
        doctorTask.configure { task -> task.diagnosticLines.set(lines) }
    }

    private fun applyVerificationInputs(
        verifyTask: TaskProvider<VerifyTaboolibIocTask>,
        extension: TaboolibIocExtension,
        resolver: TaboolibIocResolver,
        resolution: Result<ResolvedIocConfiguration>,
        backendResult: BackendConfigurationResult,
    ) {
        verifyTask.configure { task ->
            task.autoTakeover.set(extension.autoTakeover)
            task.backendConfigured.set(backendResult.configured)
            task.backendMessage.set(backendResult.message)
            resolution.exceptionOrNull()?.let { failure ->
                task.resolutionFailureMessage.set(failure.message ?: failure.javaClass.simpleName)
            }
            resolution.getOrNull()?.let { configuration ->
                // 快照只能在配置阶段采集（relocate 实际值此刻才可读），执行阶段只做判定。
                val snapshot = collectBackendVerification(resolver, configuration)
                task.backendId.set(configuration.backendId)
                task.taboolibPluginApplied.set(snapshot.taboolibPluginApplied)
                task.skipBecauseSubproject.set(snapshot.skipBecauseSubproject)
                task.sharedTabooLib.set(snapshot.sharedTabooLib)
                task.sourcePackage.set(snapshot.sourcePackage)
                task.expectedRelocation.set(snapshot.expectedRelocation)
                // 读不到实际 relocate 时不设置该属性（@Optional），执行阶段据此判定为「尚未生效」。
                snapshot.actualRelocation?.let { actual -> task.actualRelocation.set(actual) }
            }
        }
    }

    /**
     * 把「本工程是否为 Taboolib 子模块」固化到诊断任务。
     *
     * 子模块（`taboolib.subproject = true`）的扫描根**天然看不到其他被一并打包的模块**，
     * 因此依赖可见性类诊断（`missing-bean` 等）会假阳性阻断构建。这里把该事实传给任务，
     * 由引擎据此降级这些规则（见 `StaticDiagnosisEngine` 的 `limitedScanVisibility`）——
     * 注意是**降级而非跳过**：结构性规则在本模块内仍可判定，必须保持拦截。
     *
     * 该快照必须在配置阶段采集：执行阶段读 `Task.project` 会破坏配置缓存可序列化性。
     */
    private fun applyAnalysisInputs(
        analysisTask: TaskProvider<AnalyzeTaboolibIocBeansTask>,
        resolver: TaboolibIocResolver,
        resolution: Result<ResolvedIocConfiguration>,
    ) {
        // 与 verify / doctor 使用同一份快照口径，避免两处结论不一致。
        // 解析失败时退回 resolver 兜底，保证执行阶段仍能取到正确的可见性事实。
        // 快照来源字段仍叫 `skipBecauseSubproject`（组装/校验层是真跳过），
        // 但传给本任务时语义是「扫描根可见性受限」，故此处按任务的属性名命名，避免误读成跳过。
        val limitedScanVisibility = resolution.getOrNull()?.skipBecauseSubproject
            ?: resolver.isTaboolibSubproject()
        analysisTask.configure { task ->
            task.limitedScanVisibility.set(limitedScanVisibility)
        }
    }

    private fun registerAnalysisTask(
        project: Project,
        extension: TaboolibIocExtension,
        resolver: TaboolibIocResolver,
    ): TaskProvider<AnalyzeTaboolibIocBeansTask> {
        val taskProvider = project.tasks.register("analyzeTaboolibIocBeans", AnalyzeTaboolibIocBeansTask::class.java) { task ->
            task.group = "taboolib ioc"
            task.description = "Builds bean and injection indexes from compiled classes and writes a static diagnosis report."
            task.reportFile.convention(project.layout.buildDirectory.file("reports/taboolib-ioc/static-diagnosis.json"))
            // 运行期索引写进 Kotlin 资源输出目录：现有打包流程会把它当资源一并收进 jar，
            // 无需额外 copy 任务。该目录是 java-base 的标准贡献目录之一，对纯 Java 工程也生效
            //（indexFile 本身 `@Optional`，目录不存在时仅是未产出，不影响构建）。
            task.indexFile.convention(
                project.layout.buildDirectory.file("classes/kotlin/main/META-INF/taboolib-ioc/index-v1.txt"),
            )
            // 仅写到 classes 目录还不够：索引要进 jar，得让打包任务知道自己是它的消费者。
            //
            // 之前只写了 convention 就收工，后果是 `clean` 之后直接 `:plugin:jar` 拿到的
            // jar 里索引只有版本行（而且 `--rerun-tasks` 不会补上，因为 jar 不认识这个文件）：
            // 运行期读到的是一份「有索引但零组件」的空文件，比「没有索引」更危险 ——
            // 后者会自动回退反射扫描，前者会让容器以为「这个插件没有任何组件」。
            //
            // 用 `dependsOn` 而不是 `inputs.file`：索引本就在 main 的输出目录（classes/...）里，
            // 已随 classesDirs 进入 jar 的内容；这里缺的只是「先跑分析任务」这条顺序边。
            //
            // 接线动作放到 `attachIndexToJar`，由 apply() 顶层注册（见调用处）。
            // 工程路径必须在配置阶段固化：执行阶段读 Task.project 会破坏配置缓存。
            task.projectPath.set(project.path)
            task.failOnError.convention(extension.analysisFailOnError)
            task.failOnWarning.convention(extension.analysisFailOnWarning)
            // 诊断任务必须感知织入开关，才能对 AOP 规则做条件化（用 convention 保持可覆盖、惰性）。
            task.weaving.convention(extension.weaving)
            task.projectPropertiesInput.convention(
                project.provider {
                    project.properties.entries.mapNotNull { (key, value) ->
                        val strKey = key.toString()
                        if (value == null) strKey to "null"
                        else {
                            val strValue = try {
                                value.toString()
                            } catch (_: Throwable) {
                                value.javaClass.name
                            }
                            strKey to strValue
                        }
                    }.toMap()
                },
            )
        }

        project.pluginManager.withPlugin("java-base") {
            val javaExtension = project.extensions.findByType(JavaPluginExtension::class.java) ?: return@withPlugin
            val mainSourceSet = javaExtension.sourceSets.findByName("main") ?: return@withPlugin
            taskProvider.configure { task ->
                task.classDirectories.from(mainSourceSet.output.classesDirs)
                task.dependencyArtifacts.from(mainSourceSet.compileClasspath)
                task.sourceDirectories.from(mainSourceSet.allSource.srcDirs)
                task.dependsOn(project.tasks.named(mainSourceSet.classesTaskName))
                task.dependsOn(mainSourceSet.compileClasspath)
            }
            project.tasks.named(LifecycleBasePlugin.CHECK_TASK_NAME).configure { task ->
                task.dependsOn(taskProvider)
            }
        }

        withTaboolibPlugin(project) {
            project.configurations.matching { it.name == TaboolibIocResolver.TABOO_CONFIGURATION_NAME }.all { configuration ->
                taskProvider.configure { task ->
                    task.dependencyArtifacts.from(configuration)
                    task.dependsOn(configuration.buildDependencies)
                }
            }
        }

        project.afterEvaluate {
            val resolution = runCatching { resolver.resolve() }.getOrNull() ?: return@afterEvaluate
            val dependencySpec = resolution.dependencySpec
            if (dependencySpec !is ProjectDependencySpec) {
                return@afterEvaluate
            }
            val dependencyProject = project.findProject(dependencySpec.path) ?: return@afterEvaluate
            val javaExtension = dependencyProject.extensions.findByType(JavaPluginExtension::class.java) ?: return@afterEvaluate
            val mainSourceSet = javaExtension.sourceSets.findByName("main") ?: return@afterEvaluate
            taskProvider.configure { task ->
                task.classDirectories.from(mainSourceSet.output.classesDirs)
                task.sourceDirectories.from(mainSourceSet.allSource.srcDirs)
                task.dependsOn(dependencyProject.tasks.named(mainSourceSet.classesTaskName))
            }
        }
        attachProjectDependencySources(project, taskProvider)
        return taskProvider
    }

    private fun attachProjectDependencySources(project: Project, taskProvider: TaskProvider<AnalyzeTaboolibIocBeansTask>) {
        project.gradle.projectsEvaluated {
            val sourcesByArtifactFile = collectProjectDependencySources(project)
            taskProvider.configure { task ->
                // 只保留实际扫描工件的源码；映射闭包仅捕获文件快照，不能携带工程或配置对象。
                task.sourceDirectories.from(task.dependencyArtifacts.elements.map { artifacts ->
                    // `@InputFiles` 的 RELATIVE 指纹对顺序不敏感，而 `elements` 的迭代序来自 Set：
                    // 先显式排序再 distinct，结果才与迭代序无关，避免「输入指纹相同、报告却不同」污染构建缓存。
                    artifacts.flatMap { artifact ->
                        sourcesByArtifactFile[artifact.asFile.absoluteFile.normalize()].orEmpty()
                    }.sortedBy { it.path }.distinct()
                })
            }
        }
    }

    private fun collectProjectDependencySources(project: Project): Map<File, List<File>> {
        val pending = ArrayDeque<Project>()
        pending.add(project)
        val visited = mutableSetOf<String>()
        val sourcesByArtifactFile = linkedMapOf<File, List<File>>()
        while (pending.isNotEmpty()) {
            val dependencyProject = pending.removeFirst()
            if (!visited.add(dependencyProject.path)) continue
            sourcesByArtifactFile.putAll(mainSourceArtifacts(dependencyProject))
            pending.addAll(declaredProjectDependencies(dependencyProject))
        }
        // 可诊断性：工件→源码映射一旦未命中就**完全静默**，而后果是跨模块字段被误报
        // missing-inject-annotation（ERROR，默认阻断构建），用户极难归因。这里在 --info 下
        // 给出被索引的工件数，让「0 个工件」这类明显失效至少能被看见。
        // 精确列出「哪些 artifact 未命中」需要解析消费方类路径，会破坏配置缓存期的惰性，故未做。
        project.logger.info(
            "[taboolibIoc] 已为 ${sourcesByArtifactFile.size} 个依赖工件建立源码映射；" +
                "未命中的工件不会补入源码，其注入点将缺少定位（见 README 的依赖源码补齐说明）。",
        )
        return sourcesByArtifactFile.toMap()
    }

    private fun mainSourceArtifacts(project: Project): Map<File, List<File>> {
        val javaExtension = project.extensions.findByType(JavaPluginExtension::class.java) ?: return emptyMap()
        val mainSourceSet = javaExtension.sourceSets.findByName("main") ?: return emptyMap()
        val sources = mainSourceSet.allSource.srcDirs.map { it.absoluteFile.normalize() }
        val artifacts = mainSourceSet.output.classesDirs.files.toMutableSet()
        // 惰性访问 jar 任务：`named` 返回 provider 而不是任务实例，因此查找本身不实现任务；
        // 但下面求值 provider 时**有意 realize** jar 任务 —— 工件→源码映射必须提前知道 jar 的落盘路径，
        // 该路径由 Jar 任务的 archiveFile 提供，无法在不实现任务的前提下推断（archiveFileName 可被改写）。
        // 仅吞掉「没有 jar 任务」（未应用 java 插件的工程）：任务存在但配置动作报错时必须照常冒泡。
        val jarArchiveFile = try {
            project.tasks.named("jar", Jar::class.java).flatMap { it.archiveFile }.orNull
        } catch (_: UnknownTaskException) {
            null
        }
        jarArchiveFile?.asFile?.let(artifacts::add)
        return artifacts.associate { it.absoluteFile.normalize() to sources }
    }

    private fun declaredProjectDependencies(project: Project): List<Project> {
        val mainSourceSet = project.extensions.findByType(JavaPluginExtension::class.java)?.sourceSets?.findByName("main")
        val configurationNames = listOfNotNull(mainSourceSet?.compileClasspathConfigurationName,
            TaboolibIocResolver.TABOO_CONFIGURATION_NAME)
        return configurationNames.flatMap { name ->
            project.configurations.findByName(name)?.allDependencies?.withType(ProjectDependency::class.java)
                ?.mapNotNull { dependency ->
                    // Gradle 8.9 与 9.x 的项目依赖路径 API 互斥，读取统一收敛到 ReflectionSupport。
                    ReflectionSupport.projectDependencyPath(dependency)?.let(project::findProject)
                }.orEmpty()
        }
    }

    private fun withTaboolibPlugin(project: Project, action: () -> Unit) {
        var invoked = false
        TaboolibIocResolver.TABOOLIB_PLUGIN_IDS.forEach { pluginId ->
            project.pluginManager.withPlugin(pluginId) {
                if (!invoked) {
                    invoked = true
                    action()
                }
            }
        }
    }

    private fun registerDependencyHooks(
        project: Project,
        extension: TaboolibIocExtension,
        resolver: TaboolibIocResolver,
    ) {
        withTaboolibPlugin(project) {
            project.configurations.matching { it.name == TaboolibIocResolver.TABOO_CONFIGURATION_NAME }.all { configuration ->
                configuration.withDependencies {
                    if (!extension.autoTakeover.get()) {
                        return@withDependencies
                    }

                    val resolved = runCatching { resolver.resolve() }.getOrElse {
                        return@withDependencies
                    }
                    if (resolved.backendId != PackagingBackendId.TABOOLIB || resolved.skipBecauseSubproject) {
                        return@withDependencies
                    }

                    TabooLibBackend.ensureDependency(project, configuration, resolved.dependencySpec)
                }
            }

            project.pluginManager.withPlugin("java-base") {
                project.configurations.matching { it.name == "testImplementation" }.all { configuration ->
                    configuration.withDependencies {
                        if (!extension.autoTakeover.get()) {
                            return@withDependencies
                        }

                        val resolved = runCatching { resolver.resolve() }.getOrElse {
                            return@withDependencies
                        }
                        if (resolved.backendId != PackagingBackendId.TABOOLIB || resolved.skipBecauseSubproject) {
                            return@withDependencies
                        }

                        val testDependencySpec = resolver.resolveTestDependencySpec(resolved.dependencySpec)
                            ?: return@withDependencies
                        TabooLibBackend.ensureTestDependency(project, configuration, testDependencySpec)
                    }
                }
            }
        }
    }

    /**
     * 主源集编译输出的**惰性**文件集合。
     *
     * 惰性解析：插件可能被应用在尚未启用 java 插件的工程上（例如单测的 ProjectBuilder），
     * 此时直接取 JavaPluginExtension/sourceSets 会抛异常。classesDirs 自带 builtBy，
     * 解析时机在任务图计算阶段，任务依赖仍会被自动推断。
     */
    private fun mainClassesDirs(project: Project): Any = project.files(
        java.util.concurrent.Callable {
            project.extensions.findByType(JavaPluginExtension::class.java)
                ?.sourceSets
                ?.findByName("main")
                ?.output
                ?.classesDirs
        }
    )

    /**
     * 织入计划任务（`planTaboolibIocAop`）：对原始字节码跑 [AopWeaver.plan]，产出 `aop-weave-plan.json`。
     *
     * 默认由扩展属性 `weaving` 设置 `Task.enabled`：`weaving=false` 时直接 SKIPPED，任务图零改动。
     * 输出文件被 `analyzeTaboolibIocBeans` 消费（抑制判据的**唯一事实来源**）。
     */
    private fun registerPlanTask(
        project: Project,
        extension: TaboolibIocExtension,
    ): TaskProvider<PlanTaboolibIocAopTask> {
        return project.tasks.register("planTaboolibIocAop", PlanTaboolibIocAopTask::class.java) { task ->
            task.group = "taboolib ioc"
            task.description = "Computes which classes/methods will be woven by the compile-time AOP weaver for diagnosis."
            // 用 Gradle 原生 enabled：关闭时任务直接 SKIPPED，不进 TaskAction
            task.enabled = extension.weaving.get()
            task.classDirectories.from(mainClassesDirs(project))
            task.reportFile.convention(project.layout.buildDirectory.file(WEAVE_PLAN_RELATIVE_PATH))
        }
    }

    /**
     * 把 `verifyTaboolibIoc` 挂到打包任务（jar / assemble / build）之前。
     *
     * 应用顺序守护：
     * - 若消费方在任一受支持的 TabooLib 插件 **之后**才 apply 本插件，`afterEvaluate` 中
     *   taboolib 的 relocate 可能尚未写回、或本插件的配置回调晚于打包任务注册时机，
     *   此时 verify 会因「relocate 未生效」误报失败。
     * - 因此这里不硬绑定任务依赖，而是通过 [project.afterEvaluate] 里的
     *   `resolvedConfiguration` 判定：仅当自动接管**确实已生效**（backend 已 configured、
     *   且非 subproject 跳过）时才挂依赖；否则在 verify 内部优雅跳过并打印诊断。
     * - 同时显式要求 taboolib 插件已应用（否则给出明确错误而非静默通过）。
     */
    private fun registerWeaveTask(
        project: Project,
        extension: TaboolibIocExtension,
    ): TaskProvider<WeaveTaboolibIocAopTask> {
        return project.tasks.register("weaveTaboolibIocAop", WeaveTaboolibIocAopTask::class.java) { task ->
            task.group = "taboolib ioc"
            task.description = "Weaves AOP advice into matched methods at build time (works for concrete classes)."
            // 用 Gradle 原生 enabled：关闭时任务直接 SKIPPED，不进 TaskAction
            task.enabled = extension.weaving.get()
            task.classDirectories.from(mainClassesDirs(project))
        }
    }

    /** 织入必须早于打包任务（jar / assemble / build / taboolibMainTask）。 */
    private fun attachWeavingHooks(project: Project, weaveTask: TaskProvider<WeaveTaboolibIocAopTask>) {
        val guardedTaskNames = setOf("jar", "assemble", "build", "taboolibMainTask")
        project.tasks.matching { it.name in guardedTaskNames }.configureEach { task ->
            task.dependsOn(weaveTask)
        }
    }

    private fun attachVerificationHooks(project: Project, verifyTask: TaskProvider<VerifyTaboolibIocTask>) {
        val guardedTaskNames = setOf("jar", "assemble", "build")
        // 通过 matching + configureEach 延迟到任务真正注册后再绑定，避免顺序敏感。
        project.tasks.matching { it.name in guardedTaskNames }.configureEach { task ->
            // 仅在自动接管已生效时绑定校验，避免「插件已应用但接管未生效」的误报阻断打包。
            if (isTakeoverEffective(project)) {
                task.dependsOn(verifyTask)
            }
        }
    }

    /**
     * 判断当前工程的 IoC 自动接管是否已实际生效（可安全执行 relocate 校验）。
     * 读取 [Project.getExtensions] 上的 taboolibIoc 扩展配置与 taboolib 插件状态。
     */
    private fun isTakeoverEffective(project: Project): Boolean {
        val extension = project.extensions.findByType(TaboolibIocExtension::class.java) ?: return false
        if (!extension.autoTakeover.getOrElse(true)) {
            return false
        }
        // 未应用 taboolib 插件时接管无法完成，交由 verify 内部给出明确错误。
        if (!TaboolibIocResolver.TABOOLIB_PLUGIN_IDS.any(project.pluginManager::hasPlugin)) {
            return true
        }
        val resolver = TaboolibIocResolver(project, extension)
        return !resolver.isTaboolibSubproject()
    }

    private fun backendFor(backendId: PackagingBackendId): PackagingBackend {
        return when (backendId) {
            PackagingBackendId.TABOOLIB -> TabooLibBackend
            PackagingBackendId.STANDALONE -> StandaloneBackend
        }
    }

    private fun readBooleanProperty(project: Project, name: String): Boolean? {
        return project.providers.gradleProperty(name)
            .orNull
            ?.trim()
            ?.takeUnless { it.isEmpty() }
            ?.toBooleanStrictOrNull()
    }

    private fun readStringProperty(project: Project, name: String): String? {
        val gradleProperty = project.providers.gradleProperty(name)
            .orNull
            ?.trim()
            ?.takeUnless { it.isEmpty() }
        if (gradleProperty != null) {
            return gradleProperty
        }
        return project.findProperty(name)
            ?.toString()
            ?.trim()
            ?.takeUnless { it.isEmpty() }
    }

    /**
     * 把「先跑分析任务」这条顺序边接到打包任务上。
     *
     * ## 为何不在 `registerAnalysisTask` 里直接接线
     *
     * 那里传进去的 `configure` 动作跑在「正在配置 analyze 任务」的上下文里。
     * 在该上下文里再去 configure 另一个任务（jar），Gradle 会直接报
     * `NamedDomainObjectProvider.configure(...) cannot be executed in the current context`。
     * 换成 `projectsEvaluated{}` 也一样：那个回调本身也是在任务配置期才注册的，
     * 已经赶不上任务图计算。
     *
     * 所以只能放在 `apply()` 顶层、任务注册完但配置还未开始的那个时机建立依赖边。
     *
     * ## 为何必须建立这条边
     *
     * 索引文件写在 `classes/kotlin/main/META-INF/taboolib-ioc/`（main 的输出目录，随
     * classesDirs 进 jar）。若不管好顺序，`clean` 后直接 `:plugin:jar` 会得到一份
     * **只有版本行、零组件**的索引。那比「没有索引」更危险：没有索引会自动回退反射扫描，
     * 而空索引会让容器确信「这个插件没有任何组件」，于是所有注入静默失效。
     */
    private fun attachIndexToJar(project: Project, analysisTask: TaskProvider<AnalyzeTaboolibIocBeansTask>) {
        // 未应用 java 插件的工程没有 jar 任务，直接跳过（本插件可以单独应用于纯分析场景）。
        project.tasks.withType(Jar::class.java).configureEach { jarTask ->
            jarTask.dependsOn(analysisTask)
        }
    }

    private fun defaultIocVersion(): String {
        return TaboolibIocPluginVersionLocator.resolveBundledVersion()
            ?: TaboolibIocResolver.DEFAULT_IOC_VERSION
    }
}