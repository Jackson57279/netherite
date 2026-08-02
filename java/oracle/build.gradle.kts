plugins {
    id("fabric-loom") version "1.17.17"
    java
}

group = "net.netherite"
version = "0.1.0"

java {
    // Plan pins JDK 21 (the MC 1.21.11 class-file target); toolchain enforces it
    // even when the launcher JVM is newer.
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

repositories {
    maven("https://maven.parchmentmc.org/")
}

dependencies {
    minecraft("com.mojang:minecraft:${property("minecraft_version")}")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:${property("loader_version")}")
}

loom {
    accessWidenerPath = file("src/main/resources/netherite.accesswidener")
    runs {
        named("client") {
            programArgs("--width", "1280", "--height", "720")
            // bench session: auto-join the chunkgen server
            if (System.getenv("NETHERITE_QUICKPLAY") != null) {
                programArgs("--quickPlayMultiplayer", System.getenv("NETHERITE_QUICKPLAY"))
            }
        }
    }
}

tasks.withType<JavaCompile> { options.release = 21 }
