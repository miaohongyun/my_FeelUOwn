import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.JavaExec

// 不改动业务 build.gradle.kts 即可挂载 K6.29 冷启动全链路真实网络 JVM runner。
// 放在 :shared 的 desktopTest classpath：这里能同时看见 StellarWaveProvider 与 KotlinProviderRepository。
allprojects {
    if (path == ":shared") {
        afterEvaluate {
            val desktopTestSourceSet = extensions.getByType(JavaPluginExtension::class.java)
                .sourceSets.getByName("desktopTest")
            tasks.register("k629ColdStartPlaybackRunner", JavaExec::class.java) {
                group = "verification"
                description = "Runs K6.29 strict cold-start search -> resolve -> Range verify chain (Mode A/B + exclusion switch + egress hash)."
                dependsOn("desktopTestClasses")
                classpath = desktopTestSourceSet.runtimeClasspath
                workingDir = rootProject.projectDir
                mainClass.set("org.feeluown.mobile.K629ColdStartPlaybackJvmRunnerKt")
                systemProperty("file.encoding", "UTF-8")
                val input = providers.gradleProperty("runnerInput").orNull ?: "docs/evidence/k6-29/inputs/cold-start-direct-320k.json"
                val output = providers.gradleProperty("runnerOutput").orNull
                    ?: "docs/evidence/k6-29/cold-start-direct-320k.json"
                val proxy = providers.gradleProperty("runnerProxy").orNull ?: ""
                val mode = providers.gradleProperty("runnerMode").orNull ?: "A"
                val fresh = providers.gradleProperty("runnerFresh").orNull ?: "false"
                val queryStyle = providers.gradleProperty("runnerQueryStyle").orNull ?: "title_artist"
                val dumpUrls = providers.gradleProperty("runnerDumpUrls").orNull ?: ""
                val forceBackend = providers.gradleProperty("runnerForceBackend").orNull ?: ""
                // K6.29-D4：URL 解析成功后立即同步 ffmpeg 全曲解码与 PCM 抓取（规避 CDN 短 TTL）。
                // 用 Gradle 属性显式注入子进程环境变量，避免依赖 Gradle daemon 启动时继承的宿主机环境。
                if (providers.gradleProperty("runnerDecodeInline").orNull == "1") {
                    environment("K629_DECODE_INLINE", "1")
                }
                args(input, output, proxy, mode, fresh, queryStyle, dumpUrls, forceBackend)
                // 直连组与代理组分别启动独立 JVM；代理组通过 JVM 系统属性显式配代理，
                // 直连组显式清空 http(s).proxyHost（JVM 默认 ProxySelector 只读系统属性，不读环境变量）。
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
