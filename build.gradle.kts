import com.xuncorp.spw.workshop.gradle.PluginPermission
import org.gradle.api.tasks.bundling.Zip
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.20"
    kotlin("plugin.serialization") version "2.4.20"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20"
    id("com.xuncorp.spw.workshop") version "0.1.0-dev25"
}

group = "com.antigravity.spw.enhanced"
version = "1.0.0"

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
        freeCompilerArgs.add("-jvm-default=no-compatibility")
    }
}

dependencies {
    compileOnly(kotlin("stdlib"))
    compileOnly("com.github.Moriafly.spw-workshop-api:spw-workshop-api:0.1.0-dev25") {
        isTransitive = false
    }
    compileOnly("org.pf4j:pf4j:3.12.0")

    // Share Compose, Skiko, Coroutines, and Salt UI types and theme state with SPW host.
    compileOnly("org.jetbrains.compose.desktop:desktop:1.13.0")
    compileOnly("io.github.moriafly:salt-ui:3.1.0")
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")

    // Lightweight JSON serialization for playback memory state persistence.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    testImplementation(kotlin("stdlib"))
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Never bundle host-provided runtimes into lib/ to avoid ClassLoader conflicts and Windows DLL locks.
configurations.runtimeClasspath {
    exclude(group = "org.jetbrains.kotlin")
    exclude(group = "org.jetbrains.skiko")
    exclude(group = "net.java.dev.jna")
    exclude(group = "androidx.lifecycle")
    exclude(group = "org.jetbrains.androidx.lifecycle")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core-jvm")
    listOf("animation", "foundation", "material", "material3", "runtime", "ui", "desktop", "components")
        .forEach { exclude(group = "org.jetbrains.compose.$it") }
    listOf("animation", "foundation", "material", "material3", "runtime", "ui")
        .forEach { exclude(group = "androidx.compose.$it") }
}

configurations.testCompileClasspath {
    extendsFrom(configurations.compileOnly.get())
}
configurations.testRuntimeClasspath {
    extendsFrom(configurations.compileOnly.get())
}

spmod {
    PluginClass = "com.antigravity.spw.enhanced.EnhancedPlaybackPlugin"
    PluginId = "com.antigravity.spw.enhancedplayback"
    PluginName = "SPW Enhanced Playback"
    PluginProvider = "KylinZhangQAQ"
    PluginVersion = project.version.toString()
    PluginDescription = "Salt Player for Windows 综合增强插件：播放进度记忆、底栏歌曲名称自动滚动、底栏迷你歌词模式（兼容 SPW-Lyrics）。"
    PluginOpenSourceUrl = "https://github.com/KylinZhangQAQ/SaltPlayerEnhancedControls"
    PluginHasConfig = true
    PluginPermissions = listOf(
        PluginPermission.LIBRARY_READ,
        PluginPermission.CLASS_TRANSFORM
    )
}

val pluginTask = tasks.named<Zip>("plugin") {
    archiveFileName.set("spw-enhanced-playback-${project.version}.spmod")
    exclude("**/kotlin-stdlib-*.jar", "**/annotations-*.jar")
}

val copySpmodToDist = tasks.register<Copy>("copySpmodToDist") {
    group = "distribution"
    description = "复制最终 .spmod 文件到项目根目录 dist/ 文件夹"
    dependsOn(pluginTask)
    from(pluginTask.flatMap { it.archiveFile })
    into(layout.projectDirectory.dir("dist"))
}

tasks.named("build") {
    dependsOn(copySpmodToDist)
}

tasks.test {
    useJUnitPlatform()
}
