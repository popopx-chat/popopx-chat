import java.util.concurrent.TimeUnit
import org.gradle.internal.extensions.stdlib.toDefaultLowerCase
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask

plugins {
  kotlin("multiplatform")
  id("org.jetbrains.compose")
  id("org.jetbrains.kotlin.plugin.compose")
  id("io.github.tomtzook.gradle-cmake") version "1.2.2"
}

group = "chat.popopx"
version = extra["desktop.version_name"] as String


kotlin {
  jvm()
  sourceSets {
    val jvmMain by getting {
      dependencies {
        implementation(project(":common"))
        implementation(compose.desktop.currentOs)
        // Native window bottom layer (NSVisualEffectView) from the macOS bridge.
        implementation("net.java.dev.jna:jna:5.14.0")
      }
    }
    val jvmTest by getting {
      dependencies {
        implementation(kotlin("test"))
      }
    }
  }
}

// https://github.com/JetBrains/compose-multiplatform/tree/master/tutorials/Native_distributions_and_local_execution
compose {
  desktop {
    application {
      // For debugging via VisualVM
      val debugJava = false
      if (debugJava) {
        jvmArgs += listOf(
          "-Dcom.sun.management.jmxremote.port=8080",
          "-Dcom.sun.management.jmxremote.ssl=false",
          "-Dcom.sun.management.jmxremote.authenticate=false"
        )
      }
      mainClass = "chat.popopx.desktop.MainKt"
      nativeDistributions {
        copyright = "(c) 2020-2026 POPOPX Chat"
        vendor = "POPOPX"
        description = "POPOPX - end-to-end encrypted messenger"

        // For debugging via VisualVM
        if (debugJava) {
          modules("jdk.zipfs", "jdk.unsupported", "jdk.management.agent")
        } else {
          // 'jdk.unsupported' is for vlcj
          modules("jdk.zipfs", "jdk.unsupported")
        }
        val os = System.getProperty("os.name", "generic").toDefaultLowerCase()
        // 'jdk.accessibility' provides Java Access Bridge on Windows - without it the app
        // fails to start with "Failed to launch JVM" when assistive technologies are enabled
        // in the system (see #4146). Packages are always built on the target OS, so only
        // the Windows build needs to bundle it.
        if (os.contains("win")) {
          modules("jdk.accessibility")
        }
        //includeAllModules = true
        outputBaseDir.set(project.file("../release"))
        appResourcesRootDir.set(project.file("../build/links"))
        // Compose validates the format list against the host OS and rejects AppImage everywhere
        // but Linux ("Unexpected target format for MacOS"), so the Linux-only target joins the
        // list there. Compose maps it to jpackage "app-image" (a portable directory); the real
        // single-file .AppImage is produced by scripts/desktop/make-appimage-linux.sh.
        val distributionFormats = mutableListOf(
          TargetFormat.Deb, TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Exe
        )
        if (os.contains("linux")) distributionFormats += TargetFormat.AppImage
        targetFormats(*distributionFormats.toTypedArray())
        linux {
          iconFile.set(project.file("src/jvmMain/resources/distribute/popopx.png"))
          // Freedesktop main category (jpackage writes it into the .desktop entry and deb metadata);
          // Chat is the additional category, and menuGroup feeds --linux-menu-group.
          appCategory = "Network"
          menuGroup = "Network;Chat;"
          debMaintainer = "chat@popopx.chat"
        }
        windows {
          packageName = "POPOPX"
          iconFile.set(project.file("src/jvmMain/resources/distribute/popopx.ico"))
          console = false
          perUserInstall = false
          dirChooser = true
          shortcut = true
          menuGroup = "POPOPX"
          upgradeUuid = "CC9EFBC8-AFFF-40D8-BB69-FCD7CE99EFB9"
        }
        macOS {
          packageName = "POPOPX"
          iconFile.set(project.file("src/jvmMain/resources/distribute/popopx.icns"))
          appCategory = "public.app-category.social-networking"
          bundleID = "com.popopxchat.popopx"
          infoPlist {
            extraKeysRawXml = """
              <key>NSMicrophoneUsageDescription</key>
              <string>POPOPX needs microphone access to record voice messages</string>
              <key>NSBluetoothAlwaysUsageDescription</key>
              <string>POPOPX uses Bluetooth to join the offline Cabin mesh and to find nearby devices</string>
              <key>NSBluetoothPeripheralUsageDescription</key>
              <string>POPOPX advertises the encrypted Cabin mesh service to nearby POPOPX devices</string>
              <key>NSCalendarsFullAccessUsageDescription</key>
              <string>POPOPX reads and writes your calendar on this Mac to plan your day and add agreed meeting times</string>
              <key>NSCalendarsUsageDescription</key>
              <string>POPOPX reads and writes your calendar on this Mac to plan your day and add agreed meeting times</string>
              <key>NSCameraUsageDescription</key>
              <string>POPOPX uses the camera to take photos you attach to chats</string>
              <key>CFBundleURLTypes</key>
              <array>
                <dict>
                  <key>CFBundleURLName</key>
                  <string>$bundleID</string>
                  <key>CFBundleURLSchemes</key>
                  <array>
                    <string>popopxchat</string>
                    <string>simplexchat</string>
                    <string>popopx</string>
                  </array>
                </dict>
              </array>
            """
          }
          val identity = rootProject.extra["desktop.mac.signing.identity"] as String?
          val keychain = rootProject.extra["desktop.mac.signing.keychain"] as String?
          val appleId = rootProject.extra["desktop.mac.notarization.apple_id"] as String?
          val password = rootProject.extra["desktop.mac.notarization.password"] as String?
          val teamId = rootProject.extra["desktop.mac.notarization.team_id"] as String?
          if (identity != null && keychain != null && appleId != null && password != null) {
            signing {
              sign.set(true)
              this.identity.set(identity)
              this.keychain.set(keychain)
            }
            notarization {
              this.appleID.set(appleId)
              this.password.set(password)
              this.teamID.set(teamId)
            }
          }
        }
        if (os.contains("mac") || os.contains("win")) {
          packageName = "POPOPX"
        } else {
          packageName = "popopx"
        }
        // Packaging requires to have version like MAJOR.MINOR.PATCH
        var adjustedVersion = rootProject.extra["desktop.version_name"] as String
        adjustedVersion = adjustedVersion.replace(Regex("[^0-9.]"), "")
        val split = adjustedVersion.split(".")
        adjustedVersion = split[0] + "." + (split.getOrNull(1) ?: "0") + "." + (split.getOrNull(2) ?: "0")
        version = adjustedVersion
      }
    }
  }
}

val cppPath = "../common/src/commonMain/cpp"
cmake {
  // Run this command to make build for all targets:
  // ./gradlew common:cmakeBuild -PcrossCompile
  if (project.hasProperty("crossCompile")) {
    machines.customMachines.register("linux-amd64") {
      toolchainFile.set(project.file("$cppPath/toolchains/x86_64-linux-gnu-gcc.cmake"))
    }
    /*machines.customMachines.register("linux-aarch64") {
      toolchainFile.set(project.file("$cppPath/toolchains/aarch64-linux-gnu-gcc.cmake"))
    }*/
    /*machines.customMachines.register("win-amd64") {
      toolchainFile.set(project.file("$cppPath/toolchains/x86_64-windows-mingw32-gcc.cmake"))
    }*/
    if (machines.host.name == "mac-amd64") {
      machines.customMachines.register("mac-amd64") {
        toolchainFile.set(project.file("$cppPath/toolchains/x86_64-mac-apple-darwin-gcc.cmake"))
      }
    }
    if (machines.host.name == "mac-aarch64") {
      machines.customMachines.register("mac-aarch64") {
        toolchainFile.set(project.file("$cppPath/toolchains/aarch64-mac-apple-darwin-gcc.cmake"))
      }
    }
  }
  val compileMachineTargets = arrayListOf<com.github.tomtzook.gcmake.targets.TargetMachine>(machines.host)
  compileMachineTargets.addAll(machines.customMachines)
  targets {
    val main by creating {
      cmakeLists.set(file("$cppPath/desktop/CMakeLists.txt"))
      targetMachines.addAll(compileMachineTargets.toSet())
      //if (machines.host.name.contains("win")) {
      //  cmakeArgs.add("-G MinGW Makefiles")
      //}
    }
  }
}

tasks.named("clean") {
  dependsOn("cmakeClean")
}
tasks.named("compileKotlinJvm") {
  dependsOn("cmakeBuildAndCopy")
}

// --- Swift CoreBluetooth helper --------------------------------------------------------------
// Built next to the JVM classes and injected into POPOPX.app/Contents/Helpers before the DMG is
// produced. The bundle is re-signed afterwards (Developer ID when configured, ad-hoc otherwise).
val bleHelperFile = layout.buildDirectory.file("ble/BleHelper")
val buildBleHelper = tasks.register<Exec>("buildBleHelper") {
  onlyIf { System.getProperty("os.name").lowercase().contains("mac") }
  val source = project.file("src/macos/BleHelper/main.swift")
  val output = bleHelperFile.get().asFile
  inputs.file(source)
  outputs.file(output)
  doFirst { output.parentFile.mkdirs() }
  commandLine("xcrun", "swiftc", "-O", source.absolutePath, "-o", output.absolutePath)
}

// --- Swift EventKit helper -------------------------------------------------------------------
// Same lifecycle as the BLE helper: built locally, injected into Contents/Helpers, re-signed with
// the bundle. EventKit is not callable from the JVM, so the copilot and the schedule bridge read
// calendars through this process.
val calendarHelperFile = layout.buildDirectory.file("calendar/CalendarHelper")
val buildCalendarHelper = tasks.register<Exec>("buildCalendarHelper") {
  onlyIf { System.getProperty("os.name").lowercase().contains("mac") }
  val source = project.file("src/macos/CalendarHelper/main.swift")
  val output = calendarHelperFile.get().asFile
  inputs.file(source)
  outputs.file(output)
  doFirst { output.parentFile.mkdirs() }
  commandLine("xcrun", "swiftc", "-O", source.absolutePath, "-o", output.absolutePath)
}

// --- Swift Media helper ----------------------------------------------------------------------
// Camera stills (AVFoundation) and QR decoding (Vision) for the desktop composer and scanner.
// Same lifecycle as the other helpers: built locally, injected into Contents/Helpers, re-signed.
val mediaHelperFile = layout.buildDirectory.file("media/MediaHelper")
val buildMediaHelper = tasks.register<Exec>("buildMediaHelper") {
  onlyIf { System.getProperty("os.name").lowercase().contains("mac") }
  val source = project.file("src/macos/MediaHelper/main.swift")
  val output = mediaHelperFile.get().asFile
  inputs.file(source)
  outputs.file(output)
  doFirst { output.parentFile.mkdirs() }
  commandLine("xcrun", "swiftc", "-O", source.absolutePath, "-o", output.absolutePath)
}

// --- Icon hard assertions --------------------------------------------------------------------
// jpackage produces a runnable bundle even when the installer icon is missing or truncated; the
// only symptom is a generic icon in the Dock/Start menu. These checks fail the package* tasks.
fun File.hasIconHeader(expected: String): Boolean {
  if (!isFile || length() < expected.length) return false
  val head = inputStream().use { stream -> ByteArray(expected.length).also { stream.read(it) } }
  return String(head, Charsets.ISO_8859_1) == expected
}

val distributeIconsDir = project.file("src/jvmMain/resources/distribute")

val verifyDistributeIcons = tasks.register("verifyDistributeIcons") {
  val specs = mapOf(
    "popopx.icns" to ("icns" to 150_000L),                       // multi-resolution, 16..512@2x (~199 KB)
    "popopx.ico" to ("\u0000\u0000\u0001\u0000" to 10_000L),     // 7 frames, 16..256 px
    "popopx.png" to ("\u0089PNG" to 10_000L),                    // 512/1024 px brand mark
  )
  inputs.files(specs.keys.map { File(distributeIconsDir, it) }).withPropertyName("distributeIcons")
  doLast {
    specs.forEach { (name, spec) ->
      val file = File(distributeIconsDir, name)
      val (magic, minBytes) = spec
      if (!file.isFile) throw GradleException("distribute icon missing: ${file.absolutePath}")
      if (file.length() < minBytes) {
        throw GradleException("distribute icon truncated: $name is ${file.length()} B, expected >= $minBytes")
      }
      if (!file.hasIconHeader(magic)) throw GradleException("distribute icon header mismatch: $name (expected '$magic')")
    }
    if (System.getProperty("os.name").lowercase().contains("mac")) {
      // iconutil is the same decoder the Dock uses; it rejects frame tables a header check passes.
      val icns = File(distributeIconsDir, "popopx.icns")
      val iconset = layout.buildDirectory.dir("icon-assert/POPOPX.iconset").get().asFile
      iconset.deleteRecursively()
      iconset.parentFile.mkdirs()
      val process = ProcessBuilder("iconutil", "-c", "iconset", icns.absolutePath, "-o", iconset.absolutePath)
        .redirectErrorStream(true).start()
      val log = process.inputStream.bufferedReader().readText()
      if (!process.waitFor(60, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        throw GradleException("iconutil timed out decoding popopx.icns")
      }
      if (process.exitValue() != 0) throw GradleException("iconutil could not decode popopx.icns: $log")
      val frames = iconset.listFiles()?.count { it.name.endsWith(".png") } ?: 0
      if (frames < 10) throw GradleException("popopx.icns decoded to $frames frames, expected at least 10 (16..512@2x)")
      // Second instrument: sips must identify the file as an ICNS image and read its geometry.
      val sips = ProcessBuilder("sips", "-g", "all", icns.absolutePath).redirectErrorStream(true).start()
      val sipsOut = sips.inputStream.bufferedReader().readText()
      if (!sips.waitFor(30, TimeUnit.SECONDS)) {
        sips.destroyForcibly()
        throw GradleException("sips timed out reading popopx.icns")
      }
      if (sips.exitValue() != 0 || !sipsOut.contains("com.apple.icns")) {
        throw GradleException("sips cannot identify popopx.icns as com.apple.icns: $sipsOut")
      }
    }
  }
}

tasks.withType<AbstractJPackageTask>().configureEach {
  dependsOn(verifyDistributeIcons)
  if (targetFormat == TargetFormat.Msi) {
    doLast {
      exec {
        commandLine(
          "powershell", "-NoProfile", "-ExecutionPolicy", "Bypass",
          "-File", project.file("../../../scripts/desktop/disable-msi-install-dir-wipe-windows.ps1"),
          destinationDir.asFileTree.matching { include("*.msi") }.singleFile
        )
      }
    }
  }
  if (targetFormat == TargetFormat.Dmg) {
    dependsOn(buildBleHelper, buildCalendarHelper, buildMediaHelper)
    doFirst {
      // outputBaseDir is ../release, so jpackage writes the bundle under release/main/app — the
      // build/compose location only exists for projects that keep the default output base.
      val appRoots = listOf(
        project.file("../release/main/app"),
        project.layout.buildDirectory.dir("compose/binaries/main/app").get().asFile,
      )
      val app = appRoots.firstNotNullOfOrNull { root ->
        root.listFiles()?.firstOrNull { it.isDirectory && it.name.endsWith(".app") }
      } ?: throw GradleException("DMG packaging: app bundle not found under ${appRoots.map { it.absolutePath }}")
      // The packaged bundle must carry the real .icns: CFBundleIconFile in Info.plist has to name
      // a decodable file in Contents/Resources, or the Dock silently falls back to a generic icon.
      val bundleIcon = File(app, "Contents/Resources/POPOPX.icns")
      if (!bundleIcon.hasIconHeader("icns") || bundleIcon.length() < 150_000L) {
        throw GradleException(
          "DMG packaging: POPOPX.app icon missing or invalid (${bundleIcon.length()} B at ${bundleIcon.absolutePath})"
        )
      }
      val bundleSips = ProcessBuilder("sips", "-g", "all", bundleIcon.absolutePath).redirectErrorStream(true).start()
      val bundleSipsOut = bundleSips.inputStream.bufferedReader().readText()
      if (!bundleSips.waitFor(30, TimeUnit.SECONDS) || bundleSips.exitValue() != 0 ||
        !bundleSipsOut.contains("com.apple.icns") || !bundleSipsOut.contains("pixelWidth")) {
        bundleSips.destroyForcibly()
        throw GradleException("DMG packaging: sips cannot identify the bundled POPOPX.icns: $bundleSipsOut")
      }
      val plist = File(app, "Contents/Info.plist")
      val plistProcess = ProcessBuilder("/usr/libexec/PlistBuddy", "-c", "Print :CFBundleIconFile", plist.absolutePath)
        .redirectErrorStream(true).start()
      val declaredIcon = plistProcess.inputStream.bufferedReader().readText().trim()
      if (!plistProcess.waitFor(60, TimeUnit.SECONDS) || plistProcess.exitValue() != 0) {
        throw GradleException("DMG packaging: Info.plist has no CFBundleIconFile (${plist.absolutePath})")
      }
      if (declaredIcon != "POPOPX.icns") {
        throw GradleException("DMG packaging: CFBundleIconFile is '$declaredIcon', expected 'POPOPX.icns'")
      }
      val helpers = listOf(
        "BleHelper" to bleHelperFile.get().asFile,
        "CalendarHelper" to calendarHelperFile.get().asFile,
        "MediaHelper" to mediaHelperFile.get().asFile,
      )
      val helpersDir = File(app, "Contents/Helpers")
      helpersDir.mkdirs()
      val identity = rootProject.extra["desktop.mac.signing.identity"] as String?
      val signArgs = if (identity != null) {
        listOf("--force", "--options", "runtime", "--timestamp", "--sign", identity)
      } else {
        listOf("--force", "--sign", "-")
      }
      for ((name, source) in helpers) {
        if (!source.exists()) throw GradleException("DMG packaging: $name was not built at ${source.absolutePath}")
        val target = File(helpersDir, name)
        source.copyTo(target, overwrite = true)
        target.setExecutable(true, false)
        project.exec { commandLine(listOf("codesign") + signArgs + target.absolutePath) }
      }
      // The built-in MNN runtime rides along as one self-contained dylib; PopopxMnnJni loads it
      // from compose.application.resources.dir. Injected before the bundle is signed below.
      val mnnSource = project.file("$cppPath/desktop/libs/mac-aarch64/libpopopx-mnn.dylib")
      if (!mnnSource.isFile || mnnSource.length() < 1_000_000L) {
        throw GradleException(
          "DMG packaging: libpopopx-mnn.dylib missing or truncated at ${mnnSource.absolutePath} " +
            "(run scripts/desktop/build-mnn-mac.sh)"
        )
      }
      val appResources = File(app, "Contents/app/resources")
      appResources.mkdirs()
      mnnSource.copyTo(File(appResources, mnnSource.name), overwrite = true)
      if (File(appResources, mnnSource.name).length() != mnnSource.length()) {
        throw GradleException("DMG packaging: libpopopx-mnn.dylib did not land in Contents/app/resources")
      }
      project.exec { commandLine(listOf("codesign") + signArgs + app.absolutePath) }
    }
    doLast {
      val dmg = destinationDir.asFileTree.matching { include("*.dmg") }.files.firstOrNull()
      if (dmg == null || dmg.length() < 10_000_000L) {
        throw GradleException("DMG packaging: no usable .dmg produced under $destinationDir")
      }
    }
  }
  // The portable app-image (createDistributable — the shape with-prod-overrides.sh rebuilds)
  // must carry the MNN runtime too; only the DMG branch above used to inject it, so an injected
  // rebuild shipped a bundle whose JNI load failed at runtime.
  if (targetFormat == TargetFormat.AppImage && System.getProperty("os.name").startsWith("Mac")) {
    doLast {
      val appRoots = listOf(
        project.file("../release/main/app"),
        project.layout.buildDirectory.dir("compose/binaries/main/app").get().asFile,
      )
      val app = appRoots.firstNotNullOfOrNull { root ->
        root.listFiles()?.firstOrNull { it.isDirectory && it.name.endsWith(".app") }
      } ?: throw GradleException("app-image packaging: app bundle not found under ${appRoots.map { it.absolutePath }}")
      val mnnSource = project.file("$cppPath/desktop/libs/mac-aarch64/libpopopx-mnn.dylib")
      if (!mnnSource.isFile || mnnSource.length() < 1_000_000L) {
        throw GradleException(
          "app-image packaging: libpopopx-mnn.dylib missing or truncated at ${mnnSource.absolutePath} " +
            "(run scripts/desktop/build-mnn-mac.sh)"
        )
      }
      val appResources = File(app, "Contents/app/resources")
      appResources.mkdirs()
      mnnSource.copyTo(File(appResources, mnnSource.name), overwrite = true)
      if (File(appResources, mnnSource.name).length() != mnnSource.length()) {
        throw GradleException("app-image packaging: libpopopx-mnn.dylib did not land in Contents/app/resources")
      }
      val identity = rootProject.extra["desktop.mac.signing.identity"] as String?
      val signArgs = if (identity != null) {
        listOf("--force", "--options", "runtime", "--timestamp", "--sign", identity)
      } else {
        listOf("--force", "--sign", "-")
      }
      project.exec { commandLine(listOf("codesign") + signArgs + app.absolutePath) }
    }
  }
}
afterEvaluate {
  tasks.create("cmakeBuildAndCopy") {
    dependsOn("cmakeBuild")
    doLast {
      copy {
        from("${project(":desktop").buildDir}/cmake/main/linux-amd64")
        into("$cppPath/desktop/libs/linux-x86_64")
        include("*.so*")
        eachFile {
          path = name
        }
        includeEmptyDirs = false
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
      }
      copy {
        from("${project(":desktop").buildDir}/cmake/main/linux-aarch64")
        into("$cppPath/desktop/libs/linux-aarch64")
        include("*.so*")
        eachFile {
          path = name
        }
        includeEmptyDirs = false
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
      }
      copy {
        from("${project(":desktop").buildDir}/cmake/main/windows-amd64")
        into("$cppPath/desktop/libs/windows-x86_64")
        include("*.dll")
        eachFile {
          path = name
        }
        includeEmptyDirs = false
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
      }
	  copy {
        from("${project(":desktop").buildDir}/cmake/main/windows-amd64")
        into("../build/links/windows-x64")
        include("*.dll")
        eachFile {
          path = name
        }
        includeEmptyDirs = false
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
      }
      copy {
        from("${project(":desktop").buildDir}/cmake/main/mac-x86_64")
        into("$cppPath/desktop/libs/mac-x86_64")
        include("*.dylib")
        eachFile {
          path = name
        }
        includeEmptyDirs = false
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
      }
      copy {
        from("${project(":desktop").buildDir}/cmake/main/mac-aarch64")
        into("$cppPath/desktop/libs/mac-aarch64")
        include("*.dylib")
        eachFile {
          path = name
        }
        includeEmptyDirs = false
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
      }
    }
  }
}
