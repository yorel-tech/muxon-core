plugins {
    application
}

// A program of its own, as a plugin by somebody else would be. It uses only the library.
dependencies {
    implementation(project(":libs:plugin-sdk"))
    implementation("org.postgresql:postgresql:42.7.8")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.17")

    testImplementation("org.junit.jupiter:junit-jupiter:5.14.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass = "com.yorel.muxon.sample.SamplePlugin"
}

tasks.test {
    useJUnitPlatform()
}
