plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val protocClassifier = when {
    System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> "windows-x86_64"
    System.getProperty("os.name").startsWith("Mac", ignoreCase = true) &&
        System.getProperty("os.arch") == "aarch64" -> "osx-aarch_64"
    System.getProperty("os.name").startsWith("Mac", ignoreCase = true) -> "osx-x86_64"
    else -> "linux-x86_64"
}
val protocCompiler = configurations.create("protocCompiler")

val contractProtoDir = rootProject.layout.projectDirectory.dir("contracts/provisioning/proto")
val generatedContractProtoDir = layout.buildDirectory.dir("generated/source/contractProto/main/java")
val contractProtoFiles = fileTree(contractProtoDir) { include("microtech/link/v1/*.proto") }
val generatedContractProto = generatedContractProtoDir.get().asFile.apply { mkdirs() }

val generateContractProto = tasks.register<Exec>("generateContractProto") {
    inputs.files(contractProtoFiles)
    outputs.dir(generatedContractProto)
    doFirst {
        val outputDir = outputs.files.singleFile
        outputDir.deleteRecursively()
        outputDir.mkdirs()
    }
    executable(protocCompiler.singleFile.absolutePath)
    args(
        "--proto_path=${contractProtoDir.asFile.absolutePath}",
        "--java_out=lite:${generatedContractProto.absolutePath}",
        *contractProtoFiles.files.sortedBy { it.absolutePath }.map { it.absolutePath }.toTypedArray(),
    )
}

val securityProtoDir = project.layout.projectDirectory.dir("src/main/proto")
val generatedSecurityProtoDir = layout.buildDirectory.dir("generated/source/securityProto/main/java")
val securityProtoFiles = fileTree(securityProtoDir) { include("**/*.proto") }
val generatedSecurityProto = generatedSecurityProtoDir.get().asFile.apply { mkdirs() }

val generateSecurityProto = tasks.register<Exec>("generateSecurityProto") {
    inputs.files(securityProtoFiles)
    outputs.dir(generatedSecurityProto)
    doFirst {
        val outputDir = outputs.files.singleFile
        outputDir.deleteRecursively()
        outputDir.mkdirs()
    }
    executable(protocCompiler.singleFile.absolutePath)
    args(
        "--proto_path=${securityProtoDir.asFile.absolutePath}",
        "--java_out=lite:${generatedSecurityProto.absolutePath}",
        *securityProtoFiles.files.sortedBy { it.absolutePath }.map { it.absolutePath }.toTypedArray(),
    )
}

android {
    namespace = "com.microtech"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.microtech"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
    sourceSets {
        getByName("main").java.srcDir(generatedContractProto.absolutePath)
        getByName("main").java.srcDir(generatedSecurityProto.absolutePath)
        getByName("test").resources.srcDir("${rootDir}/contracts/provisioning/fixtures")
    }
}

tasks.named("preBuild").configure { dependsOn(generateContractProto, generateSecurityProto) }

dependencies {
    protocCompiler("com.google.protobuf:protoc:${libs.versions.protobuf.get()}:$protocClassifier@exe")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.mlkit.barcode.scanning)
    implementation(libs.moshi)
    implementation(libs.protobuf.javalite)
    testImplementation(libs.junit)
    testImplementation(libs.json.jvm)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.runner)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
