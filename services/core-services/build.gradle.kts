plugins {
    alias(libs.plugins.spring.boot)
}

import org.gradle.api.tasks.compile.JavaCompile

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.add("-parameters")
}

dependencies {
    implementation(libs.bundles.spring.boot.starter)
    implementation(libs.bundles.spring.boot.jdbc)
    implementation(libs.spring.boot.starter.web)
    implementation(libs.spring.boot.starter.security)
    implementation(libs.spring.boot.starter.oauth2.resource.server)
    implementation(libs.spring.boot.starter.cache)
    implementation(libs.spring.boot.starter.mail)
    implementation(libs.caffeine)
    implementation(libs.micrometer.prometheus)
    compileOnly(libs.swagger.annotations)
    compileOnly(libs.lombok)
    annotationProcessor(libs.lombok)
    implementation(libs.jackson.annotations)
    implementation(libs.jackson.dataformat.toml)
    implementation(libs.jackson.dataformat.yaml)
    implementation(libs.aws.s3)
    // Evaluates patterns that users write, in linear time.
    implementation(libs.re2j)
    implementation(project(":libs:core-api"))
    implementation(project(":libs:core-auth"))
    implementation(project(":libs:core-commons"))
    implementation(project(":libs:core-customization"))
    implementation(project(":libs:core-edge"))
    implementation(project(":libs:core-persistence"))
    implementation(project(":libs:core-provider"))
    implementation(project(":providers:proxmox"))
    implementation(project(":libs:core-plugins"))
    implementation(project(":libs:core-proto"))
    implementation(project(":services:auth-api"))

    // gRPC client (Spring gRPC; shaded Netty)
    implementation(platform(libs.spring.grpc.dependencies))
    implementation(libs.spring.grpc.client.spring.boot.starter) {
        exclude(group = "io.grpc", module = "grpc-netty")
    }
    implementation(libs.grpc.netty.shaded)

    testImplementation("org.junit.jupiter:junit-jupiter:5.14.1")
    testImplementation("org.mockito:mockito-core:5.20.0")
    testImplementation("org.mockito:mockito-junit-jupiter:5.20.0")
    testImplementation("org.springframework:spring-test:7.0.5")
    testImplementation("com.icegreen:greenmail:2.1.18")
    // MockRestServiceServer matches requests with Hamcrest.
    testImplementation("org.hamcrest:hamcrest:3.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

tasks.jar {
    exclude("initial-config.yaml")
}
