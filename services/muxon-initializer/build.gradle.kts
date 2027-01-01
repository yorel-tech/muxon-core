plugins {
    alias(libs.plugins.spring.boot)
    `java`
}

dependencies {
    implementation(project(":libs:core-initializer"))
    implementation(project(":libs:core-persistence"))
    implementation(libs.spring.boot.starter.web)

    testImplementation("org.junit.jupiter:junit-jupiter:5.14.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // The tests run the Compose kit's scripts.
    inputs.files(rootProject.file("muxon.sh"), rootProject.file("install.sh"))
    inputs.dir(rootProject.file("compose"))
    inputs.dir(rootProject.file("deploy/helm"))
}

tasks.jar {
    manifest {
        attributes["Main-Class"] = "com.yorel.muxon.bootstrap.BootstrapApplication"
    }
}
