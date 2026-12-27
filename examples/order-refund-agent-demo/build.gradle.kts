plugins {
    kotlin("jvm")
}

description = "End-to-end multi-tool Order Refund Agent demo validating recording, tail-sampling, OFFLINE_STRICT, HYBRID_SHADOW, and CHAOS_INJECT"

dependencies {
    implementation(project(":repeater-engine"))

    testImplementation(project(":repeater-junit5"))
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
