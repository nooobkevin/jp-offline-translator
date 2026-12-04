import com.android.build.api.artifact.SingleArtifact
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val liteScreens = providers.environmentVariable("LITE_SCREEN_DIR")

android {
    namespace = "io.github.nooobkevin.jpoffline"
    compileSdk = 35
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "io.github.nooobkevin.jpoffline"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    flavorDimensions += "engine"
    productFlavors {
        create("hymt") {
            dimension = "engine"
        }
        create("lite") {
            dimension = "engine"
            applicationIdSuffix = ".lite"
            versionNameSuffix = "-lite"
        }
    }
    buildFeatures { compose = true }
    if (liteScreens.isPresent) {
        sourceSets.named("testLite") { java.srcDir("src/testLiteScreens/java") }
        testOptions.unitTests.isIncludeAndroidResources = true
        testOptions.unitTests.all {
            it.systemProperty("roborazzi.test.record", "true")
            it.systemProperty("lite.screen.dir", liteScreens.get())
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(21) }
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)

androidComponents.onVariants { variant ->
    val suffix = variant.name.replaceFirstChar { it.uppercase() }
    val flavor = variant.productFlavors.single().second
    val lite = flavor == "lite"
    val mergedManifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
    val sourceManifests = listOf("main", flavor, variant.name, checkNotNull(variant.buildType))
        .map { file("src/$it/AndroidManifest.xml") }.filter { it.isFile }
    val permissionCheck = tasks.register("check${suffix}${if (lite) "Lite" else "Offline"}Manifest") {
        group = "verification"
        inputs.file(mergedManifest)
        inputs.files(sourceManifests)
        doLast {
            val androidNamespace = "http://schemas.android.com/apk/res/android"
            val toolsNamespace = "http://schemas.android.com/tools"
            val parser = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }.newDocumentBuilder()
            val internet = "android.permission.INTERNET"
            val allowed = setOf(
                "android.permission.CAMERA", "android.permission.ACCESS_NETWORK_STATE",
                "${variant.applicationId.get()}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
            ) + if (lite) setOf(internet) else emptySet()
            val merged = mergedManifest.get().asFile
            (sourceManifests + merged).forEach { manifest ->
                val document = parser.parse(manifest)
                val nodes = document.documentElement.childNodes
                val permissions = (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
                    .filter { it.tagName.startsWith("uses-permission") }
                    .filterNot { manifest != merged && it.getAttributeNS(toolsNamespace, "node") == "remove" }
                    .map { it.getAttributeNS(androidNamespace, "name") }.toSet()
                check(permissions.all { it in allowed }) { "Unexpected permissions in $manifest: ${permissions - allowed}" }
                check(internet !in permissions || manifest == merged || manifest == file("src/lite/AndroidManifest.xml")) {
                    "INTERNET must be declared in the Lite flavor manifest only: $manifest"
                }
                if (manifest == merged || manifest == file("src/lite/AndroidManifest.xml")) {
                    check((internet in permissions) == lite) { "Incorrect INTERNET permission in $manifest" }
                }
                if (lite && manifest == merged) {
                    val application = document.getElementsByTagName("application").item(0) as Element
                    check(application.getAttributeNS(androidNamespace, "networkSecurityConfig") == "@xml/lite_pack_network") {
                        "Lite model-download network policy missing in $manifest"
                    }
                    val metadata = document.getElementsByTagName("meta-data")
                    check((0 until metadata.length).none {
                        (metadata.item(it) as Element).getAttributeNS(androidNamespace, "name")
                            .startsWith("backend:com.google.android.datatransport.cct.")
                    }) { "CCT telemetry backend found in $manifest" }
                }
                logger.lifecycle("${variant.name}: ${manifest.name} permissions: ${permissions.sorted()}")
            }
        }
    }
    tasks.matching { it.name in setOf("assemble$suffix", "check", "test${suffix}UnitTest", "lint$suffix") }
        .configureEach { dependsOn(permissionCheck) }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    val cameraX = "1.5.3"
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-core:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    "hymtImplementation"(project(":hymt-native"))
    "liteImplementation"("com.google.mlkit:translate:17.0.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    testImplementation("junit:junit:4.13.2")
    if (liteScreens.isPresent) {
        "liteImplementation"("androidx.compose.ui:ui-test-manifest")
        "testLiteImplementation"(platform("androidx.compose:compose-bom:2025.04.01"))
        "testLiteImplementation"("androidx.compose.ui:ui-test-junit4")
        "testLiteImplementation"("org.robolectric:robolectric:4.15.1")
        "testLiteImplementation"("io.github.takahirom.roborazzi:roborazzi:1.43.1")
        "testLiteImplementation"("io.github.takahirom.roborazzi:roborazzi-compose:1.43.1")
    }
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.04.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
