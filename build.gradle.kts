plugins {
    java
    id("org.springframework.boot") version "3.5.0"
    id("io.spring.dependency-management") version "1.1.5"
}

java {
    // Builds with JDK 25 whatever JVM runs Gradle
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

group = "com.dskroba"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    annotationProcessor("org.springframework.boot:spring-boot-configuration-processor")
    //RocksDB dependency
    implementation("org.rocksdb:rocksdbjni:9.8.4")

    implementation("com.google.code.gson:gson")
    implementation("com.google.guava:guava:33.4.0-jre")
    //Generate QR codes
    implementation("com.google.zxing:javase:3.5.4")

    testImplementation(platform("org.junit:junit-bom:5.10.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

// Application: build/libs/wireguard-vpn.jar (the name devops/deploy.sh uploads)
tasks.bootJar {
    archiveFileName.set("wireguard-vpn.jar")
}

tasks.jar {
    enabled = false
}

// Console client: build/libs/wireguard-vpn-console.jar
val consoleBootJar by tasks.registering(org.springframework.boot.gradle.tasks.bundling.BootJar::class) {
    group = "build"
    description = "Assembles executable jar of the console client"
    archiveFileName.set("wireguard-vpn-console.jar")
    mainClass.set("com.dskroba.vpn.console.VpnConsoleClient")
    targetJavaVersion.set(java.targetCompatibility)
    classpath(sourceSets.main.get().runtimeClasspath)
}

tasks.assemble {
    dependsOn(consoleBootJar)
}