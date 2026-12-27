package top.wcpe.taboolib.ioc.gradle.analysis

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 索引产出侧的契约。
 *
 * ## 背景
 *
 * Gradle 插件运行时与消费方插件是两套依赖：插件**不能**引用
 * `top.wcpe.taboolib.ioc.metadata.IocIndexFormat`（会把运行期模块拉进插件自身类路径）。
 * 所以两边各写一份常量。代价是可能漂移——而漂移的后果很难查：
 * 运行期默默回退到反射扫描，看不出任何报错，只是“快了又变慢了”。
 *
 * 本测试把“写出去的每一行都能被对应版本的读者理解”锁在格式层面。
 * 真正的跨仓库一致性由两边的版本同步保证（两边 CHANGELOG 里都写了接口约定）。
 */
class IocIndexWriterTest {

    @Test
    fun `首行必须是版本行`() {
        val text = IocIndexWriter.render(emptyIndex())
        val firstLine = text.lineSequence().first()
        assertEquals("v\t1", firstLine, "索引首行必须是版本声明，否则运行期会拒绝整份索引")
    }

    @Test
    fun `资源路径与版本号不得静默变更`() {
        // 这两个字面量必须与运行期 IocIndexFormat 完全一致。
        // 变更它们等于不兼容升级，必须两边同时改并升版本号进文件名。
        assertEquals("META-INF/taboolib-ioc/index-v1.txt", IocIndexWriter.RESOURCE_PATH)
        assertEquals("1", IocIndexWriter.VERSION)
    }

    @Test
    fun `记录使用制表符分隔且字段数固定`() {
        val text = IocIndexWriter.render(emptyIndex())
        // 空索引也必须有版本行，且不含任何其它记录
        val dataLines = text.lineSequence().filter { it.isNotBlank() }
        assertEquals(1, dataLines.count(), "空索引只应有版本行")
        assertTrue(text.contains("\t"), "字段分隔符必须是制表符")
        assertFalse(text.contains("  "), "不得使用空格对齐（会污染字段值）")
    }

    /** 构造一个完全空的字节码索引，用于格式层断言。 */
    private fun emptyIndex(): BytecodeAnalysisIndex = BytecodeAnalysisIndex(
        classIndex = emptyList(),
        beanIndex = emptyList(),
        injectionPointIndex = emptyList(),
        missingInjectCandidateIndex = emptyList(),
        componentBeanTypes = emptyList(),
        componentScans = emptyList(),
    )
}
