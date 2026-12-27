pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "agent-repeater4j"

include(
    ":repeater-bootstrap",
    ":repeater-protocol",
    ":repeater-engine",
    ":repeater-junit5",
    ":repeater-javaagent",
    ":examples:order-refund-agent-demo"
)
