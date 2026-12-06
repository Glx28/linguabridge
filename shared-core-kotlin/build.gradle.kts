import org.gradle.api.tasks.compile.JavaCompile

plugins {
    kotlin("jvm") version "2.2.21"
}

group = "app.migaku.bridge"
version = "0.1.0"

kotlin { jvmToolchain(17) }

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
    }
}

tasks.withType<JavaCompile>().configureEach {
    sourceCompatibility = "1.8"
    targetCompatibility = "1.8"
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

tasks.test {
    systemProperty("migaku.repo.root", projectDir.parentFile.absolutePath)
}
