package top.wcpe.taboolib.ioc.gradle.model

import top.wcpe.taboolib.ioc.gradle.backend.PackagingBackendId

internal data class ResolvedIocConfiguration(
    val backendId: PackagingBackendId,
    val sourcePackage: String,
    val targetPackage: TargetPackageResolution,
    val dependencySpec: IocDependencySpec,
    val skipBecauseSubproject: Boolean,
    /** TabooLib 框架是否由外部提供者共享；IoC runtime 仍必须由本插件单独打包。 */
    val sharedTabooLib: Boolean = false,
)