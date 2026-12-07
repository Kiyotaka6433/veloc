import org.springframework.boot.gradle.plugin.SpringBootPlugin

plugins {
    id("org.springframework.boot") version "4.1.2" apply false
}

subprojects {
    apply(plugin = "java")

    group = "io.velocache"
    version = "0.1.0-SNAPSHOT"

    repositories {
        mavenCentral()
    }

    // Compile for Java 25 (LTS) whatever newer JDK runs the build.
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(25)
        options.encoding = "UTF-8"
    }

    dependencies {
        // Spring Boot's BOM pins versions for every module, including the plain-Java ones.
        "implementation"(platform(SpringBootPlugin.BOM_COORDINATES))
        "testImplementation"("org.junit.jupiter:junit-jupiter")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }
}
