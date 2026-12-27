plugins {
    kotlin("jvm")
    `java-library`
}

description = "Kotlin 3-mode world-state virtualized replay engine, 3-tier semantic tool matcher, and trajectory divergence analyzer"

dependencies {
    api(project(":repeater-bootstrap"))
    api(project(":repeater-protocol"))
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.18.2")

    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
