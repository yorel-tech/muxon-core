plugins {
    `java-library`
}

// For programs outside Muxon, so it knows nothing of Muxon but the gRPC interface.
dependencies {
    api(project(":libs:core-proto"))
    api(libs.grpc.netty.shaded)
    implementation(libs.bouncycastle.pkix)
    implementation("org.slf4j:slf4j-api:2.0.17")

    testImplementation("org.junit.jupiter:junit-jupiter:5.14.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
