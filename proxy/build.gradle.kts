plugins {
    id("org.springframework.boot")
}

dependencies {
    implementation(project(":core"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.lettuce:lettuce-core")
    implementation("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
}

// ONNX Runtime loads a native library; say so up front instead of getting a JVM warning.
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
tasks.named<org.springframework.boot.gradle.tasks.run.BootRun>("bootRun") {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// JMH microbenchmarks of model scoring, in their own source set so they never reach the
// boot jar or the tests. Run: ./gradlew :proxy:jmh  (results: proxy/build/jmh/results.txt)
val jmh by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output + configurations.runtimeClasspath.get()
    runtimeClasspath += output + compileClasspath
}
dependencies {
    "jmhImplementation"("org.openjdk.jmh:jmh-core:1.37")
    "jmhAnnotationProcessor"("org.openjdk.jmh:jmh-generator-annprocess:1.37")
}
tasks.register<JavaExec>("jmh") {
    group = "benchmark"
    description = "Runs the JMH scoring benchmarks."
    classpath = jmh.runtimeClasspath
    mainClass.set("org.openjdk.jmh.Main")
    workingDir = rootDir
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val results = layout.buildDirectory.file("jmh/results.txt")
    outputs.upToDateWhen { false }
    doFirst { results.get().asFile.parentFile.mkdirs() }
    args(listOf("-rf", "text", "-rff", results.get().asFile.path) +
        ((project.findProperty("jmhArgs") as String?)?.split(" ")?.filter { it.isNotBlank() } ?: emptyList()))
}
