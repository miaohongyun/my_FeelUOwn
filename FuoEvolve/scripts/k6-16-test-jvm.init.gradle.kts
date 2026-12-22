// K6.16 验收专用：为本机低内存环境下的所有测试 JVM 配置保守堆与 SerialGC。
// 通过 -I 引入，不修改项目 build.gradle.kts；仅影响测试进程，不改变业务代码与断言。
import org.gradle.api.tasks.testing.Test

allprojects {
    tasks.withType<Test>().configureEach {
        maxHeapSize = "384m"
        jvmArgs(
            "-XX:MaxMetaspaceSize=256m",
            "-XX:+UseSerialGC",
            "-XX:-UsePerfData",
        )
    }
}
