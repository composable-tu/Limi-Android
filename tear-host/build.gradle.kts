import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.kotlinJvm)
}

group = "dev.tear"
version = "0.4.0"

java {
  sourceCompatibility = JavaVersion.VERSION_25
  targetCompatibility = JavaVersion.VERSION_25
}

kotlin {
  compilerOptions {
    jvmTarget = JvmTarget.JVM_25
  }
}
