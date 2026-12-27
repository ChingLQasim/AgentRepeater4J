plugins {
    kotlin("jvm")
    `java-library`
}

description = "JUnit 5 @AgentReplayTest extension and deterministic Kotlin Chaos Fault Injection & Trajectory Assertion DSL"

dependencies {
    api(project(":repeater-engine"))
    api(platform("org.junit:junit-bom:5.11.4"))
    api("org.junit.jupiter:junit-jupiter-api")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
