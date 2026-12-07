plugins {
    application
}

dependencies {
    implementation(project(":core"))
}

application {
    mainClass.set("io.velocache.tools.Main")
    applicationDefaultJvmArgs = listOf("-Xmx2g")
}
