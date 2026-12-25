import java.io.File
import java.util.Locale

plugins {
    id("com.gtnewhorizons.gtnhconvention")
}

project.extra["modVersion"] = "2.7.2"
val gridDeckVersion = project.extra["modVersion"].toString()

val enableFaultTest = project.hasProperty("enableFaultTest")
val skipWebBuild = project.hasProperty("skipWebBuild")

if (enableFaultTest) {
    sourceSets.named("main") {
        java.srcDir("src/faulttest/java")
    }
}

val buildWebSpa by tasks.registering {
    group = "build"
    description = "Builds the GridDeck Web SPA (npm ci if missing, typecheck, Vite build + precompress)."

    onlyIf { !skipWebBuild }

    inputs.property("modVersion", gridDeckVersion)
    inputs.dir("web/src")
    if (file("web/public").isDirectory) {
        inputs.dir("web/public")
    }
    if (file("web/scripts").isDirectory) {
        inputs.dir("web/scripts")
    }
    inputs.file("web/index.html")
    inputs.file("web/package.json")
    inputs.file("web/package-lock.json")
    inputs.file("web/vite.config.ts")
    inputs.file("web/tsconfig.json")
    outputs.dir("src/main/resources/assets/griddeck/web")

    doLast {
        val webDir = file("web")
        if (!webDir.isDirectory) {
            throw GradleException("Missing web/ directory at ${webDir.absolutePath}")
        }
        val isWindows = System.getProperty("os.name").lowercase(Locale.ROOT).contains("win")
        val npmExecutable = if (isWindows) "npm.cmd" else "npm"

        fun runNpm(vararg args: String) {
            val command = listOf(npmExecutable) + args.toList()
            logger.lifecycle("[buildWebSpa] Running: ${command.joinToString(" ")} (GRIDDECK_VERSION=$gridDeckVersion)")
            val pb = ProcessBuilder(command)
                .directory(webDir)
                .redirectErrorStream(true)
            pb.environment()["GRIDDECK_VERSION"] = gridDeckVersion
            val proc = pb.start()
            proc.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                reader.forEachLine { line -> logger.lifecycle("[web] $line") }
            }
            val exitCode = proc.waitFor()
            if (exitCode != 0) {
                throw GradleException(
                    "Web SPA command '${command.joinToString(" ")}' failed with exit code $exitCode"
                )
            }
        }

        if (!File(webDir, "node_modules").isDirectory) {
            runNpm("ci")
        }
        runNpm("run", "typecheck")
        runNpm("run", "build")
    }
}

tasks.named<ProcessResources>("processResources") {
    if (!skipWebBuild) {
        dependsOn(buildWebSpa)
    } else {
        mustRunAfter(buildWebSpa)
    }

    inputs.property("enableFaultTest", enableFaultTest)
    inputs.property("skipWebBuild", skipWebBuild)

    from(rootProject.file("LICENSE")) {
        into("META-INF")
    }

    doFirst {
        val webIndex = file("src/main/resources/assets/griddeck/web/index.html")
        if (!webIndex.isFile) {
            throw GradleException(
                "Missing built Web SPA assets under src/main/resources/assets/griddeck/web/index.html! " +
                    "Run without -PskipWebBuild or run 'npm run build' in web/."
            )
        }
        val webSrcDir = file("web/src")
        if (webSrcDir.isDirectory) {
            val newestSrc = webSrcDir.walkTopDown()
                .filter { it.isFile }
                .maxByOrNull { it.lastModified() }
            if (newestSrc != null && newestSrc.lastModified() > webIndex.lastModified() + 2000L) {
                val msg = "Stale Web SPA assets: ${newestSrc.relativeTo(projectDir)} is newer than " +
                    "src/main/resources/assets/griddeck/web/index.html."
                if (!skipWebBuild) {
                    throw GradleException("$msg Run without -x buildWebSpa or run 'npm run build' in web/.")
                } else {
                    logger.warn("[GridDeck] WARNING: $msg (skipping failure because -PskipWebBuild is set)")
                }
            }
        }
    }

    doLast {
        if (!destinationDir.resolve("assets/griddeck/web/index.html").isFile) {
            throw GradleException("Missing packaged assets/griddeck/web/index.html in processed resources!")
        }
        if (!destinationDir.resolve("META-INF/LICENSE").isFile) {
            throw GradleException("Missing packaged META-INF/LICENSE in processed resources!")
        }
        if (!destinationDir.resolve("META-INF/THIRD-PARTY-NOTICES.txt").isFile) {
            throw GradleException("Missing packaged META-INF/THIRD-PARTY-NOTICES.txt in processed resources!")
        }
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

tasks.matching { it.name == "sourcesJar" }.configureEach {
    if (!skipWebBuild) {
        dependsOn(buildWebSpa)
    } else {
        mustRunAfter(buildWebSpa)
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
            "betterquesting.",
            "com.general000.griddeck.ext.",
            "net.minecraft.client.",
            "org.lwjgl."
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

        val extBridgeOnlyForbidden = listOf(
            "appeng.",
            "gregtech.",
            "betterquesting.",
            "net.minecraft.client.",
            "org.lwjgl."
        )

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
                    if (!insideBridge) {
                        for (bad in extBridgeOnlyForbidden) {
                            if (imp.startsWith(bad)) {
                                violations.add("${f.relativeTo(projectDir)}:${idx + 1} [bridge-cage] third-party/client import '$imp' must reside under ext/$myExtId/bridge/")
                            }
                        }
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

val griddeckApiJar by tasks.registering(Jar::class) {
    group = "build"
    description = "Builds the compile-only GridDeck Core SPI JAR (com.general000.griddeck.core.spi.* only)."
    dependsOn(tasks.named("compileJava"))

    archiveBaseName.set("griddeck-api")
    archiveVersion.set(gridDeckVersion)
    archiveClassifier.set("")

    from(sourceSets.named("main").map { it.output.classesDirs }) {
        include("com/general000/griddeck/core/spi/**")
    }
    from(rootProject.file("LICENSE")) {
        into("META-INF")
    }
    manifest {
        attributes(
            "Automatic-Module-Name" to "com.general000.griddeck.api",
            "Implementation-Title" to "GridDeck Core SPI (Compile-Only)",
            "Implementation-Version" to gridDeckVersion,
            "GridDeck-Core-API" to "4"
        )
    }
}
