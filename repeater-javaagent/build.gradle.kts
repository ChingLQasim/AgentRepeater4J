plugins {
    `java-library`
}

description = "Zero-intrusion JVM -javaagent entry point with dual-ClassLoader bootstrap isolation"

dependencies {
    implementation(project(":repeater-bootstrap"))
    implementation(project(":repeater-protocol"))

    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.jar {
    manifest {
        attributes(
            "Premain-Class" to "io.agentrepeater.javaagent.AgentRepeaterPremain",
            "Agent-Class" to "io.agentrepeater.javaagent.AgentRepeaterPremain",
            "Can-Redefine-Classes" to "true",
            "Can-Retransform-Classes" to "true"
        )
    }
}
