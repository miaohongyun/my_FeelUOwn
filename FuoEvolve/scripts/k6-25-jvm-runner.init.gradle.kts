import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.JavaExec

// 不改动业务 build.gradle.kts 即可挂载 K6.25 生产调度器真实网络 JVM runner。
allprojects {
    if (path == ":provider:runtime") {
        afterEvaluate {
            val desktopTestSourceSet = extensions.getByType(JavaPluginExtension::class.java)
                .sourceSets.getByName("desktopTest")
            tasks.register("k625ProductionSchedulerRunner", JavaExec::class.java) {
                group = "verification"
                description = "Runs production AggregateBackendScheduler against real network inputs."
                dependsOn("desktopTestClasses")
                classpath = desktopTestSourceSet.runtimeClasspath
                workingDir = rootProject.projectDir
                mainClass.set("org.feeluown.mobile.provider.core.aggregate.K625ProductionSchedulerJvmRunnerKt")
                systemProperty("file.encoding", "UTF-8")
                val input = providers.gradleProperty("runnerInput").orNull ?: "build/k6-25-runner-input.json"
                val output = providers.gradleProperty("runnerOutput").orNull
                    ?: "docs/evidence/k6-25/production-scheduler-direct.json"
                val proxy = providers.gradleProperty("runnerProxy").orNull ?: ""
                args(input, output, proxy)
            }
        }
    }
}
