plugins {
    `java-library`
    application
}

application {
    mainClass.set("com.yorel.muxon.edge.EdgeAgentMain")
}

dependencies {
    implementation(project(":libs:core-provider"))
    implementation(project(":libs:core-edge"))
    implementation(libs.jackson.databind)
    implementation(libs.slf4j.api)
    implementation(libs.grpc.netty.shaded)
    implementation(libs.grpc.stub)
    testImplementation("org.junit.jupiter:junit-jupiter:5.14.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly("org.slf4j:slf4j-nop:2.0.17")
}

tasks.test {
    useJUnitPlatform()
}
