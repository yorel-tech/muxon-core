plugins {
    java
}

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(project(":libs:core-api"))
    testImplementation(project(":libs:core-persistence"))
    testImplementation(project(":services:core-services"))
    testImplementation(project(":services:auth-api"))
    testImplementation(project(":providers:proxmox"))
    testImplementation(libs.spring.boot.starter.web)
    testImplementation(libs.spring.boot.starter.security)
    testCompileOnly(libs.swagger.annotations)
    testImplementation(libs.jackson.databind)
    testImplementation("org.junit.jupiter:junit-jupiter:5.14.1")
    testImplementation("org.junit.platform:junit-platform-suite:1.10.0")
    testImplementation("org.junit.platform:junit-platform-suite-api")
    testImplementation("org.junit.platform:junit-platform-engine")
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:junit-jupiter:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
    testImplementation("io.rest-assured:rest-assured:6.0.0")
    testImplementation("org.springframework.boot:spring-boot-starter-test:4.0.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    // proxmoxTest needs a Proxmox server and scaleTest takes long; each has a task of its own.
    useJUnitPlatform { excludeTags("proxmox", "scale") }
    // Only for the tests that start Core inside the test JVM. The database it opens is thrown away.
    environment("MUXON_PASSPHRASE", "integration-test-passphrase")
}

// Creates VMs on the Proxmox server given by the MUXON_ITS_PROXMOX_* variables.
tasks.register<Test>("proxmoxTest") {
    description = "Runs the tests that create VMs on a real Proxmox server."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("proxmox")
        // IntegrationTestSuite has no test with this tag, and an empty suite fails.
        excludeEngines("junit-platform-suite")
    }
    // The server is not an input Gradle knows about.
    outputs.upToDateWhen { false }
}

// Creates many tenants and VMs on a simulated three-node Proxmox cluster; MUXON_SCALE_* set the size.
tasks.register<Test>("scaleTest") {
    description = "Runs the scale test."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("scale")
        excludeEngines("junit-platform-suite")
    }
    environment("MUXON_PASSPHRASE", "integration-test-passphrase")
    testLogging.showStandardStreams = true
    outputs.upToDateWhen { false }
}
