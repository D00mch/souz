import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractProguardTask
import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.JavaExec
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService

fun tdlightNativeClassifier(): String {
    val osName = System.getProperty("os.name", "").lowercase()
    val osArch = System.getProperty("os.arch", "").lowercase()

    return when {
        osName.contains("mac") -> if (osArch.contains("aarch64") || osArch.contains("arm64")) {
            "macos_arm64"
        } else {
            "macos_amd64"
        }

        osName.contains("win") -> "windows_amd64"
        osName.contains("linux") -> if (osArch.contains("aarch64") || osArch.contains("arm64")) {
            "linux_arm64_gnu_ssl3"
        } else {
            "linux_amd64_gnu_ssl3"
        }

        else -> error("Unsupported OS for tdlight natives: $osName ($osArch)")
    }
}

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

val distributionPackageName = "Souz AI"
val distributionBundleId = "ru.souz"
val distributionDockName = "Souz AI"
val isMacHost = System.getProperty("os.name", "").lowercase().contains("mac")
val isWindowsHost = System.getProperty("os.name", "").startsWith("Windows", ignoreCase = true)
val macSigningEnabled = providers.gradleProperty("mac.signing.enabled").orElse("false").map(String::toBoolean)
val macSigningIdentity = providers.gradleProperty("mac.signing.identity").orNull?.trim().orEmpty().ifBlank { null }
val macNotarizationEnabled = providers.gradleProperty("mac.notarization.enabled").orElse("false").map(String::toBoolean)
val macNotarizationAppleId = providers.gradleProperty("mac.notarization.appleId")
    .orElse(providers.environmentVariable("APPLE_ID"))
    .orNull
    ?.trim()
    .orEmpty()
    .ifBlank { null }
val macNotarizationPassword = providers.gradleProperty("mac.notarization.password")
    .orElse(providers.environmentVariable("APPLE_APP_SPECIFIC_PASSWORD"))
    .orNull
    ?.trim()
    .orEmpty()
    .ifBlank { null }
val macNotarizationTeamId = providers.gradleProperty("mac.notarization.teamId").orElse("A6VYB9APPM")

val sourceAppResourcesDir = layout.projectDirectory.dir("src/main/resources")
val sourceNativeResourcesDir = rootProject.layout.projectDirectory.dir("native/src/main/resources")
val preparedAppResourcesDir = layout.buildDirectory.dir("generated/souz-app-resources")
val preparedWindowsResourcesDir = layout.buildDirectory.dir("generated/souz-windows-resource-archive")
val windowsPortableGit = if (isWindowsHost) {
    providers.gradleProperty("windows.portableGitDir").orNull?.let { rootProject.file(it) }
} else {
    null
}
val desktopRuntimeJavaLauncher = extensions.getByType<JavaToolchainService>().launcherFor {
    languageVersion.set(JavaLanguageVersion.of(21))
}

tasks.processResources {
    if (!isWindowsHost) exclude("speech/windows-x64/**")
}

kotlin.sourceSets.named("main") {
    kotlin.srcDir(if (isWindowsHost) "src/tdlightWindows/kotlin" else "src/tdlightLegacy/kotlin")
}

val prepareWindowsAppResources = windowsPortableGit?.let { git ->
    require(git.resolve("usr/bin/bash.exe").isFile && git.resolve("LICENSE.txt").isFile &&
        (git.resolve("ucrt64/bin/git.exe").isFile || git.resolve("mingw64/bin/git.exe").isFile)
    ) {
        "windows.portableGitDir must point to an extracted x64 Portable Git distribution with its license."
    }
    require(git.resolve("etc/post-install").listFiles().orEmpty().none { it.extension == "post" }) {
        "Run Portable Git's initial login in the source directory before packaging it."
    }
    tasks.register<Zip>("prepareWindowsAppResources") {
        group = "distribution"
        description = "Archive Portable Git as a single application resource."
        archiveFileName.set("git.zip")
        destinationDirectory.set(preparedWindowsResourcesDir.map { it.dir("common") })
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
        from(git) {
            exclude("etc/hosts", "etc/protocols", "etc/services", "etc/networks")
        }
    }
}

val prepareMacAppResources by tasks.registering(Sync::class) {
    group = "distribution"
    description = "Prepare app resources and mirror macOS native binaries into common/darwin-* for packaging."

    from(sourceAppResourcesDir)
    into(preparedAppResourcesDir)

    // Compose copies app resources from <root>/common + OS/target subfolders.
    // Mirror native binaries into common so they are available in
    // Contents/app/resources for macOS packaging and signing.
    from(sourceAppResourcesDir.file("darwin-arm64/libtdjni.macos_arm64.dylib")) {
        into("common/darwin-arm64")
    }
    from(sourceAppResourcesDir.file("darwin-x64/libtdjni.macos_amd64.dylib")) {
        into("common/darwin-x64")
    }
    from(sourceAppResourcesDir.file("darwin-arm64/libJNativeHook.dylib")) {
        into("common/darwin-arm64")
    }
    from(sourceAppResourcesDir.file("darwin-x64/libJNativeHook.dylib")) {
        into("common/darwin-x64")
    }
    from(sourceAppResourcesDir.file("darwin-arm64/libsouz_macos_speech_bridge.dylib")) {
        into("common/darwin-arm64")
    }
    from(sourceAppResourcesDir.file("darwin-x64/libsouz_macos_speech_bridge.dylib")) {
        into("common/darwin-x64")
    }
    from(sourceNativeResourcesDir.file("darwin-arm64/libsouz_llama_bridge.dylib")) {
        into("common/darwin-arm64")
    }
    from(sourceNativeResourcesDir.file("darwin-x64/libsouz_llama_bridge.dylib")) {
        into("common/darwin-x64")
    }
}

dependencies {
    implementation(projects.ambientAgent)
    implementation(projects.sharedLogic)
    implementation(projects.sharedUI)
    implementation(projects.agent)
    implementation(projects.llms)
    implementation(projects.native)

    implementation(compose.runtime)
    implementation(compose.ui)
    implementation(compose.components.resources)
    implementation(compose.desktop.currentOs)
    implementation(libs.kodein.di.framework.compose)
    implementation(libs.kotlinx.coroutines)
    implementation(libs.kotlinx.coroutinesSwing)
    implementation(libs.sqlite.jdbc)

    implementation(kotlin("reflect"))

    implementation(libs.jackson)
    implementation(libs.logback)
    implementation(libs.slfj)
    implementation(libs.log4j.to.slf4j)

    implementation(libs.bundles.ktorClient)
    implementation(libs.ktor.serializationJackson)

    implementation(libs.jnativehook)
    implementation(libs.jna)
    implementation(libs.jna.platform)
    implementation(libs.angus.mail)
    implementation(libs.jsoup)

    implementation(libs.tika.core)
    implementation(libs.tika.parsersStandardPackage)
    implementation(libs.icu4j)
    implementation(libs.commons.csv)
    implementation(libs.bundles.letsPlot)
    implementation(libs.markdown)
    implementation(libs.jsoup)
    implementation(libs.java.diffUtils)

    implementation(libs.poi)
    implementation(libs.poi.ooxml)

    // The Windows release has self-contained zlib linkage and publishes no Intel macOS classifier.
    implementation(if (isWindowsHost) libs.tdlight.windows.java else libs.tdlight.java)
    val tdlightNativeVersion = if (isWindowsHost) libs.versions.tdlight.windows.natives else libs.versions.tdlight.natives
    runtimeOnly("it.tdlight:tdlight-natives:${tdlightNativeVersion.get()}:${tdlightNativeClassifier()}")

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.testJunit5)
    testImplementation(libs.junit.jupiterParams)
    testImplementation(libs.mockk)
    testImplementation(libs.ktor.clientMock)
    testImplementation(libs.kotlinx.coroutinesTest)
}

tasks.test {
    useJUnitPlatform()
    systemProperty("junit.jupiter.execution.timeout.default", "5 m")
    systemProperty("junit.jupiter.execution.timeout.mode", "enabled")
}

tasks.named<Jar>("jar") {
    // Native macOS libraries are shipped as app resources so release signing can timestamp them as files.
    exclude("**/*.dylib", "**/*.jnilib")
}

val isAppStoreRelease: Boolean = (project.findProperty("macOsAppStoreRelease") as String?)?.toBoolean() ?: false
val macBuildNumber: String = (project.findProperty("buildNumber") as String?) ?: "1"
val includeAllMacNativeResources: Boolean =
    (project.findProperty("mac.includeAllNativeResources") as String?)?.toBoolean() ?: false

compose.desktop {
    application {
        mainClass = "ru.souz.MainKt"
        javaHome = desktopRuntimeJavaLauncher.get().metadata.installationPath.asFile.absolutePath

        val isArm64 = System.getProperty("os.arch").lowercase().let { it.contains("aarch64") || it.contains("arm64") }
        val nativeResourceDir = if (isArm64) "darwin-arm64" else "darwin-x64"
        val nativeLibraryPath = if (includeAllMacNativeResources) {
            "\$APPDIR/resources/darwin-arm64:\$APPDIR/resources/darwin-x64"
        } else {
            "\$APPDIR/resources/$nativeResourceDir"
        }
        val sqliteLibraryPath = "\$APPDIR/resources"
        val sqliteLibraryName = "libsqlitejdbc.dylib"

        buildTypes.release.proguard {
            isEnabled.set(isMacHost)
            optimize.set(false)
            obfuscate.set(false)
            joinOutputJars.set(false)
            configurationFiles.from(project.file("proguard-rules.pro"))
        }

        nativeDistributions {
            if (isWindowsHost) targetFormats(TargetFormat.Msi) else targetFormats(TargetFormat.Dmg, TargetFormat.Pkg)
            packageName = distributionPackageName
            packageVersion = "1.0.8"
            if (isWindowsHost) {
                providers.gradleProperty("windows.packageVersion").orNull?.let { packageVersion = it }
            }
            // Compose copies app resources from <root>/common + OS/target subfolders.
            if (!isWindowsHost) {
                appResourcesRootDir.set(preparedAppResourcesDir)
            } else if (windowsPortableGit != null) {
                appResourcesRootDir.set(preparedWindowsResourcesDir)
                jvmArgs("-Dsouz.windowsPortableGitArchive=\$APPDIR/resources/git.zip")
            }

            // Include Tika dependencies plus management modules used by local-model host detection.
            modules("java.management", "java.naming", "java.net.http", "java.sql", "jdk.management")
            if (isWindowsHost) modules("jdk.httpserver")

            windows {
                iconFile.set(project.file("src/main/resources/icon-light.ico"))
                perUserInstall = true
                shortcut = true
                menu = true
                menuGroup = "Souz"
                upgradeUuid = "77B9C0A4-147A-4688-AE76-42B0B1E80A0F"
            }

            macOS {
                bundleID = distributionBundleId
                appCategory = "public.app-category.productivity"
                minimumSystemVersion = "12.0"
                appStore = isAppStoreRelease

                iconFile.set(File("src/main/resources/icon-light.icns"))

                signing {
                    sign.set(macSigningEnabled)
                    macSigningIdentity?.let { identity.set(it) } ?: identity.set("Souz AI")
                }

                notarization {
                    if (macNotarizationEnabled.get()) {
                        val appleId = requireNotNull(macNotarizationAppleId) {
                            "mac.notarization.appleId (or APPLE_ID env) is required when mac.notarization.enabled=true."
                        }
                        val appSpecificPassword = requireNotNull(macNotarizationPassword) {
                            "mac.notarization.password (or APPLE_APP_SPECIFIC_PASSWORD env) is required when mac.notarization.enabled=true."
                        }
                        appleID.set(appleId)
                        password.set(appSpecificPassword)
                        teamID.set(macNotarizationTeamId.get())
                    }
                }

                infoPlist {
                    packageBuildVersion = macBuildNumber
                    extraKeysRawXml = """
                        <key>ITSAppUsesNonExemptEncryption</key><false/>
                        <key>NSMicrophoneUsageDescription</key>
                        <string>Needed for voice capture.</string>
                        <key>NSSpeechRecognitionUsageDescription</key>
                        <string>Needed for local speech transcription.</string>
                        <key>NSSystemAdministrationUsageDescription</key>
                        <string>Needed to observe input for shortcuts.</string>
                        <key>NSCalendarsUsageDescription</key>
                        <string>Needed to read and manage calendar events.</string>
                        <key>NSCalendarsFullAccessUsageDescription</key>
                        <string>Needed to read and manage calendar events.</string>
                        <key>NSCalendarsWriteOnlyAccessUsageDescription</key>
                        <string>Needed to create calendar events requested by the user.</string>
                        <key>NSAppleEventsUsageDescription</key>
                        <string>Needed to automate Calendar and browser actions requested by the user.</string>
                    """.trimIndent()
                }

                if (isAppStoreRelease) {
                    entitlementsFile.set(project.file("src/main/resources/entitlements.plist"))
                    runtimeEntitlementsFile.set(project.file("src/main/resources/runtime-entitlements.plist"))
                    provisioningProfile.set(project.file("src/main/resources/embedded.provisionprofile"))
                    runtimeProvisioningProfile.set(project.file("src/main/resources/runtime.provisionprofile"))
                } else {
                    entitlementsFile.set(project.file("src/main/resources/entitlements-dev.plist"))
                    runtimeEntitlementsFile.set(project.file("src/main/resources/runtime-entitlements-dev.plist"))
                }
            }

            // Compose runs and packages for the host OS; these options point at macOS resources and APIs.
            if (isMacHost) {
                // macOS dark mode support, works only on the release build, not in debug
                // Include both architectures so universal bundles are not pinned to build-host arch.
                jvmArgs("-Djava.library.path=$nativeLibraryPath")
                // Force JNA to load the bundled dispatcher and never unpack jna*.tmp at runtime.
                jvmArgs("-Djna.boot.library.path=$nativeLibraryPath")
                jvmArgs("-Djna.nosys=true")
                // Force sqlite-jdbc to use bundled native binary and avoid sqlite-*.tmp extraction.
                jvmArgs("-Dorg.sqlite.lib.path=$sqliteLibraryPath")
                jvmArgs("-Dorg.sqlite.lib.name=$sqliteLibraryName")
                // Safety net: never let JNativeHook extract into Contents/app (which breaks code signature).
                jvmArgs("-Djnativehook.lib.path=/tmp")
                jvmArgs("-Dapple.awt.application.appearance=system")
                // Needed for reflective access to AWT peers to attach NSVisualEffectView on macOS.
                jvmArgs("--add-opens=java.desktop/java.awt=ALL-UNNAMED")
                jvmArgs("--add-opens=java.desktop/sun.lwawt=ALL-UNNAMED")
                jvmArgs("--add-opens=java.desktop/sun.lwawt.macosx=ALL-UNNAMED")
                jvmArgs("-Xdock:icon=src/main/resources/icon-light.icns")
                jvmArgs("-Xdock:name=$distributionDockName")
            }
        }
    }
}

val releaseAppBundleDir = layout.buildDirectory.dir("compose/binaries/main-release/app/$distributionPackageName.app")

tasks.withType<AbstractProguardTask>().matching { it.name == "proguardReleaseJars" }.configureEach {
    doLast {
        // Keep rules alone do not preserve multi-release entries or duplicate resources.
        // Only icon JARs may change; retain every other runtime JAR byte for byte.
        // Use Compose's exact pairs: different dependencies can have identical basenames.
        val jarConfiguration = layout.buildDirectory.file("compose/tmp/$name/jars-config.pro").get().asFile
        val preparedJars = jarConfiguration.readLines().zipWithNext()
            .filter { (input, output) -> input.startsWith("-injars ") && output.startsWith("-outjars ") }
            .associate { (input, output) ->
                file(input.removePrefix("-injars ").removeSurrounding("'")) to
                    file(output.removePrefix("-outjars ").removeSurrounding("'"))
            }
        check(preparedJars.keys == inputFiles.files + mainJar.get().asFile) {
            "Compose's ProGuard input/output mapping does not match the release classpath."
        }
        preparedJars.filterKeys { !it.name.startsWith("material-icons-") }
            .forEach { (original, prepared) ->
                original.copyTo(prepared, overwrite = true)
            }
    }
}

tasks.register<Test>("verifyMacReleaseShrinking") {
    group = "verification"
    description = "Verify the packaged macOS release classpath and construct its retained icons."
    dependsOn("testClasses", "createReleaseDistributable")
    onlyIf { isMacHost }
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform()
    jvmArgs("-Xverify:all")
    filter { includeTestsMatching("ru.souz.packaging.MacReleaseShrinkingTest") }
    systemProperty("souz.packagedApp", releaseAppBundleDir.get().asFile.absolutePath)
    doFirst {
        systemProperty(
            "souz.originalJars",
            (configurations.runtimeClasspath.get().files + tasks.named<Jar>("jar").get().archiveFile.get().asFile)
                .joinToString(File.pathSeparator) { it.absolutePath }
        )
    }
}

pluginManager.withPlugin("org.jetbrains.kotlinx.kover") {
    extensions.configure<KoverProjectExtension> {
        currentProject {
            instrumentation {
                // This test inspects a packaged application, not instrumented production classes.
                disabledForTestTasks.add("verifyMacReleaseShrinking")
            }
        }
    }
}

val syncReleaseAppRuntimeArtifacts by tasks.registering {
    group = "distribution"
    description = "Sync the native speech bridge into the release app bundle."
    mustRunAfter("createReleaseDistributable")

    onlyIf { isMacHost }

    doLast {
        val appBundle = releaseAppBundleDir.get().asFile
        val appDir = appBundle.resolve("Contents/app")
        check(appDir.exists()) { "Release app directory not found: $appDir" }

        // Compose packages the prepared release JARs; leave that classpath untouched here.
        copy {
            from(sourceAppResourcesDir.file("darwin-arm64/libsouz_macos_speech_bridge.dylib"))
            into(appDir.resolve("resources/darwin-arm64"))
        }
        copy {
            from(sourceAppResourcesDir.file("darwin-x64/libsouz_macos_speech_bridge.dylib"))
            into(appDir.resolve("resources/darwin-x64"))
        }
    }
}

val patchReleaseRuntimeInfoPlist by tasks.registering {
    group = "distribution"
    description = "Add privacy usage descriptions to the bundled Java runtime Info.plist for macOS TCC."
    dependsOn("createReleaseDistributable")
    dependsOn(syncReleaseAppRuntimeArtifacts)
    mustRunAfter(syncReleaseAppRuntimeArtifacts)

    onlyIf { isMacHost }

    doLast {
        val appBundle = releaseAppBundleDir.get().asFile
        val runtimeInfoPlist = appBundle.resolve("Contents/runtime/Contents/Info.plist")
        check(runtimeInfoPlist.exists()) { "Runtime Info.plist not found: $runtimeInfoPlist" }

        fun replacePlistString(key: String, value: String) {
            providers.exec {
                commandLine("plutil", "-replace", key, "-string", value, runtimeInfoPlist.absolutePath)
            }.result.get()
        }

        replacePlistString("NSMicrophoneUsageDescription", "Needed for voice capture.")
        replacePlistString("NSSpeechRecognitionUsageDescription", "Needed for local speech transcription.")
    }
}

val resignReleaseAppForNotarization by tasks.registering {
    group = "distribution"
    description = "Re-sign bundled native libraries in the release app before DMG packaging/notarization."
    dependsOn(patchReleaseRuntimeInfoPlist)

    onlyIf { isMacHost && macSigningEnabled.get() && macSigningIdentity != null }

    doLast {
        val identity = requireNotNull(macSigningIdentity) {
            "mac.signing.identity is required when mac.signing.enabled=true."
        }

        val appBundle = releaseAppBundleDir.get().asFile
        check(appBundle.exists()) { "Release app bundle not found: $appBundle" }

        val appEntitlementsFile = if (isAppStoreRelease) {
            project.file("src/main/resources/entitlements.plist")
        } else {
            project.file("src/main/resources/entitlements-dev.plist")
        }
        val runtimeEntitlementsFile = if (isAppStoreRelease) {
            project.file("src/main/resources/runtime-entitlements.plist")
        } else {
            project.file("src/main/resources/runtime-entitlements-dev.plist")
        }

        fun runCodesign(vararg args: String) {
            providers.exec {
                commandLine("codesign", *args)
            }.result.get().assertNormalExitValue()
        }

        val nativeResourceDir = appBundle.resolve("Contents/app/resources")
        check(nativeResourceDir.exists()) { "Native resource directory not found: $nativeResourceDir" }

        val nativeResourceLibs = fileTree(nativeResourceDir) {
            include("**/*.dylib", "**/*.jnilib")
        }.files.sortedBy { it.absolutePath }
        check(nativeResourceLibs.isNotEmpty()) {
            "No native resource libraries were found under $nativeResourceDir."
        }

        logger.lifecycle("Re-signing ${nativeResourceLibs.size} native resource libraries in ${nativeResourceDir.absolutePath}")
        nativeResourceLibs.forEach { nativeLib ->
            runCodesign(
                "--force",
                "--timestamp",
                "--options",
                "runtime",
                "--sign",
                identity,
                nativeLib.absolutePath
            )
        }

        val runtimeBundle = appBundle.resolve("Contents/runtime")
        if (runtimeBundle.exists()) {
            runCodesign(
                "--force",
                "--timestamp",
                "--options",
                "runtime",
                "--entitlements",
                runtimeEntitlementsFile.absolutePath,
                "--sign",
                identity,
                runtimeBundle.absolutePath
            )
        }

        val launcherBinary = appBundle.resolve("Contents/MacOS/${appBundle.nameWithoutExtension}")
        if (launcherBinary.exists()) {
            runCodesign(
                "--force",
                "--timestamp",
                "--options",
                "runtime",
                "--entitlements",
                appEntitlementsFile.absolutePath,
                "--sign",
                identity,
                launcherBinary.absolutePath
            )
        }

        runCodesign(
            "--force",
            "--timestamp",
            "--options",
            "runtime",
            "--entitlements",
            appEntitlementsFile.absolutePath,
            "--sign",
            identity,
            appBundle.absolutePath
        )

        runCodesign("--verify", "--deep", "--strict", appBundle.absolutePath)
    }
}

val adHocSignReleaseAppBundle by tasks.registering {
    group = "distribution"
    description = "Ad-hoc sign the local release app bundle after post-processing."
    dependsOn(patchReleaseRuntimeInfoPlist)
    mustRunAfter(patchReleaseRuntimeInfoPlist)

    onlyIf { isMacHost && !macSigningEnabled.get() }

    doLast {
        val appBundle = releaseAppBundleDir.get().asFile
        check(appBundle.exists()) { "Release app bundle not found: $appBundle" }

        providers.exec {
            commandLine("codesign", "--force", "--deep", "--sign", "-", appBundle.absolutePath)
        }.result.get().assertNormalExitValue()

        providers.exec {
            commandLine("codesign", "--verify", "--deep", "--strict", appBundle.absolutePath)
        }.result.get().assertNormalExitValue()
    }
}

tasks.matching { it.name == "createReleaseDistributable" }.configureEach {
    finalizedBy(syncReleaseAppRuntimeArtifacts)
    finalizedBy(patchReleaseRuntimeInfoPlist)
    finalizedBy(adHocSignReleaseAppBundle)
    finalizedBy(resignReleaseAppForNotarization)
}

tasks.matching { it.name == "packageReleaseDmg" || it.name == "notarizeReleaseDmg" }.configureEach {
    dependsOn(patchReleaseRuntimeInfoPlist)
    dependsOn(resignReleaseAppForNotarization)
}

tasks.matching { it.name == "prepareAppResources" || it.name == "createReleaseDistributable" || it.name == "notarizeReleaseDmg" }.configureEach {
    if (!isWindowsHost) dependsOn(prepareMacAppResources)
    prepareWindowsAppResources?.let { dependsOn(it) }
}
