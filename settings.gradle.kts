pluginManagement {
    repositories {
        // The Spring Boot plugin is published to Maven Central as well as the plugin portal.
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "velocache"

include("core", "tools", "proxy", "origin-api")
