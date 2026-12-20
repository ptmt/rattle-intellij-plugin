import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import java.io.File

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.5.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

val configuredLocalIde = providers.gradleProperty("localIdePath").orNull
val resolvedLocalIde: File? = configuredLocalIde?.takeIf { it.isNotBlank() }?.let(::File)

dependencies {
    intellijPlatform {
        if (resolvedLocalIde != null) {
            local(resolvedLocalIde)
        } else {
            intellijIdea(providers.gradleProperty("platformVersion").get())
        }
        bundledModule("intellij.platform.lsp")
        bundledModule("intellij.platform.execution")
        bundledModule("intellij.platform.execution.impl")
        plugin("org.jetbrains.bazel", providers.gradleProperty("bazelPluginVersion").get())
        testFramework(TestFrameworkType.Platform)
    }

    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(25)
}

intellijPlatform {
    pluginConfiguration {
        id = "com.anthropic.rattle.ide"
        name = providers.gradleProperty("pluginName")
        version = providers.gradleProperty("pluginVersion")
        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = provider { null }
        }
    }

    buildSearchableOptions = false
}

tasks {
    test {
        useJUnit()
        // the corpus test parses 1.4M lines of real code in one JVM
        maxHeapSize = "2g"
    }
}
