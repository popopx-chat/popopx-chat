plugins {
  kotlin("multiplatform")
  id("org.jetbrains.compose")
  id("com.android.library")
  id("org.jetbrains.kotlin.plugin.serialization")
  id("org.jetbrains.kotlin.plugin.compose")
  id("dev.icerock.mobile.multiplatform-resources")
  id("com.github.gmazzo.buildconfig") version "5.3.5"
}

group = "chat.popopx"
version = extra["android.version_name"] as String

val popopxAssetsDir = rootProject.findProperty("popopx.assets.dir") as String?
val popopxAssetsLocal = file("src/commonMain/resources/assets/popopx")
val hasPopopxAssets = popopxAssetsDir != null

if (popopxAssetsDir != null) {
  val resolvedAssetsDir = rootProject.rootDir.resolve(popopxAssetsDir)
  val srcImagesDir = resolvedAssetsDir.resolve("multiplatform/resources/MR/images")
  val verifyPopopxAssets = tasks.register("verifyPopopxAssets") {
    doLast {
      if (!srcImagesDir.isDirectory) {
        throw GradleException("Source assets not found: $srcImagesDir (run resize.sh first)")
      }
    }
  }
  tasks.register<Sync>("copyPopopxAssets") {
    dependsOn(verifyPopopxAssets)
    from(srcImagesDir)
    into(popopxAssetsLocal.resolve("MR/images"))
  }
} else {
  tasks.register<Delete>("cleanPopopxAssets") {
    delete(popopxAssetsLocal)
  }
}

kotlin {
  androidTarget()
  jvm("desktop")
  applyDefaultHierarchyTemplate()
  sourceSets {
    all {
      languageSettings {
        optIn("kotlinx.coroutines.DelicateCoroutinesApi")
        optIn("androidx.compose.foundation.ExperimentalFoundationApi")
        optIn("androidx.compose.ui.text.ExperimentalTextApi")
        optIn("androidx.compose.material.ExperimentalMaterialApi")
        optIn("com.arkivanov.decompose.ExperimentalDecomposeApi")
        optIn("kotlinx.serialization.InternalSerializationApi")
        optIn("kotlinx.serialization.ExperimentalSerializationApi")
        optIn("androidx.compose.ui.ExperimentalComposeUiApi")
        optIn("com.google.accompanist.permissions.ExperimentalPermissionsApi")
      }
    }

    val commonMain by getting {
      dependencies {
        api(compose.runtime)
        api(compose.foundation)
        api(compose.material)
        api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
        api("org.jetbrains.kotlinx:kotlinx-datetime:0.5.0")
        api("com.russhwolf:multiplatform-settings:1.1.1")
        api("com.charleskorn.kaml:kaml:0.59.0")
        api("org.jetbrains.compose.ui:ui-text:${rootProject.extra["compose.version"] as String}")
        implementation("org.jetbrains.compose.material:material-icons-core:1.7.3")
        implementation("org.jetbrains.compose.material:material-icons-extended:1.7.3")
        //Barcode
        api("org.boofcv:boofcv-core:1.1.3")
        implementation("com.godaddy.android.colorpicker:compose-color-picker-jvm:0.7.0")
        // Link Previews
        implementation("org.jsoup:jsoup:1.17.2")
        // Cryptography used by the service-account channel envelope, the H5 launcher
        // and the badge/credits ledger. The lightweight API is used directly (no JCA
        // provider lookup) because ChaCha20-Poly1305 and Ed25519 need API 30/31+ when
        // taken from the platform, and this module still ships for API 26.
        api("org.bouncycastle:bcprov-jdk18on:1.79")
        // Resources
        api("dev.icerock.moko:resources:0.27.1")
        api("dev.icerock.moko:resources-compose:0.27.1")

        // Markdown
        implementation("com.mikepenz:multiplatform-markdown-renderer:0.34.0")
        implementation("com.mikepenz:multiplatform-markdown-renderer-m2:0.34.0")
      }
    }
    val commonTest by getting {
      dependencies {
        implementation(kotlin("test"))
        implementation(kotlin("test-junit"))
        implementation(kotlin("test-common"))
        implementation(kotlin("test-annotations-common"))
      }
    }
    val androidMain by getting {
      dependencies {
        implementation("androidx.activity:activity-compose:1.9.1")
        val workVersion = "2.9.1"
        implementation("androidx.work:work-runtime-ktx:$workVersion")

        // Video support
        implementation("com.google.android.exoplayer:exoplayer:2.19.1")

        // Biometric authentication
        implementation("androidx.biometric:biometric:1.2.0-alpha05")

        //Barcode
        implementation("org.boofcv:boofcv-android:1.1.3")

        //Camera Permission
        implementation("com.google.accompanist:accompanist-permissions:0.34.0")

        implementation("androidx.webkit:webkit:1.11.0")

        // GIFs support
        implementation("io.coil-kt:coil-compose:2.6.0")
        implementation("io.coil-kt:coil-gif:2.6.0")

        // Emojis
        implementation("androidx.emoji2:emoji2-emojipicker:1.4.0")

        implementation("com.jakewharton:process-phoenix:3.0.0")

        // https://issuetracker.google.com/issues/351313880
        val cameraXVersion = "1.5.1"
        implementation("androidx.camera:camera-core:${cameraXVersion}")
        implementation("androidx.camera:camera-camera2:${cameraXVersion}")
        implementation("androidx.camera:camera-lifecycle:${cameraXVersion}")
        implementation("androidx.camera:camera-view:${cameraXVersion}")

        // Calls lifecycle listener
        implementation("androidx.lifecycle:lifecycle-process:2.8.4")
      }
    }
    val desktopMain by getting {
      dependencies {
        implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.8.0")
        implementation("com.github.Dansoftowner:jSystemThemeDetector:3.8") {
          exclude("net.java.dev.jna")
        }
        // For jSystemThemeDetector only
        implementation("net.java.dev.jna:jna-platform:5.14.0")
        implementation("com.github.oshi:oshi-core:6.4.13")
        implementation("com.sshtools:two-slices:0.9.1")
        implementation("org.slf4j:slf4j-simple:2.0.12")
        implementation("uk.co.caprica:vlcj:4.8.3")
        implementation("net.java.dev.jna:jna:5.14.0")
        implementation(project(":external:nanohttpd"))
        implementation("com.squareup.okhttp3:okhttp:4.12.0")
      }
    }
    val desktopTest by getting {
      dependencies {
        implementation(compose.desktop.currentOs)
      }
    }
  }
}

android {
  namespace = "chat.popopx.common"
  compileSdk = 36
  sourceSets["main"].manifest.srcFile("src/androidMain/AndroidManifest.xml")
  defaultConfig {
    minSdk = 26
  }
  testOptions.targetSdk = 36
  lint.targetSdk = 36
}

multiplatformResources {
  resourcesPackage.set("chat.popopx.res")
  resourcesSourceSets {
    getByName("commonMain").srcDirs(if (hasPopopxAssets) popopxAssetsLocal.resolve("MR") else file("src/commonMain/resources/assets/default/MR"))
  }
}

buildConfig {
  // The signed cluster-configuration bootstrap is injected at build time, the way iOS injects
  // `$(POPOPX_ADMITTED_HOSTNAME_SUFFIXES)` through the git-ignored `Local.xcconfig`: a `-P` on a local
  // production build names the operator's real addresses, a clone or CI gets the shipped placeholders.
  // Passed as gradle properties rather than `local.properties` on purpose - a value persisted there
  // would also reach `:common:desktopTest`, whose fixtures describe the sanitized defaults.
  val popopxConfigChannelUri = (rootProject.findProperty("popopx.config.channel.uri") as String?).orEmpty()
  val popopxConfigBotUri = (rootProject.findProperty("popopx.config.bot.uri") as String?).orEmpty()
  val popopxAdmittedHostnameSuffixes = (rootProject.findProperty("popopx.admitted.hostname.suffixes") as String?).orEmpty()
  // The support contact Settings and Discover connect to. iOS reads the same value from the git-ignored
  // apps/ios/Local.xcconfig as `$(POPOPX_TEAM_URL)`; a clone or CI gets the shipped placeholder.
  val popopxTeamUri = (rootProject.findProperty("popopx.team.uri") as String?).orEmpty()
  forClass("BuildConfigCommon") {
    buildConfigField("String", "ANDROID_VERSION_NAME", "\"${extra["android.version_name"]}\"")
    buildConfigField("int", "ANDROID_VERSION_CODE", "${extra["android.version_code"]}")
    buildConfigField("String", "DESKTOP_VERSION_NAME", "\"${extra["desktop.version_name"]}\"")
    buildConfigField("int", "DESKTOP_VERSION_CODE", "${extra["desktop.version_code"]}")
    buildConfigField("String", "DATABASE_BACKEND", "\"${extra["database.backend"]}\"")
    buildConfigField("Boolean", "POPOPX_ASSETS", "$hasPopopxAssets")
    buildConfigField("String", "POPOPX_CONFIG_CHANNEL_URI", "\"$popopxConfigChannelUri\"")
    buildConfigField("String", "POPOPX_CONFIG_BOT_URI", "\"$popopxConfigBotUri\"")
    buildConfigField("String", "POPOPX_ADMITTED_HOSTNAME_SUFFIXES", "\"$popopxAdmittedHostnameSuffixes\"")
    buildConfigField("String", "POPOPX_TEAM_URI", "\"$popopxTeamUri\"")
  }
}

afterEvaluate {
  tasks.named("generateMRcommonMain") {
    dependsOn("adjustFormatting")
    if (hasPopopxAssets) {
      dependsOn("copyPopopxAssets")
    } else {
      dependsOn("cleanPopopxAssets")
    }
  }
  tasks.create("adjustFormatting") {
    doLast {
      val debug = false
      val stringRegex = Regex(".*<string .*</string>.*")
      val startStringRegex = Regex("<string [^>]*>")
      val endStringRegex = Regex("</string>[ ]*")
      val endTagRegex = Regex("</")
      val anyHtmlRegex = Regex("[^>]*>.*(<|>).*</string>|[^>]*>.*(&lt;|&gt;).*</string>")
      val fontLtGtRegex = Regex("[^>]*>.*&lt;font[^>]*&gt;.*&lt;/font&gt;.*</string>")
      val unbracketedColorRegex = Regex("color=#[abcdefABCDEF0-9]{3,6}")
      val correctHtmlRegex = Regex("[^>]*>.*<b>.*</b>.*</string>|[^>]*>.*<i>.*</i>.*</string>|[^>]*>.*<u>.*</u>.*</string>|[^>]*>.*<font[^>]*>.*</font>.*</string>")
      val possibleFormat = listOf("s", "d", "1\$s", "2\$s", "3\$s", "4\$s", "1\$d", "2\$d", "3\$d", "4\$d", "1\$02d", "2\$02d", "3\$02d", "2s", "f")

      fun String.id(): String = replace("<string name=\"", "").trim().substringBefore("\"")

      fun String.formatting(filepath: String): List<String> {
        if (!contains("%")) return emptyList()
        val value = substringAfter("\">").substringBeforeLast("</string>")

        val formats = ArrayList<String>()
        var substring = value.substringAfter("%")
        while (true) {
          var foundFormat = false
          for (format in possibleFormat) {
            if (substring.startsWith(format)) {
              formats.add(format)
              foundFormat = true
              break
            }
          }
          if (!foundFormat) {
            throw Exception("Unknown formatting in string. Add it to 'possibleFormat' in common/build.gradle.kts if needed: $this \nin $filepath")
          }
          val was = substring
          substring = substring.substringAfter("%")
          if (was.length == substring.length) break
        }
        return if (formats.any { it.startsWith("1$") || it.startsWith("2$") || it.startsWith("3$") || it.startsWith("4$") }) {
          formats.sortedBy { it.substringBefore('$').toIntOrNull() ?: throw Exception("Formatting don't have positional arguments: $this \nin $filepath") }
        } else {
          formats
        }
      }

      fun String.removeCDATA(): String =
        if (contains("<![CDATA")) {
          replace("<![CDATA[", "").replace("]]></string>", "</string>")
        } else {
          this
        }

      fun String.addCDATA(filepath: String): String {
        //return this
        if (anyHtmlRegex.matches(this)) {
          val prepared = if (fontLtGtRegex.matches(this) || unbracketedColorRegex.containsMatchIn(this)) {
            replace("&lt;", "<").replace("&gt;", ">").replace(unbracketedColorRegex) { it.value.replace("color=#", "color=\"#") + "\"" }
          } else this
          val countOfStartTag = prepared.count { it == '<' }
          val countOfEndTag = prepared.count { it == '>' }
          if (countOfStartTag != countOfEndTag || countOfStartTag != endTagRegex.findAll(prepared).count() * 2 || !correctHtmlRegex.matches(prepared)) {
            if (debug) {
              println("Wrong string:")
              println(this)
              println("in $filepath")
              println("   ")
            } else {
              throw Exception("Wrong string: $this \nin $filepath")
            }
          }
          val res = prepared.replace(startStringRegex) { it.value + "<![CDATA[" }.replace(endStringRegex) { "]]>" + it.value }
          if (debug) {
            println("Changed string:")
            println(this)
            println(res)
            println("   ")
          }
          return res
        }
        if (debug) {
          println("Correct string:")
          println(this)
          println("   ")
        }
        return this
      }
      val fileRegex = Regex("moko-resources/../strings.xml$|moko-resources/..-.../strings.xml$|moko-resources/..-../strings.xml$|moko-resources/base/strings.xml$")
      val tree = fileTree("src/commonMain/moko-resources").filter { fileRegex.containsMatchIn(it.absolutePath.replace("\\", "/")) }.asFileTree
      val baseStringsFile = tree.firstOrNull { it.absolutePath.replace("\\", "/").endsWith("base/strings.xml") } ?: throw Exception("No base/strings.xml found")
      val lvStringsFile = tree.firstOrNull { it.absolutePath.replace("\\", "/").endsWith("lv/strings.xml") } ?: throw Exception("No base/strings.xml found")
      val treeList = ArrayList(tree.toList())
      treeList.remove(baseStringsFile)
      // removed lv/strings.xml file with 100+ errors
      treeList.remove(lvStringsFile)
      treeList.add(0, baseStringsFile)
      val baseFormatting = mutableMapOf<String, List<String>>()
      treeList.forEachIndexed { index, file ->
        val isBase = index == 0
        val initialLines = ArrayList<String>()
        val finalLines = ArrayList<String>()
        val errors = ArrayList<String>()

        file.useLines { lines ->
          val multiline = ArrayList<String>()
          lines.forEach { line ->
            initialLines.add(line)
            if (stringRegex.matches(line)) {
              val fixedLine = line.removeCDATA().addCDATA(file.absolutePath)
              val lineId = fixedLine.id()
              if (isBase) {
                baseFormatting[lineId] = fixedLine.formatting(file.absolutePath)
              } else if (baseFormatting[lineId] != fixedLine.formatting(file.absolutePath)) {
                errors.add("Incorrect formatting in string: $fixedLine \nin ${file.absolutePath}.\n" +
                    "If you want to remove non-base translation, search this Regex and replace with empty value in IDE:\n" +
                    "[ ]*<.*\"${line.substringAfter("\"").substringBefore("\"")}\"[^/]*\\n*.*string>\\n")
              }
              finalLines.add(fixedLine)
            } else if (multiline.isEmpty() && startStringRegex.containsMatchIn(line)) {
              multiline.add(line)
            } else if (multiline.isNotEmpty() && endStringRegex.containsMatchIn(line)) {
              multiline.add(line)
              val fixedLines = multiline.joinToString("\n").removeCDATA().addCDATA(file.absolutePath).split("\n")
              val fixedLinesJoined = fixedLines.joinToString("")
              val lineId = fixedLinesJoined.id()
              if (isBase) {
                baseFormatting[lineId] = fixedLinesJoined.formatting(file.absolutePath)
              } else if (baseFormatting[lineId] != fixedLinesJoined.formatting(file.absolutePath)) {
                errors.add("Incorrect formatting in string: $fixedLinesJoined \nin ${file.absolutePath}")
              }
              finalLines.addAll(fixedLines)
              multiline.clear()
            } else if (multiline.isNotEmpty()) {
              multiline.add(line)
            } else {
              finalLines.add(line)
            }
          }
          if (multiline.isNotEmpty()) {
            errors.add("Unclosed string tag: ${multiline.joinToString("\n")} \nin ${file.absolutePath}")
          }
        }

        if (errors.isNotEmpty()) {
          throw Exception("Found errors: \n\n${errors.joinToString("\n\n")}")
        }

        if (!debug && finalLines != initialLines) {
          file.writer().use {
            finalLines.forEachIndexed { index, line ->
              it.write(line)
              if (index != finalLines.lastIndex) {
                it.write("\n")
              }
            }
          }
        }
      }
    }
  }
}

// The desktop test lane exercises the shared PECS C core through the same JNI file the
// Android build compiles (Round I-B1). The host library is rebuilt before desktopTest so
// the suite never runs against a stale or missing bridge; the script fails loudly when a
// C compiler or JDK headers are unavailable.
val popopxRepoRoot = rootProject.projectDir.parentFile.parentFile
val buildPecsIdentityHost =
  tasks.register<Exec>("buildPecsIdentityHost") {
    workingDir = popopxRepoRoot
    commandLine("sh", "tools/pecs-identity/build-host.sh")
    inputs.file(
      "src/commonMain/cpp/android/pecs-identity/pecs_identity_jni.c",
    )
    inputs.file(popopxRepoRoot.resolve("tools/pecs-identity/build-host.sh"))
    outputs.dir(popopxRepoRoot.resolve("build/pecs-identity"))
    // The C core lives outside this build; never trust an artifact the inputs can't name.
    outputs.upToDateWhen { false }
  }

tasks.withType<Test>().configureEach { dependsOn(buildPecsIdentityHost) }
