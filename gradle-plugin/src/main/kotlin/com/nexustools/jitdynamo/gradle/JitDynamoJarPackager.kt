package com.nexustools.jitdynamo.gradle

import org.gradle.api.GradleException
import java.io.File
import java.io.FileOutputStream
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import javax.tools.ToolProvider

/**
 * Compiles generated Java sources (`11` bytecode) and packages them into a self-contained JAR.
 */
class JitDynamoJarPackager {
    fun packageJavaDirectoryToJar(
        javaSourceRoot: File,
        outputJar: File,
        extraClasspath: List<File> = emptyList()
    ): File {
        if (!javaSourceRoot.isDirectory) {
            throw GradleException("Java source root does not exist for JAR packaging: ${javaSourceRoot.absolutePath}")
        }
        val javaFiles = javaSourceRoot.walkTopDown()
            .filter { it.isFile && it.extension.equals("java", ignoreCase = true) }
            .sortedBy { it.absolutePath }
            .toList()
        if (javaFiles.isEmpty()) {
            throw GradleException("No generated .java files found under ${javaSourceRoot.absolutePath} to package into ${outputJar.name}")
        }

        val compiler = ToolProvider.getSystemJavaCompiler()
            ?: throw GradleException("No system JavaCompiler available to compile generated sources into ${outputJar.name}")

        val classesDir = File(outputJar.parentFile ?: javaSourceRoot.parentFile, "jitdynamo-jar-classes-${System.nanoTime()}")
        classesDir.mkdirs()
        try {
            val classpathEntries = LinkedHashSet<String>()
            System.getProperty("java.class.path")
                ?.split(File.pathSeparator)
                ?.filter { it.isNotBlank() }
                ?.forEach { classpathEntries.add(it) }
            extraClasspath.filter { it.exists() }.forEach { classpathEntries.add(it.absolutePath) }

            val diagnostics = StringWriter()
            compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8).use { fileManager ->
                val compilationUnits = fileManager.getJavaFileObjectsFromFiles(javaFiles)
                val options = buildList {
                    add("--release")
                    add("11")
                    if (classpathEntries.isNotEmpty()) {
                        add("-classpath")
                        add(classpathEntries.joinToString(File.pathSeparator))
                    }
                    add("-d")
                    add(classesDir.absolutePath)
                }
                val ok = compiler.getTask(diagnostics, fileManager, null, options, null, compilationUnits).call()
                if (ok != true) {
                    throw GradleException("Failed to compile generated Java sources into JAR:\n$diagnostics")
                }
            }

            outputJar.parentFile?.mkdirs()
            val manifest = Manifest().apply {
                mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                mainAttributes[Attributes.Name("Created-By")] = "JitDynamo Gradle Plugin"
            }
            JarOutputStream(FileOutputStream(outputJar), manifest).use { jarOut ->
                classesDir.walkTopDown()
                    .filter { it.isFile }
                    .sortedBy { it.relativeTo(classesDir).path }
                    .forEach { classFile ->
                        val entryName = classFile.relativeTo(classesDir).path.replace(File.separatorChar, '/')
                        val entry = JarEntry(entryName)
                        entry.time = classFile.lastModified()
                        jarOut.putNextEntry(entry)
                        classFile.inputStream().use { it.copyTo(jarOut) }
                        jarOut.closeEntry()
                    }
            }
            return outputJar
        } finally {
            classesDir.deleteRecursively()
        }
    }
}
