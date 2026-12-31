import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.JavaExec

// 不改动业务 build.gradle.kts 即可挂载 K6.29 后端直连矩阵探测 runner（显式直连，禁用代理）。
allprojects {
    if (path == ":shared") {
        afterEvaluate {
            val desktopTestSourceSet = extensions.getByType(JavaPluginExtension::class.java)
                .sourceSets.getByName("desktopTest")
            tasks.register("k629BackendProbeRunner", JavaExec::class.java) {
                group = "verification"
                description = "Runs K6.29 direct 6-backend 8-sample low-frequency matrix probe."
                dependsOn("desktopTestClasses")
                classpath = desktopTestSourceSet.runtimeClasspath
                workingDir = rootProject.projectDir
                mainClass.set("org.feeluown.mobile.K629BackendProbeRunnerKt")
                systemProperty("file.encoding", "UTF-8")
                val output = providers.gradleProperty("runnerOutput").orNull ?: "docs/evidence/k6-29"
                args(output)
                jvmArgs(
                    "-Dhttp.proxyHost=",
                    "-Dhttps.proxyHost=",
                    "-Dhttp.nonProxyHosts=localhost|127.0.0.1",
                )
            }
        }
    }
}
