plugins {
    java
}

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(project(":libs:core-auth"))
    testImplementation(project(":libs:core-api"))
    testImplementation(project(":libs:core-commons"))
    testImplementation(project(":libs:core-persistence"))
    testImplementation(project(":libs:core-proto"))
    testImplementation(project(":libs:core-plugins"))
    testImplementation(project(":libs:core-worker"))
    testImplementation(project(":libs:plugin-sdk"))
    testImplementation(project(":samples:sample-plugin")) {
        // Core logs with Logback.
        exclude(group = "org.slf4j", module = "slf4j-simple")
    }
    testImplementation(project(":services:core-services"))
    testImplementation(project(":services:auth-api"))
    testImplementation(project(":providers:proxmox"))
    testImplementation(libs.spring.boot.starter.web)
    testImplementation(libs.spring.boot.starter.security)
    testCompileOnly(libs.swagger.annotations)
    testImplementation(libs.jackson.databind)
    testImplementation(libs.flyway.core)
    testImplementation(platform(libs.spring.grpc.dependencies))
    testImplementation("io.grpc:grpc-services")
    testImplementation(libs.spring.grpc.client.spring.boot.starter) {
        exclude(group = "io.grpc", module = "grpc-netty")
    }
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
    // proxmox needs a Proxmox server, compose needs Docker with Compose, kubernetes needs Docker
    // and helm, and scale takes long; each has its own task.
    useJUnitPlatform { excludeTags("proxmox", "compose", "scale", "kubernetes") }
    // Only for the tests that start Core inside the test JVM. The database it opens is thrown away.
    environment("MUXON_PASSPHRASE", "integration-test-passphrase")
    // Each different set of mocks and settings keeps a Core of its own in this JVM until the end.
    maxHeapSize = "2g"
    // The tests with several workers start each one as a process of its own.
    dependsOn(":services:orchestrator:bootJar")
    systemProperty(
        "muxon.orchestrator.libs",
        project(":services:orchestrator").layout.buildDirectory.dir("libs").get().asFile.path
    )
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

// Backs up and restores a Compose install on the local Docker.
tasks.register<Test>("composeTest") {
    description = "Runs the backup and restore tests against Docker Compose."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("compose")
        excludeEngines("junit-platform-suite")
    }
    // Docker and the scripts are not inputs Gradle knows about.
    outputs.upToDateWhen { false }
}

// Installs the Helm chart on k3s in Docker, with the images of the local Docker.
tasks.register<Test>("kubernetesTest") {
    description = "Runs the tests of the Helm chart on a Kubernetes cluster."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("kubernetes")
        excludeEngines("junit-platform-suite")
    }
    testLogging.showStandardStreams = true
    // The images are not inputs Gradle knows about.
    outputs.upToDateWhen { false }
}
