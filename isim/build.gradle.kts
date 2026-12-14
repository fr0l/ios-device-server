import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.graalvm.buildtools)
    application
}

group = "com.badoo.automation"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test.junit)
}

// `./gradlew test -PnativeAgent` traces the `isim` child processes of CliSmokeTest and merges what native-image must know.
tasks.test {
    if (providers.gradleProperty("nativeAgent").isPresent) {
        val dir = layout.projectDirectory.dir("src/main/resources/META-INF/native-image").asFile
        systemProperty("isim.childJvmArgs", "-agentlib:native-image-agent=config-merge-dir=$dir")
        outputs.upToDateWhen { false }
    }
    // `./gradlew nativeCompile test -PnativeSmoke` runs CliSmokeTest against the native binary.
    if (providers.gradleProperty("nativeSmoke").isPresent) {
        systemProperty("isim.binary", layout.buildDirectory.file("native/nativeCompile/isim").get().asFile.path)
        outputs.upToDateWhen { false }
    }
}

application {
    mainClass = "com.badoo.automation.isim.MainKt"
    applicationName = "isim"
}

graalvmNative {
    binaries {
        named("main") {
            imageName = "isim"
            mainClass = "com.badoo.automation.isim.MainKt"
            buildArgs.addAll("-Os", "-H:+ReportExceptionStackTraces")
        }
    }
}
