plugins {
    `java-library`
}

group = "com.yorel.muxon"
version = "0.1.0"

dependencies {
    api(project(":libs:core-api"))
    implementation("jakarta.enterprise:jakarta.enterprise.cdi-api:3.0.0")
    implementation("jakarta.inject:jakarta.inject-api:2.0.1")
    implementation(libs.jackson.databind)
    compileOnly(libs.swagger.annotations)
    annotationProcessor(libs.swagger.annotations)
    testImplementation("org.junit.jupiter:junit-jupiter:5.14.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
