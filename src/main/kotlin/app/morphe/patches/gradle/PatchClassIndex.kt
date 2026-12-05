/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches-gradle-plugin
 */

package app.morphe.patches.gradle

import com.android.tools.build.apkzlib.zip.ZFile
import org.gradle.api.logging.Logger
import java.io.File
import java.io.InputStream
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.nio.ByteBuffer
import java.util.zip.ZipFile

/**
 * Writes the index of a patch bundle that names the classes holding its patches, so that Morphe Patcher
 * only loads these classes instead of every class of the bundle. See `PatchClassIndex` in Morphe Patcher,
 * which reads it, for the format.
 */
internal object PatchClassIndex {
    private const val ENTRY_NAME = "META-INF/morphe/patch-classes"
    private const val FORMAT_VERSION = 1
    private const val PATCH_CLASS_NAME = "app.morphe.patcher.patch.Patch"

    /**
     * Adds the index to [bundle].
     *
     * The classes are loaded but not initialized, so no patch code runs. A class that cannot be loaded or
     * inspected here may still load where patches are loaded, such as on Android, so it is named too.
     *
     * @param classpath The runtime classpath of the patches, which provides Morphe Patcher.
     */
    fun write(bundle: File, classpath: Collection<File>, logger: Logger) {
        val classNames = ZipFile(bundle).use { zip ->
            zip.entries().asSequence()
                .filter { it.name.endsWith(".class") && !it.name.startsWith("META-INF/") }
                .map { it.name.removeSuffix(".class").replace('/', '.') }
                .toList()
        }

        val urls = (listOf(bundle) + classpath.filter { it != bundle }).map { it.toURI().toURL() }
        val holders = URLClassLoader(urls.toTypedArray(), ClassLoader.getPlatformClassLoader()).use { loader ->
            val patchClass = try {
                loader.loadClass(PATCH_CLASS_NAME)
            } catch (exception: ClassNotFoundException) {
                logger.warn("Morphe Patcher is not on the classpath, ${bundle.name} has no patch class index", exception)
                return
            }

            var uninspected = 0
            classNames.filter { name ->
                try {
                    Class.forName(name, false, loader).holdsPatches(patchClass)
                } catch (error: LinkageError) {
                    uninspected++
                    logger.info("Naming $name in the patch class index, as it cannot be inspected", error)
                    true
                } catch (exception: ClassNotFoundException) {
                    uninspected++
                    logger.info("Naming $name in the patch class index, as it cannot be loaded", exception)
                    true
                }
            }.also {
                logger.info(
                    "Patch class index of ${bundle.name}: ${it.size} of ${classNames.size} classes, " +
                        "$uninspected named without inspection"
                )
            }
        }

        val text = buildString {
            appendLine("version=$FORMAT_VERSION")
            appendLine("max-class-file-version=${maxClassFileVersion(bundle)}")
            holders.forEach(::appendLine)
        }

        ZFile.openReadWrite(bundle).use { zFile ->
            zFile.add(ENTRY_NAME, text.byteInputStream())
        }
    }

    /**
     * If the class has a public static field holding a patch, or a public static method without parameters
     * returning one. These are what Morphe Patcher loads patches from.
     */
    private fun Class<*>.holdsPatches(patchClass: Class<*>): Boolean {
        fun isPublicStatic(modifiers: Int) = Modifier.isStatic(modifiers) && Modifier.isPublic(modifiers)

        return fields.any { patchClass.isAssignableFrom(it.type) && isPublicStatic(it.modifiers) } ||
            methods.any {
                patchClass.isAssignableFrom(it.returnType) && it.parameterCount == 0 && isPublicStatic(it.modifiers)
            }
    }

    /**
     * The newest major version of the class files of [bundle], leaving out those under META-INF/versions/,
     * which are never loaded.
     */
    private fun maxClassFileVersion(bundle: File) = ZipFile(bundle).use { zip ->
        zip.entries().asSequence()
            .filter { it.name.endsWith(".class") && !it.name.startsWith("META-INF/versions/") }
            .mapNotNull { entry -> zip.getInputStream(entry).use { it.classFileVersion() } }
            .maxOrNull() ?: 0
    }

    /**
     * The major version of the class file this stream reads, or null if it does not read a class file.
     */
    private fun InputStream.classFileVersion(): Int? {
        val header = readNBytes(8)
        if (header.size < 8) return null

        val buffer = ByteBuffer.wrap(header)
        if (buffer.int != 0xCAFEBABE.toInt()) return null
        return buffer.getShort(6).toInt() and 0xFFFF
    }
}
