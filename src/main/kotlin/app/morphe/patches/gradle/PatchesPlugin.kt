/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches-gradle-plugin
 *
 * Original hard forked code:
 * https://github.com/ReVanced/revanced-patches-gradle-plugin/commit/b935371b88743e3e15dceb502ab634d99212d380
 */

package app.morphe.patches.gradle

import com.android.tools.build.apkzlib.zip.ZFile
import com.android.tools.r8.CompilationMode
import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.OutputMode
import com.android.tools.r8.utils.ArchiveResourceProvider
import org.gradle.api.JavaVersion
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.UnknownProjectException
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.FileCollection
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.publish.PublishingExtension
import org.gradle.jvm.tasks.Jar
import org.gradle.kotlin.dsl.get
import org.gradle.language.jvm.tasks.ProcessResources
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinPluginWrapper
import java.io.File
import java.util.Properties

@Suppress("unused")
abstract class PatchesPlugin : Plugin<Project> {
    private companion object {
        const val PATCHER_GROUP = "io.github.morpheapp"
        const val PATCHER_NAME = "morphe-patcher"

        /**
         * Groups Morphe Patcher is published under. Versions before the move to Maven Central
         * are only on GitHub Packages, under the app.morphe group.
         */
        val PATCHER_GROUPS = setOf(PATCHER_GROUP, "app.morphe")
    }

    override fun apply(project: Project) {
        val extension = project.extensions.create("patches", PatchesExtension::class.java)

        project.configureDependencies()
        project.configureKotlin()
        project.configureJava()
        project.configureConsumeExtensions(extension)
        project.configureJarTask(extension)
        project.configurePublishing(extension)
    }

    /**
     * Adds the dependency Morphe Patcher to the project, and SMALI if the project declares it.
     * They are declared in the version catalog of the respective project,
     * as libraries or, in older projects, as versions only.
     *
     * These dependencies are added to a separate "patcherProvided" configuration
     * because they are provided at runtime by the application that loads the patches.
     * The "implementation" configuration extends from "patcherProvided" so that these
     * dependencies are still available for compilation and runtime tasks,
     * but they can be excluded when bundling dependencies into the patches file.
     */
    @Suppress("UnstableApiUsage")
    private fun Project.configureDependencies() {
        val patcherProvidedScope = configurations.dependencyScope("patcherProvided").get()
        configurations.resolvable("patcherProvidedClasspath") {
            it.extendsFrom(patcherProvidedScope)
        }

        afterEvaluate {
            configurations.getByName("implementation").extendsFrom(patcherProvidedScope)

            val catalog = extensions.getByType(VersionCatalogsExtension::class.java).named("libs")

            // A library entry lets dependency update tools see the dependency.
            // A bare version entry is still accepted, so older projects keep building.
            operator fun String.invoke(alias: String) {
                val library = catalog.findLibrary(alias)
                if (library.isPresent) {
                    dependencies.addProvider("patcherProvided", library.get())
                    return
                }

                dependencies.add(
                    "patcherProvided",
                    "$this:" + catalog.findVersion(alias).orElseThrow {
                        IllegalArgumentException("Library or version with alias $alias not found in version catalog")
                    },
                )
            }

            // A version-only entry resolves from Maven Central. A library entry is used as declared,
            // so projects that still declare the old app.morphe group keep resolving it from GitHub Packages.
            "$PATCHER_GROUP:$PATCHER_NAME"(PATCHER_NAME)

            // Morphe Patcher 2.10.0 and newer bring the SMALI version they are built with.
            // Projects that use an older version must declare it.
            if (catalog.findLibrary("smali").isPresent || catalog.findVersion("smali").isPresent) {
                "com.github.MorpheApp.smali:smali"("smali")
            }
        }
    }

    /**
     * Configures the Kotlin plugin with JVM 11 as the target because JVM 11 is the target on Android.
     */
    private fun Project.configureKotlin() {
        pluginManager.apply(KotlinPluginWrapper::class.java)

        extensions.configure<KotlinJvmProjectExtension>("kotlin") {
            it.compilerOptions {
                jvmTarget.set(JvmTarget.JVM_11)
            }
        }
    }

    /**
     * Configures the Java plugin with Java 11 as the target because Java 11 is the target on Android.
     * Additionally, adds sources and Javadoc JARs, as patches have a public API.
     */
    private fun Project.configureJava() {
        extensions.configure<JavaPluginExtension>("java") {
            it.targetCompatibility = JavaVersion.VERSION_11

            it.withSourcesJar()
            it.withJavadocJar()
        }
    }

    /**
     * Adds a task that compiles the patches to DEX, adds it to the patches file to use on Android
     * and signs the patches file if a signing key is set.
     * Adds a task to create that signing key.
     * Adds the publishing plugin to publish the patches API, configured with the "about" information.
     */
    private fun Project.configurePublishing(patchesExtension: PatchesExtension) {
        val buildAndroid = tasks.register("buildAndroid") { task ->
            task.description = "Builds the project for Android by compiling to DEX and adding it to the patches file."
            task.group = "build"

            val jarTask = tasks.named("jar", Jar::class.java)
            task.dependsOn(jarTask)

            // Resolve everything from the project here, as the project is not available
            // while the task runs with the configuration cache.
            val patchesFile = jarTask.flatMap { it.archiveFile }
            val workingDirectory = layout.buildDirectory.dir("morphe")
            val runtimeClasspath: FileCollection = configurations.getByName("runtimeClasspath")
            val compileClasspath: FileCollection = configurations.getByName("compileClasspath")
            val androidJar = getAndroidJar()
            val rootDirectory = rootDir

            task.doLast {
                val patchesFile = patchesFile.get().asFile
                val classesZipFile = workingDirectory.get().asFile.also(File::mkdirs).resolve("classes.zip")

                val d8Builder = D8Command.builder()
                    .addProgramResourceProvider(ArchiveResourceProvider.fromArchive(patchesFile.toPath(), true))
                    .setMode(CompilationMode.RELEASE)
                    .setOutput(classesZipFile.toPath(), OutputMode.DexIndexed)
                    .setMinApiLevel(26)

                // Add android.jar as a library to D8 to allow desugaring if it is found.
                androidJar?.let {
                    d8Builder.addLibraryFiles(it.toPath())
                }

                // Add the compile and runtime classpath to D8 to allow desugaring project dependencies.
                val classpathFiles = (runtimeClasspath.files + compileClasspath.files)
                    .filter { it.exists() && it != patchesFile }
                    .distinctBy { it.absolutePath }
                    .map { it.toPath() }

                if (classpathFiles.isNotEmpty()) {
                    d8Builder.addClasspathFiles(classpathFiles)
                }

                d8Builder.build().let(D8::run)

                ZFile.openReadWrite(patchesFile).use { zFile ->
                    zFile.mergeFrom(ZFile.openReadOnly(classesZipFile)) { false }
                }

                if (!BundleSigning.sign(patchesFile, rootDirectory) &&
                    rootDirectory.resolve(BundleSigning.PUBLIC_KEY_FILE).exists()
                ) {
                    task.logger.warn("No signing key is set, ${patchesFile.name} is not signed")
                }
            }
        }

        tasks.register("generateSigningKey") { task ->
            task.description = "Creates the key pair that signs the patches file."
            task.group = "build"

            val rootDirectory = rootDir

            task.doLast {
                BundleSigning.generateKey(rootDirectory)
                task.logger.lifecycle(
                    "Created ${BundleSigning.PUBLIC_KEY_FILE} to commit and ${BundleSigning.PRIVATE_KEY_FILE} " +
                        "to keep private, see the README of the patches template"
                )
            }
        }

        pluginManager.apply("maven-publish")

        extensions.configure(PublishingExtension::class.java) { extension ->
            // Necessary for the signing plugin for a publication to be created
            // and the signing plugin to sign the publication, when no repositories are defined.
            extension.repositories.mavenLocal {
                it.name = "DummyMavenLocal"
            }
        }

        // Used by gradle-semantic-release-plugin.
        // Tracking: https://github.com/KengoTODA/gradle-semantic-release-plugin/issues/435
        tasks["publish"].apply {
            dependsOn(buildAndroid)
        }
    }

    /**
     * Configures the project to consume the extension artifacts and add them to the resources of the patches project.
     */
    @Suppress("UnstableApiUsage")
    private fun Project.configureConsumeExtensions(patchesExtension: PatchesExtension) {
        val extensionsProject = try {
            project(patchesExtension.extensionsProjectPath ?: return)
        } catch (e: UnknownProjectException) {
            return
        }

        val extensionProjects = extensionsProject.subprojects.filter { extensionProject ->
            extensionProject.plugins.hasPlugin(ExtensionPlugin::class.java)
        }

        val extensionsDependencyScopeConfiguration =
            configurations.dependencyScope("extensionsDependencyScope").get()
        val extensionsConfiguration = configurations.resolvable("extensionConfiguration").apply {
            configure { it.extendsFrom(extensionsDependencyScopeConfiguration) }
        }

        project.dependencies.apply {
            extensionProjects.forEach { extensionProject ->
                add(
                    extensionsDependencyScopeConfiguration.name,
                    project(
                        mapOf(
                            "path" to extensionProject.path,
                            "configuration" to "extensionConfiguration",
                        ),
                    ),
                )
            }
        }

        tasks.named("processResources", ProcessResources::class.java) { task ->
            task.from(extensionsConfiguration)
        }
    }

    /**
     * Configure the JAR task to bundle implementation dependencies into the patches file
     * and set the manifest with the "about" information from the extension.
     * Then adds the index of the classes that hold patches to the patches file, see [PatchClassIndex].
     *
     * Dependencies from the "patcherProvided" configuration (Morphe Patcher and SMALI)
     * are excluded because they are provided at runtime by the application that loads the patches.
     */
    private fun Project.configureJarTask(patchesExtension: PatchesExtension) {
        tasks.withType(Jar::class.java).configureEach {
            it.archiveExtension.set("mpp")
            it.duplicatesStrategy = DuplicatesStrategy.EXCLUDE

            // Bundle implementation dependencies into the jar, excluding patcher-provided ones.
            // Compares by module identity (group:name) rather than file identity so that
            // version differences (e.g. Kotlin stdlib version from the Kotlin plugin vs.
            // the version transitively provided by morphe-patcher) don't cause provided
            // dependencies to leak into the jar.
            it.from(provider {
                val runtimeConfig = configurations.getByName("runtimeClasspath")
                val providedConfig = configurations.getByName("patcherProvidedClasspath")

                val providedModules = providedConfig.resolvedConfiguration.resolvedArtifacts
                    .mapTo(mutableSetOf()) { artifact ->
                        "${artifact.moduleVersion.id.group}:${artifact.moduleVersion.id.name}"
                    }

                runtimeConfig.resolvedConfiguration.resolvedArtifacts
                    .filterNot { artifact ->
                        "${artifact.moduleVersion.id.group}:${artifact.moduleVersion.id.name}" in providedModules
                    }
                    .map { artifact ->
                        if (artifact.file.isDirectory) artifact.file else zipTree(artifact.file)
                    }
            })

            // Exclude files from dependencies that must not be merged into the jar.
            it.exclude(
                "META-INF/versions/*/module-info.class",
                "META-INF/*.SF",
                "META-INF/*.DSA",
                "META-INF/*.RSA",
                "META-INF/MANIFEST.MF",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                // Written for the classes of this patches file only.
                "META-INF/morphe/patch-classes",
                "**/module-info.class",
            )

            it.manifest.apply {
                attributes["Name"] = patchesExtension.about.name
                attributes["Description"] = patchesExtension.about.description
                attributes["Version"] = project.version.toString()
                attributes["Timestamp"] = System.currentTimeMillis().toString()
                attributes["Source"] = patchesExtension.about.source
                attributes["Author"] = patchesExtension.about.author
                attributes["Contact"] = patchesExtension.about.contact
                attributes["Website"] = patchesExtension.about.website
                attributes["License"] = patchesExtension.about.license

                configurations
                    .getByName("implementation")
                    .allDependencies
                    .firstOrNull { dependency -> dependency.group in PATCHER_GROUPS && dependency.name == PATCHER_NAME }
                    ?.version?.let { version ->
                        attributes["Patcher-Version"] = version
                    }
            }
        }

        // Only the patches file, not the sources and Javadoc JARs.
        tasks.named("jar", Jar::class.java) { task ->
            val runtimeClasspath: FileCollection = configurations.getByName("runtimeClasspath")

            task.doLast {
                PatchClassIndex.write(
                    task.archiveFile.get().asFile,
                    runtimeClasspath.files,
                    task.logger,
                )
            }
        }
    }

    /**
     * Tries to find the android.jar in the Android SDK.
     */
    private fun Project.getAndroidJar(): File? {
        val sdkDir = getAndroidSdkDir() ?: return null
        val platformsDir = File(sdkDir, "platforms")
        if (!platformsDir.exists()) return null

        // Find the latest platform version.
        return platformsDir.listFiles()
            ?.filter { it.isDirectory && File(it, "android.jar").exists() }
            ?.maxByOrNull { it.name }
            ?.let { File(it, "android.jar") }
    }

    /**
     * Tries to find the Android SDK directory.
     */
    private fun Project.getAndroidSdkDir(): File? {
        // 1. Try sdk.dir in local.properties
        val localPropertiesFile = rootProject.file("local.properties")
        if (localPropertiesFile.exists()) {
            val properties = Properties()
            localPropertiesFile.inputStream().use { properties.load(it) }
            properties.getProperty("sdk.dir")?.let { return File(it) }
        }

        // 2. Try environment variables
        System.getenv("ANDROID_HOME")?.let { return File(it) }
        System.getenv("ANDROID_SDK_ROOT")?.let { return File(it) }

        // 3. Try default locations
        val homeDir = System.getProperty("user.home")
        val defaultLocations = listOf(
            File(homeDir, "Library/Android/sdk"), // macOS
            File(homeDir, "Android/Sdk"), // Linux
        )
        return defaultLocations.firstOrNull { it.exists() }
    }
}
