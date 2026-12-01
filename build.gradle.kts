import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "1.9.24"
    `java-library`
}

group = "rw.matchstats"
version = "1.8.14"

repositories {
    mavenCentral()
}

val rwHpsJar: String = properties["rwHpsJar"] as? String
    ?: "libs/Server-All.jar"

dependencies {
    compileOnly(files(rwHpsJar))
    compileOnly(files(properties["rwHpsCoreJar"] as? String ?: "libs/Server-Core.jar"))
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

tasks.jar {
    archiveBaseName.set("RW-MatchStats")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from("src/main/resources")
}
