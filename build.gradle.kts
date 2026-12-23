plugins {
    kotlin("jvm") version "2.5.0"
    id("com.gradleup.shadow") version "8.3.0"
    id("xyz.jpenilla.run-paper") version "2.3.1"
}

group = "net.Mirik9724"
version = "0.1.5"

repositories {
    mavenCentral()
    maven("https://hub.spigotmc.org/nexus/content/repositories/snapshots/") {
        name = "spigotmc-repo"
    }
    maven("https://repo.codemc.org/repository/maven-public/")
    maven { url = uri("https://jitpack.io") }
    maven("https://libraries.minecraft.net/")
}

val chatExStub by sourceSets.creating

dependencies {
    compileOnly("org.spigotmc:spigot-api:1.20.1-R0.1-SNAPSHOT")
    implementation("com.google.code.gson:gson:2.10.1")
    
    // JDA (Java Discord API) for robust, production-grade network/gateway stack
    implementation("net.dv8tion:JDA:5.2.1") {
        exclude(module = "opus-java")
        exclude(module = "tink")
    }

    compileOnly("com.github.Mirik9724:MirikAPI:v0.1.5.10")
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
    
    shadowJar {
        archiveClassifier.set("all")
        exclude("META-INF/*.SF")
        exclude("META-INF/*.DSA")
        exclude("META-INF/*.RSA")
        exclude("META-INF/versions/9/module-info.class")
        
        // Do NOT relocate jda/okhttp/trove/etc if ASM remapper fails on kotlin annotations
        // Instead, just bundle them without relocation or let shadow handle default rules.
    }
}

val targetJavaVersion = 21
java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

tasks.withType<JavaCompile> {
    options.release.set(targetJavaVersion)
    options.forkOptions.javaHome = file("F:/Program/jdk/AmC-25")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile> {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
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
