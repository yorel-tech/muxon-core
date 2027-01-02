plugins {
    `java-library`
}

// What every service needs to talk to plugins: certificates, connections and manifests.
dependencies {
    api(project(":libs:plugin-sdk"))
    api(project(":libs:core-proto"))
    implementation(project(":libs:core-commons"))
    implementation(libs.bouncycastle.pkix)
    implementation(libs.spring.boot.starter.jdbc)

    testImplementation("org.junit.jupiter:junit-jupiter:5.14.1")
    testImplementation("org.mockito:mockito-core:5.20.0")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.17")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
