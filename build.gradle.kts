import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin)
    `java-gradle-plugin`
    alias(libs.plugins.plugin.publish)
}

group = "software.morphe"

repositories {
    mavenLocal()
    mavenCentral()
    google()
}

dependencies {
    implementation(libs.android.application)
    implementation(libs.guava)
    implementation(libs.bcprov)
    implementation(libs.kotlin)

    implementation(gradleApi())
    implementation(gradleKotlinDsl())
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

gradlePlugin {
    website = "https://morphe.software"
    vcsUrl = "https://github.com/MorpheApp/morphe-patches-gradle-plugin"

    plugins {
        create("patchesSettingsPlugin") {
            id = "software.morphe.patches"
            implementationClass = "app.morphe.patches.gradle.SettingsPlugin"
            version = version
            description = "Plugin to configure a Morphe Patches project."
            displayName = "Morphe Patches Gradle settings plugin"
            tags = listOf("morphe", "patches", "android")
        }
    }
}

publishing {
    repositories {
        // Kept so existing projects that resolve the plugin from GitHub Packages keep working.
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/MorpheApp/morphe-patches-gradle-plugin")
            credentials {
                username = System.getenv("GITHUB_ACTOR")
                password = System.getenv("GITHUB_TOKEN")
            }
        }
    }
}

// The release tooling runs a single publish task, publishPlugins when it exists.
// Make it also publish to GitHub Packages.
tasks.named("publishPlugins") {
    dependsOn("publish")
}
