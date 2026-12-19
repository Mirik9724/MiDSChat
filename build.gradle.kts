plugins {
    kotlin("jvm") version "2.4.0-RC"
    id("com.gradleup.shadow") version "8.3.0"
    id("xyz.jpenilla.run-paper") version "2.3.1"
}

group = "net.Mirik9724"
version = "0.1.4.1"

repositories {
    mavenCentral()
    maven("https://hub.spigotmc.org/nexus/content/repositories/snapshots/") {
        name = "spigotmc-repo"
    }
    maven("https://repo.codemc.org/repository/maven-public/")
    maven { url = uri("https://jitpack.io") }
    maven("https://libraries.minecraft.net/")
}

// ChatEx — платный плагин, его jar не лежит в репозитории.
// Если libs/ChatEx.jar есть — компилируемся против него,
// иначе берём compile-only заглушку, чтобы проект собирался на любой машине.
// Заглушка в итоговый jar НЕ попадает: в рантайме класс предоставляет сам ChatEx.
val chatExStub by sourceSets.creating

dependencies {
    compileOnly("org.spigotmc:spigot-api:1.20.1-R0.1-SNAPSHOT")
    implementation("com.google.code.gson:gson:2.10.1")
    compileOnly("com.github.Mirik9724:MirikAPI:v0.1.5.10")
    compileOnly("com.github.LeonMangler:SuperVanish:6.2.18-3")
    compileOnly("net.skinsrestorer:skinsrestorer-api:15.0.10")

    add(chatExStub.implementationConfigurationName, "org.spigotmc:spigot-api:1.20.1-R0.1-SNAPSHOT")

    if (file("libs/ChatEx.jar").exists()) {
        compileOnly(files("libs/ChatEx.jar"))
    } else {
        compileOnly(chatExStub.output)
    }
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
