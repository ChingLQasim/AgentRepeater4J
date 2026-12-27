plugins {
    `java-library`
}

description = "Language-agnostic .acassette.json DAG protocol, canonical AST hasher, PII redactor, and tail-sampling ring buffer"

dependencies {
    api(project(":repeater-bootstrap"))
    api("com.fasterxml.jackson.core:jackson-databind:2.18.2")
    api("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.18.2")

    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
