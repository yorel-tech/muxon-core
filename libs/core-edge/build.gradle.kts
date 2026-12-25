plugins {
    `java-library`
}

dependencies {
    api(project(":libs:core-provider"))
    implementation(libs.jackson.databind)
    implementation(libs.grpc.netty.shaded)
    api(libs.grpc.stub)

    testImplementation("org.junit.jupiter:junit-jupiter:5.14.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
