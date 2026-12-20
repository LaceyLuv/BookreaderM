package org.bookreader.mobile

import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertTrue
import org.junit.Test

class BaselineProfileRulesTest {
    @Test fun everyBaselineProfileRuleMatchesCompiledAppClasses() {
        val profile = listOf(
            File("src/main/baseline-prof.txt"),
            File("androidApp/src/main/baseline-prof.txt"),
        ).firstOrNull { it.isFile }
        assertTrue("Expected baseline-prof.txt to exist", profile != null)

        val compiledClasses = collectAppClassNames()
        assertTrue("Expected compiled org/bookreader/mobile classes on classpath", compiledClasses.isNotEmpty())

        val rules = requireNotNull(profile).readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        assertTrue("Expected non-empty baseline-prof.txt rules", rules.isNotEmpty())

        val unmatched = mutableListOf<String>()
        for (rule in rules) {
            val matched = when {
                rule.startsWith("L") && rule.endsWith(";") -> {
                    val internalName = rule.substring(1, rule.length - 1)
                    internalName in compiledClasses
                }
                rule.contains("**->") -> {
                    val descriptorStart = rule.indexOf('L')
                    val wildcardStart = rule.indexOf("**->")
                    if (descriptorStart >= 0 && wildcardStart > descriptorStart) {
                        val prefix = rule.substring(descriptorStart + 1, wildcardStart)
                        compiledClasses.any { it.startsWith(prefix) }
                    } else {
                        false
                    }
                }
                else -> false
            }
            if (!matched) unmatched += rule
        }

        assertTrue(
            "Baseline profile rules did not match any compiled class:\n${unmatched.joinToString("\n")}",
            unmatched.isEmpty(),
        )
    }

    private fun collectAppClassNames(): Set<String> {
        val names = linkedSetOf<String>()
        val classpath = System.getProperty("java.class.path").orEmpty()
        for (entry in classpath.split(File.pathSeparatorChar)) {
            if (entry.isBlank()) continue
            val file = File(entry)
            when {
                file.isDirectory -> {
                    val root = File(file, "org/bookreader/mobile")
                    if (root.isDirectory) {
                        root.walkTopDown()
                            .filter { it.isFile && it.extension == "class" }
                            .forEach { classFile ->
                                val relative = classFile.relativeTo(file).invariantSeparatorsPath
                                names += relative.removeSuffix(".class")
                            }
                    }
                }
                file.isFile && (file.extension == "jar" || file.extension == "zip") -> {
                    ZipFile(file).use { zip ->
                        val entries = zip.entries()
                        while (entries.hasMoreElements()) {
                            val name = entries.nextElement().name
                            if (name.startsWith("org/bookreader/mobile/") && name.endsWith(".class")) {
                                names += name.removeSuffix(".class")
                            }
                        }
                    }
                }
            }
        }
        return names
    }
}
