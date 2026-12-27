package top.wcpe.taboolib.ioc.gradle.backend

import org.gradle.api.Project
import org.gradle.api.artifacts.ExternalDependency
import org.gradle.api.artifacts.ProjectDependency
import top.wcpe.taboolib.ioc.gradle.ReflectionSupport
import top.wcpe.taboolib.ioc.gradle.TaboolibIocConfigurationException
import top.wcpe.taboolib.ioc.gradle.TaboolibIocResolver
import top.wcpe.taboolib.ioc.gradle.model.IocDependencySpec
import top.wcpe.taboolib.ioc.gradle.model.ModuleDependencySpec
import top.wcpe.taboolib.ioc.gradle.model.ProjectDependencySpec
import top.wcpe.taboolib.ioc.gradle.model.ResolvedIocConfiguration

internal object TabooLibBackend : PackagingBackend {

    override val id: PackagingBackendId = PackagingBackendId.TABOOLIB

    override fun configure(
        project: Project,
        resolver: TaboolibIocResolver,
        configuration: ResolvedIocConfiguration,
    ): BackendConfigurationResult {
        if (!resolver.isTaboolibPluginApplied()) {
            return BackendConfigurationResult(
                configured = false,
                message = "当前工程未应用 ${TaboolibIocResolver.TABOOLIB_PLUGIN_IDS_DISPLAY}。请先 apply 其中一个受支持的 TabooLib Gradle 插件，再启用 Taboolib IoC 自动接管。",
            )
        }

        if (configuration.skipBecauseSubproject) {
            return BackendConfigurationResult(
                configured = false,
                message = "检测到 taboolib.subproject=true，当前项目已被视为子模块，已跳过自动依赖注入与 relocate。",
            )
        }

        val tabooConfiguration = resolver.locateTabooConfiguration()
            ?: return BackendConfigurationResult(
                configured = false,
                message = "已应用 ${TaboolibIocResolver.TABOOLIB_PLUGIN_IDS_DISPLAY}，但未找到 taboo 配置。请确认使用的是受支持的 TabooLib Gradle 插件版本。",
            )
        val taboolibExtension = resolver.locateTaboolibExtension()
            ?: return BackendConfigurationResult(
                configured = false,
                message = "已应用 ${TaboolibIocResolver.TABOOLIB_PLUGIN_IDS_DISPLAY}，但未找到 taboolib 扩展对象。请确认插件应用顺序与版本。",
            )

        ensureRelocation(taboolibExtension, resolver, configuration)
        if (configuration.dependencySpec is ProjectDependencySpec) {
            ensureProjectDependencyTaskDependency(project, configuration.dependencySpec)
        }

        project.logger.lifecycle(
            "Taboolib IoC 已接管 ${project.path}: ${configuration.dependencySpec.displayName}, " +
                "${configuration.sourcePackage} -> ${configuration.targetPackage.relocationTarget}",
        )
        return BackendConfigurationResult(
            configured = true,
            message = "已通过 TabooLib 后端注册 IoC 依赖接管与 relocate。",
        )
    }

    override fun verify(input: BackendVerificationInput) {
        if (!input.taboolibPluginApplied) {
            throw TaboolibIocConfigurationException(
                "当前工程未应用 ${TaboolibIocResolver.TABOOLIB_PLUGIN_IDS_DISPLAY}，无法完成 IoC 打包接管。请先 apply 其中一个受支持的 TabooLib Gradle 插件。",
            )
        }
        // 子模块跳过接管属于预期行为，直接通过；跳过日志由校验任务负责输出。
        if (input.skipBecauseSubproject) {
            return
        }

        val namespaceConflict = findSharedRelocationNamespaceConflict(
            source = input.sourcePackage,
            target = input.expectedRelocation,
            sharedTabooLib = input.sharedTabooLib,
        )
        if (namespaceConflict != null) {
            throw TaboolibIocConfigurationException(namespaceConflict)
        }

        if (input.actualRelocation != input.expectedRelocation) {
            throw TaboolibIocConfigurationException(
                "IoC relocate 尚未生效。期望 ${input.sourcePackage} -> ${input.expectedRelocation}，" +
                    "实际为 ${input.actualRelocation ?: "<missing>"}。",
            )
        }
    }

    internal fun ensureDependency(
        project: Project,
        tabooConfiguration: org.gradle.api.artifacts.Configuration,
        dependencySpec: IocDependencySpec,
    ) {
        if (hasSameDependency(tabooConfiguration, dependencySpec)) {
            return
        }

        when (dependencySpec) {
            is ModuleDependencySpec -> {
                detectModuleDependencyConflict(tabooConfiguration, dependencySpec)
                project.dependencies.add(TaboolibIocResolver.TABOO_CONFIGURATION_NAME, dependencySpec.displayName)
            }

            is ProjectDependencySpec -> {
                detectProjectDependencyConflict(tabooConfiguration, dependencySpec)
                project.dependencies.add(
                    TaboolibIocResolver.TABOO_CONFIGURATION_NAME,
                    project.dependencies.project(mapOf("path" to dependencySpec.path)),
                )
            }
        }
    }

    internal fun ensureTestDependency(
        project: Project,
        testImplementationConfiguration: org.gradle.api.artifacts.Configuration,
        dependencySpec: ModuleDependencySpec,
    ) {
        if (hasSameDependency(testImplementationConfiguration, dependencySpec)) {
            return
        }

        detectTestModuleDependencyConflict(testImplementationConfiguration, dependencySpec)
        project.dependencies.add(testImplementationConfiguration.name, dependencySpec.displayName)
    }

    private fun ensureRelocation(
        taboolibExtension: Any,
        resolver: TaboolibIocResolver,
        configuration: ResolvedIocConfiguration,
    ) {
        val source = configuration.sourcePackage
        val target = configuration.targetPackage.relocationTarget
        val existingRelocations = resolver.readExistingRelocations()

        val namespaceConflict = findSharedRelocationNamespaceConflict(
            source = source,
            target = target,
            sharedTabooLib = configuration.sharedTabooLib,
        )
        if (namespaceConflict != null) {
            throw TaboolibIocConfigurationException(namespaceConflict)
        }

        val conflict = findRelocationConflict(
            existingRelocations = existingRelocations,
            source = source,
            target = target,
            sharedTabooLib = configuration.sharedTabooLib,
        )
        if (conflict != null) {
            throw TaboolibIocConfigurationException(conflict)
        }

        if (existingRelocations[source] == target) {
            return
        }

        ReflectionSupport.invokeMethod(taboolibExtension, "relocate", source, target)
    }

    private fun hasSameDependency(
        configuration: org.gradle.api.artifacts.Configuration,
        dependencySpec: IocDependencySpec,
    ): Boolean {
        return when (dependencySpec) {
            is ModuleDependencySpec -> configuration.dependencies
                .filterIsInstance<ExternalDependency>()
                .any {
                    it.group == dependencySpec.group &&
                        it.name == dependencySpec.name &&
                        it.version == dependencySpec.version
                }

            is ProjectDependencySpec -> configuration.dependencies
                .filterIsInstance<ProjectDependency>()
                .any { ReflectionSupport.projectDependencyPath(it) == dependencySpec.path }
        }
    }

    private fun detectModuleDependencyConflict(
        configuration: org.gradle.api.artifacts.Configuration,
        dependencySpec: ModuleDependencySpec,
    ) {
        val conflict = configuration.dependencies.filterIsInstance<ExternalDependency>().firstOrNull {
            it.group == dependencySpec.group && it.name == dependencySpec.name && it.version != dependencySpec.version
        }
        if (conflict != null) {
            throw TaboolibIocConfigurationException(
                "检测到重复的 IoC 模块依赖：已存在 ${conflict.group}:${conflict.name}:${conflict.version}，自动接管想要注入 ${dependencySpec.displayName}。请保留一种版本来源。",
            )
        }
    }

    private fun detectProjectDependencyConflict(
        configuration: org.gradle.api.artifacts.Configuration,
        dependencySpec: ProjectDependencySpec,
    ) {
        // 路径读取统一走 ReflectionSupport：Gradle 8.9 只提供 dependencyProject，9.x 只提供 path，
        // 编译期直连任一 getter 都会在另一版本上抛 NoSuchMethodError。
        val conflict = configuration.dependencies.filterIsInstance<ProjectDependency>().firstOrNull {
            ReflectionSupport.projectDependencyPath(it) != dependencySpec.path
        }
        if (conflict != null) {
            throw TaboolibIocConfigurationException(
                "检测到多个 IoC project 依赖来源：已存在 ${ReflectionSupport.projectDependencyPath(conflict)}，" +
                    "自动接管想要注入 ${dependencySpec.path}。请保留一个本地联调项目。",
            )
        }
    }

    private fun detectTestModuleDependencyConflict(
        configuration: org.gradle.api.artifacts.Configuration,
        dependencySpec: ModuleDependencySpec,
    ) {
        val conflict = configuration.dependencies.filterIsInstance<ExternalDependency>().firstOrNull {
            it.group == dependencySpec.group && it.name == dependencySpec.name && it.version != dependencySpec.version
        }
        if (conflict != null) {
            throw TaboolibIocConfigurationException(
                "检测到重复的 IoC 测试模块依赖：已存在 ${conflict.group}:${conflict.name}:${conflict.version}，自动接管想要注入 ${dependencySpec.displayName}。请保留一种版本来源。",
            )
        }
    }

    private fun ensureProjectDependencyTaskDependency(
        project: Project,
        dependencySpec: ProjectDependencySpec,
    ) {
        val dependencyProject = project.findProject(dependencySpec.path)
            ?: throw TaboolibIocConfigurationException(
                "未找到本地联调项目 ${dependencySpec.path}，无法为 jar 建立显式任务依赖。",
            )
        val dependencyJarTask = dependencyProject.tasks.named("jar")
        project.tasks.matching { it.name == "jar" }.configureEach { task ->
            task.dependsOn(dependencyJarTask)
        }
    }

    /**
     * 共享框架下，IOC 的私有目标包不能占用裸 TabooLib 框架命名空间，也不能与源包互相包含。
     * 共享 Provider 使用 `taboolib.*`，而 IOC runtime 必须留在消费者自己的类加载器中。
     */
    private fun findSharedRelocationNamespaceConflict(
        source: String,
        target: String,
        sharedTabooLib: Boolean,
    ): String? {
        if (!sharedTabooLib) {
            return null
        }
        val targetUsesFrameworkNamespace = target == "taboolib" || target.startsWith("taboolib.")
        val sourceAndTargetOverlap = source == target ||
            source.startsWith("$target.") || target.startsWith("$source.")
        if (targetUsesFrameworkNamespace) {
            return "共享 TabooLib 模式下 IoC relocate 目标不能占用 taboolib.* 框架命名空间：$target。请为插件使用独立业务包。"
        }
        if (sourceAndTargetOverlap) {
            return "共享 TabooLib 模式下 IoC 源包与目标包不能互相包含：$source -> $target。请使用独立业务包作为目标。"
        }
        return null
    }

    /**
     * B-P1-10：relocate 冲突检测必须与 TabooLib 引擎的**裸前缀**语义对齐。
     *
     * 引擎替换是对类名字符串做 `startsWith(source)`（**无包段边界**），因此：
     *  · `source = top.wcpe.taboolib.ioc` 会连带替换 `top.wcpe.taboolib.iocx`（S8 字节码实测）；
     *  · 任何**以其为前缀的兄弟包**手写 relocate 都会与自动规则互相越界覆盖。
     * 此前按包段边界（`"."`）判定 → 静态报「无冲突」但引擎实际越界替换（漏报）。
     * 现改为裸前缀判定，并专门覆盖 `<source>x` 这种「source 是其前缀的兄弟包」情况。
     */
    // 保留三参数重载，兼容已有反射测试和内部扩展点；共享模式由四参数重载显式传入。
    private fun findRelocationConflict(
        existingRelocations: Map<String, String>,
        source: String,
        target: String,
    ): String? = findRelocationConflict(existingRelocations, source, target, sharedTabooLib = false)

    private fun findRelocationConflict(
        existingRelocations: Map<String, String>,
        source: String,
        target: String,
        sharedTabooLib: Boolean,
    ): String? {
        val exactConflict = existingRelocations[source]
        if (exactConflict != null && exactConflict != target) {
            return "检测到手写 relocate 与自动 IoC relocate 冲突：$source 已指向 $exactConflict，自动接管需要 $target。请删除手写配置或关闭 autoTakeover。"
        }

        val prefixConflict = existingRelocations.entries.firstOrNull { (existingSource, existingTarget) ->
            existingSource != source &&
                existingTarget != target &&
                isRelocationPrefixOverlap(existingSource, source)
        }
        if (prefixConflict != null) {
            return "检测到与 IoC 包前缀重叠的手写 relocate：${prefixConflict.key} -> ${prefixConflict.value}，" +
                "它会影响自动规则 $source -> $target（引擎按裸前缀替换，无包段边界）。请收敛为一套 relocate 规则。"
        }

        // 共享框架下每个消费者必须拥有唯一的 IoC 目标包。只检查当前工程已有的
        // 手写规则，不引入跨工程注册表：独立 Gradle 构建本身无法可靠互知目标包，
        // 跨工程重名由最终产物集合验收负责；非共享模式保持历史兼容语义。
        if (sharedTabooLib) {
            val targetConflict = existingRelocations.entries.firstOrNull { (existingSource, existingTarget) ->
                existingSource != source && existingTarget == target
            }
            if (targetConflict != null) {
                return "共享 TabooLib 模式下检测到重复的 IoC relocate 目标：" +
                    "手写规则 ${targetConflict.key} -> $target 与自动规则 $source -> $target 冲突。" +
                    "请为每个插件使用唯一目标包。"
            }
        }
        return null
    }

    /**
     * 裸前缀重叠判定：任一方是另一方的前缀（含包段边界与兄弟包，如
     * `top.wcpe.taboolib.ioc` 与 `top.wcpe.taboolib.iocx`）即视为重叠。
     */
    private fun isRelocationPrefixOverlap(first: String, second: String): Boolean {
        if (first.isEmpty() || second.isEmpty()) {
            return false
        }
        return first.startsWith(second) || second.startsWith(first)
    }
}
