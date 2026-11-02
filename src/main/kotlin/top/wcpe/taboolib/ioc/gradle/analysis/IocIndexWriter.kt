package top.wcpe.taboolib.ioc.gradle.analysis

import java.nio.file.Files
import java.nio.file.Path

/**
 * 把静态分析的字节码索引写成**运行期可读的 IoC 索引文件**。
 *
 * ## 为什么在构建期做
 *
 * 运行期原本靠 `Class.getDeclaredMethods()` / `getDeclaredFields()` 枚举成员来找
 * `@Inject` / `@PostConstruct` 等注记。JVM 解析方法签名时会**强制加载**参数与返回类型，
 * 单 jar 多平台下必然撞上本平台缺失的类（Bukkit 端引用 Bungee 类型），
 * 抛 `NoClassDefFoundError` 并中断整条注入链。
 *
 * 而构建期已经用 ASM 扫过全部 class、拿得到完整签名。把结果落成索引，运行期就只需读索引、
 * 再按名字精确查找成员（`getDeclaredField(name)` / `getDeclaredMethod(name, types)`），
 * **完全不枚举成员**。
 *
 * ## 格式与运行期严格一致
 *
 * 格式定义在 `top.wcpe.taboolib.ioc.metadata.IocIndexFormat`（api 模块）。
 * **本文件不能引用那个 object**：Gradle 插件运行时与消费者插件是两套依赖，
 * 引用运行期模块会把插件自身栽进消费者类路径。所以这里重写一份常量，
 * 并由 `IocIndexFormatContractTest` 强制两边字面量一致。
 */
internal object IocIndexWriter {

    const val RESOURCE_PATH = "META-INF/taboolib-ioc/index-v1.txt"
    const val VERSION = "1"
    private const val SEP = "\t"

    /** 写入并返回文件路径。 */
    fun write(index: BytecodeAnalysisIndex, outputFile: Path): Path {
        outputFile.parent?.let { Files.createDirectories(it) }
        Files.writeString(outputFile, render(index))
        return outputFile
    }

    /** 渲染为文本（拆出来便于单测直接断言内容）。 */
    fun render(index: BytecodeAnalysisIndex): String {
        val out = StringBuilder(4096)
        out.append("v").append(SEP).append(VERSION).append('\n')

        // 按类聚合：先组件，再其成员
        index.beanIndex.forEach { bean ->
            if (bean.kind == BeanKind.FACTORY_METHOD) return@forEach
            out.append("c").append(SEP)
                .append(bean.ownerClassName).append(SEP)
                .append(bean.beanName).append(SEP)
                .append("class").append(SEP)
                .append(bean.scope ?: "singleton").append(SEP)
                // lazyInit 在索引里暂固定 0：BeanDefinition 的 lazyInit 来自 @Lazy 类级注解，
                // 而 laxInit 的采集不在本写入器的输入里；固定 0 = 立即初始化（与默认行为一致）。
                .append("0").append(SEP)
                .append(if (bean.primary) "1" else "0").append(SEP)
                .append(bean.order ?: Int.MAX_VALUE).append(SEP)
                .append("0").append(SEP)   // isAspect 由 aspectIndex 单独判定，这里统一 0
                .append("").append('\n')   // dependsOn 留空（运行期默认空）
        }

        // 注入点：字段 / 方法
        index.injectionPointIndex.forEach { point ->
            when (point.kind) {
                InjectionPointKind.FIELD -> out.append("f").append(SEP)
                    .append(point.ownerClassName).append(SEP)
                    .append(point.declarationName).append(SEP)
                    .append(point.dependencyType).append(SEP)
                    .append(point.qualifierName ?: "").append(SEP)
                    .append(if (point.lazy) "1" else "0").append(SEP)
                    .append(if (point.required) "1" else "0").append('\n')

                // 方法注入：运行期必须拿到**完整参数类型列表**才能精确查找
                //（getDeclaredMethod(name, *paramTypes)），而当前采集层每个参数单独一条记录。
                // 这里先按方法名聚合、按 parameterIndex 排序还原参数序列。
                InjectionPointKind.METHOD_PARAMETER -> Unit   // 由下方聚合专门处理

                else -> Unit
            }
        }

        // 方法注入点按（类名, 方法名）聚合后写出。
        // 先分组再排序：采集层是按遍历顺序产出单参数记录的，不保证参数有序。
        index.injectionPointIndex
            .filter { it.kind == InjectionPointKind.METHOD_PARAMETER }
            .groupBy { it.ownerClassName to it.declarationName }
            .forEach { (key, points) ->
                val ordered = points.sortedBy { it.parameterIndex ?: 0 }
                out.append("m").append(SEP)
                    .append(key.first).append(SEP)
                    .append(key.second).append(SEP)
                    .append("void").append(SEP)
                    .append(ordered.joinToString(",") { it.dependencyType }).append(SEP)
                    .append(ordered.joinToString(",") { it.qualifierName ?: "" }).append('\n')
            }

        // 生命周期方法
        index.beanIndex.forEach { bean ->
            val info = bean.lifecycleMethods
            info.postConstructMethods.forEach { appendLifecycle(out, bean.ownerClassName, it, "POST_CONSTRUCT") }
            info.postEnableMethods.forEach { appendLifecycle(out, bean.ownerClassName, it, "POST_ENABLE") }
            info.preDestroyMethods.forEach { appendLifecycle(out, bean.ownerClassName, it, "PRE_DESTROY") }
        }

        // @Value 字段
        index.valueFieldIndex.forEach { value ->
            out.append("w").append(SEP)
                .append(value.ownerClassName).append(SEP)
                .append(value.fieldName).append(SEP)
                .append(value.expression.replace('\n', ' ')).append('\n')
        }

        return out.toString()
    }

    private fun appendLifecycle(out: StringBuilder, owner: String, methodName: String, phase: String) {
        out.append("l").append(SEP)
            .append(owner).append(SEP)
            .append(methodName).append(SEP)
            .append(phase).append(SEP)
            .append("void").append(SEP)
            .append("").append('\n')
    }
}
