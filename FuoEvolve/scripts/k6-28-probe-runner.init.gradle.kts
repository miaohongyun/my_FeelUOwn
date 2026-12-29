import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.JavaExec

// 不改动业务 build.gradle.kts 即可挂载 K6.28 前置探测 runner（QQ Ktor 延迟 + 6 后端矩阵）。
allprojects {
    if (path == ":shared") {
        afterEvaluate {
            val desktopTestSourceSet = extensions.getByType(JavaPluginExtension::class.java)
                .sourceSets.getByName("desktopTest")
            tasks.register("k628BackendProbeRunner", JavaExec::class.java) {
                group = "verification"
                description = "Runs K6.28 QQ search latency and 6-backend low-frequency matrix probe."
                dependsOn("desktopTestClasses")
                classpath = desktopTestSourceSet.runtimeClasspath
                workingDir = rootProject.projectDir
                mainClass.set("org.feeluown.mobile.K628BackendProbeRunnerKt")
                systemProperty("file.encoding", "UTF-8")
                val output = providers.gradleProperty("runnerOutput").orNull ?: "docs/evidence/k6-28"
                val proxy = providers.gradleProperty("runnerProxy").orNull ?: ""
                args(output)
                if (proxy.isNotEmpty()) {
                    val uri = java.net.URI(proxy)
                    jvmArgs(
                        "-Dhttp.proxyHost=${uri.host}",
                        "-Dhttp.proxyPort=${uri.port}",
                        "-Dhttps.proxyHost=${uri.host}",
                        "-Dhttps.proxyPort=${uri.port}",
                        "-Dhttp.nonProxyHosts=localhost|127.0.0.1",
                    )
                } else {
                    jvmArgs("-Dhttp.proxyHost=", "-Dhttps.proxyHost=", "-Dhttp.nonProxyHosts=localhost|127.0.0.1")
                }
            }
        }
    }
}
