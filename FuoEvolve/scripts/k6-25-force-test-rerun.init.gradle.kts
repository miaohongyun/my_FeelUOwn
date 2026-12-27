import org.gradle.api.tasks.testing.Test

// 仅强制重跑测试任务本身（不触发重新编译），用于刷新增量缓存下 UP-TO-DATE 的 testAndroidHostTest XML。
allprojects {
    tasks.withType<Test>().configureEach {
        outputs.upToDateWhen { false }
    }
}
