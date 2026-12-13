plugins {
    kotlin("jvm") version "2.4.0-RC"
    id("com.gradleup.shadow") version "8.3.0"
    id("xyz.jpenilla.run-paper") version "2.3.1"
}

group = "net.Mirik9724"
version = "0.1.3"

repositories {
    mavenCentral()
    maven("https://hub.spigotmc.org/nexus/content/repositories/snapshots/") {
        name = "spigotmc-repo"
    }
    maven("https://repo.codemc.org/repository/maven-public/")
    maven { url = uri("https://jitpack.io") }
    maven("https://libraries.minecraft.net/")
}

dependencies {
    compileOnly("org.spigotmc:spigot-api:1.20.1-R0.1-SNAPSHOT")
    implementation("com.google.code.gson:gson:2.10.1")
    compileOnly("com.github.Mirik9724:MirikAPI:v0.1.5.10")
    compileOnly("com.github.LeonMangler:SuperVanish:6.2.18-3")
    compileOnly(files("libs/ChatEx.jar"))
    compileOnly("net.skinsrestorer:skinsrestorer-api:15.0.10")
}

tasks {
    runServer {
        minecraftVersion("1.20")
    }
}

val targetJavaVersion = 17
kotlin {
    jvmToolchain(targetJavaVersion)
}

tasks.build {
    dependsOn("shadowJar")
}

tasks.processResources {
    val props = mapOf("version" to version)
    inputs.properties(props)
    filteringCharset = "UTF-8"
    filesMatching("plugin.yml") {
        expand(props)
    }
}
