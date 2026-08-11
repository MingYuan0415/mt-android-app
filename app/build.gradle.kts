import java.io.ByteArrayOutputStream
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

abstract class VerifyContractPin @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:Input
    abstract val expectedCommit: Property<String>

    @get:Internal
    abstract val repositoryDirectory: DirectoryProperty

    @get:Internal
    abstract val contractDirectory: DirectoryProperty

    @get:InputFile
    abstract val readmeFile: RegularFileProperty

    @TaskAction
    fun verify() {
        fun gitOutput(workingDirectory: File, vararg arguments: String): String {
            val output = ByteArrayOutputStream()
            execOperations.exec {
                workingDir(workingDirectory)
                commandLine("git", *arguments)
                standardOutput = output
            }.assertNormalExitValue()
            return output.toString(Charsets.UTF_8).trim()
        }

        val expected = expectedCommit.get()
        val repository = repositoryDirectory.get().asFile
        val contract = contractDirectory.get().asFile
        val gitlinkEntry = gitOutput(
            repository,
            "ls-files",
            "--stage",
            "--",
            "contracts/provisioning",
        )
        val gitlink = GITLINK_PATTERN.matchEntire(gitlinkEntry)?.groupValues?.get(1)
            ?: error("contracts/provisioning is not a single staged gitlink: $gitlinkEntry")
        val headGitlinkEntry = gitOutput(
            repository,
            "ls-tree",
            "HEAD",
            "--",
            "contracts/provisioning",
        )
        val headGitlink = HEAD_GITLINK_PATTERN.matchEntire(headGitlinkEntry)?.groupValues?.get(1)
            ?: error("contracts/provisioning is not a single HEAD gitlink: $headGitlinkEntry")
        val checkout = gitOutput(contract, "rev-parse", "HEAD")
        val contractStatus = gitOutput(
            contract,
            "status",
            "--porcelain=v1",
            "--untracked-files=all",
        )
        check(gitlink == expected) {
            "contract gitlink $gitlink does not match expected $expected"
        }
        check(headGitlink == gitlink) {
            "contract HEAD gitlink $headGitlink does not match staged gitlink $gitlink"
        }
        check(checkout == gitlink) {
            "contract checkout $checkout does not match gitlink $gitlink"
        }
        check(contractStatus.isBlank()) {
            "contract checkout contains unpinned changes:\n$contractStatus"
        }

        val documentedPins = README_PIN_PATTERN.findAll(readmeFile.get().asFile.readText())
            .map { it.groupValues[1] }
            .toList()
        check(documentedPins == listOf(gitlink)) {
            "README current contract pin $documentedPins does not exactly match $gitlink"
        }
    }

    private companion object {
        val GITLINK_PATTERN = Regex(
            """160000 ([0-9a-f]{40}) 0\tcontracts/provisioning""",
        )
        val HEAD_GITLINK_PATTERN = Regex(
            """160000 commit ([0-9a-f]{40})\tcontracts/provisioning""",
        )
        val README_PIN_PATTERN = Regex(
            """The canonical wire contract is pinned as the `contracts/provisioning` Git\s+""" +
                """submodule\. The gitlink is authoritative; this revision pins\s+""" +
                """`([0-9a-f]{40})`\.""",
        )
    }
}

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
val expectedContractCommit = "2467db1051748d0828f7b3c0763b8ae058d59ef3"

val verifyContractPin = tasks.register<VerifyContractPin>("verifyContractPin") {
    group = "verification"
    description = "Verifies the provisioning gitlink, checkout, and documented commit agree."
    expectedCommit.set(expectedContractCommit)
    repositoryDirectory.set(rootProject.layout.projectDirectory)
    contractDirectory.set(rootProject.layout.projectDirectory.dir("contracts/provisioning"))
    readmeFile.set(rootProject.layout.projectDirectory.file("README.md"))
}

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
tasks.named("check").configure { dependsOn(verifyContractPin) }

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
