plugins {
    id("com.gtnewhorizons.gtnhconvention")
}

project.extra["modVersion"] = "1.0.0-alpha.3"

val enableFaultTest = project.hasProperty("enableFaultTest")

if (enableFaultTest) {
    sourceSets.named("main") {
        java.srcDir("src/faulttest/java")
    }
}

tasks.named<ProcessResources>("processResources") {
    inputs.property("enableFaultTest", enableFaultTest)
    doLast {
        if (enableFaultTest) {
            val extraFile = file("src/faulttest/resources/griddeck-faulttest-services.txt")
            val svcFile = destinationDir.resolve("META-INF/services/com.general000.griddeck.core.spi.GridDeckExtension")
            if (extraFile.isFile && svcFile.isFile) {
                val base = svcFile.readText(Charsets.UTF_8).trimEnd()
                val extra = extraFile.readText(Charsets.UTF_8).trim()
                if (extra.isNotEmpty()) {
                    svcFile.writeText(base + "\n" + extra + "\n", Charsets.UTF_8)
                }
            }
        }
    }
}

val verifyCoreBoundary by tasks.registering {
    group = "verification"
    description = "Enforces strict package isolation for core/, cross-extension boundaries, and bridge/ cages."

    doLast {
        val rootDir = file("src/main/java/com/general000/griddeck")
        val faultDir = file("src/faulttest/java/com/general000/griddeck")
        val violations = mutableListOf<String>()
        val importRegex = Regex("""^\s*import\s+(?:static\s+)?([A-Za-z0-9_.*]+)\s*;""")

        val coreForbidden = listOf(
            "appeng.",
            "gregtech.",
            "com.general000.griddeck.ext.",
            "net.minecraft.client.",
            "org.lwjgl.opengl.",
            "org.lwjgl.input.",
            "org.lwjgl.openal."
        )

        val coreDir = rootDir.resolve("core")
        if (coreDir.isDirectory) {
            coreDir.walkTopDown().filter { it.isFile && it.extension == "java" }.forEach { f ->
                f.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
                    val m = importRegex.find(line) ?: return@forEachIndexed
                    val imp = m.groupValues[1]
                    for (bad in coreForbidden) {
                        if (imp.startsWith(bad)) {
                            violations.add("${f.relativeTo(projectDir)}:${idx + 1} [core-isolation] forbidden import '$imp'")
                        }
                    }
                }
            }
        }

        val extRoots = listOf(rootDir.resolve("ext"), faultDir.resolve("ext")).filter { it.isDirectory }
        val extPkgPrefix = "com.general000.griddeck.ext."
        for (extRoot in extRoots) {
            extRoot.walkTopDown().filter { it.isFile && it.extension == "java" }.forEach { f ->
                val rel = f.relativeTo(extRoot).path.replace('\\', '/')
                val parts = rel.split('/')
                if (parts.size < 2) return@forEach
                val myExtId = parts[0]
                val insideBridge = parts.size >= 3 && parts[1] == "bridge"

                f.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
                    val m = importRegex.find(line) ?: return@forEachIndexed
                    val imp = m.groupValues[1]
                    if (imp.startsWith(extPkgPrefix)) {
                        val rest = imp.removePrefix(extPkgPrefix)
                        val targetExtId = rest.substringBefore('.')
                        if (targetExtId != myExtId) {
                            violations.add("${f.relativeTo(projectDir)}:${idx + 1} [cross-ext] ext '$myExtId' cannot import ext '$targetExtId' ('$imp')")
                        }
                    }
                    if (!insideBridge && (imp.startsWith("appeng.") || imp.startsWith("gregtech."))) {
                        violations.add("${f.relativeTo(projectDir)}:${idx + 1} [bridge-cage] third-party import '$imp' must reside under ext/$myExtId/bridge/")
                    }
                }
            }
        }

        if (violations.isNotEmpty()) {
            throw GradleException("Core/Extension boundary violations found:\n" + violations.joinToString("\n"))
        }
        logger.lifecycle("verifyCoreBoundary PASSED (enableFaultTest=$enableFaultTest)")
    }
}

tasks.named("compileJava") {
    dependsOn(verifyCoreBoundary)
}

tasks.named("check") {
    dependsOn(verifyCoreBoundary)
}
