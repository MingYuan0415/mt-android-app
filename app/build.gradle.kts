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

    @get:Input
    abstract val expectedDigest: Property<String>

    @get:Internal
    abstract val repositoryDirectory: DirectoryProperty

    @get:Internal
    abstract val contractDirectory: DirectoryProperty

    @get:InputFile
    abstract val readmeFile: RegularFileProperty

    @get:InputFile
    abstract val lockFile: RegularFileProperty

    @get:InputFile
    abstract val buildConfigFile: RegularFileProperty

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
        val expectedDigest = expectedDigest.get()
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
        val checkout = try {
            gitOutput(contract, "rev-parse", "HEAD")
        } catch (error: RuntimeException) {
            /* The repository-side git calls above already succeeded, so any
             * failure here means the checkout is absent or not a git repo. */
            error(
                "contract checkout is missing or not a git repository at " +
                    "$contract; run `git submodule update --init contracts/provisioning`",
            )
        }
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

        val lockLines = lockFile.get().asFile.readLines()
        val lockValues = lockLines.mapNotNull { line ->
            val equalsIndex = line.indexOf('=')
            if (equalsIndex < 1 || line.count { it == '=' } != 1) {
                error("malformed contract lock line: $line")
            }
            line.substring(0, equalsIndex) to line.substring(equalsIndex + 1)
        }.toMap()
        val expectedLock = linkedMapOf(
            "lock_format" to "1",
            "contract_commit" to gitlink,
            "profile" to "device-link/v2",
            "schema_format" to "typed-tlv/1",
            "schema_digest" to expectedDigest,
        )
        check(lockValues == expectedLock) {
            "device-link-contract.lock does not match the pinned contract: $lockValues"
        }

        val readmeText = readmeFile.get().asFile.readText()
        val readmeMarker = "expectedContractCommit=$gitlink"
        check(readmeText.split("\r\n", "\n").any { it.trim() == readmeMarker }) {
            "README missing exact marker line: $readmeMarker"
        }

        /* The App must expose the pinned commit as its build constant
         * (docs/consumers/contract-pin.md); the generated BuildConfig source
         * is the authoritative artifact. */
        val buildConfigText = buildConfigFile.get().asFile.readText()
        val buildConstant = Regex(
            """EXPECTED_CONTRACT_COMMIT\s*=\s*"([0-9a-f]{40})"""",
        ).find(buildConfigText)?.groupValues?.get(1)
        check(buildConstant == gitlink) {
            "BuildConfig.EXPECTED_CONTRACT_COMMIT is missing or does not match the pinned commit"
        }
    }

    private companion object {
        val GITLINK_PATTERN = Regex(
            """160000 ([0-9a-f]{40}) 0\tcontracts/provisioning""",
        )
        val HEAD_GITLINK_PATTERN = Regex(
            """160000 commit ([0-9a-f]{40})\tcontracts/provisioning""",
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

val expectedContractCommit = "10c3a27866cd2a5bff591a24a32000c275956060"
val expectedContractDigest = "7a05f1857f3d86343319eccc488710c1c26d96d828bc71c4e8e26c6a47daf28d"

val verifyContractPin = tasks.register<VerifyContractPin>("verifyContractPin") {
    group = "verification"
    description = "Verifies the provisioning gitlink, checkout, lock, documented commit, and App build constant agree."
    expectedCommit.set(expectedContractCommit)
    expectedDigest.set(expectedContractDigest)
    repositoryDirectory.set(rootProject.layout.projectDirectory)
    contractDirectory.set(rootProject.layout.projectDirectory.dir("contracts/provisioning"))
    readmeFile.set(rootProject.layout.projectDirectory.file("README.md"))
    lockFile.set(rootProject.layout.projectDirectory.file("device-link-contract.lock"))
    buildConfigFile.set(
        layout.buildDirectory.file("generated/source/buildConfig/debug/com/microtech/BuildConfig.java"),
    )
    dependsOn(tasks.named("generateDebugBuildConfig"))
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
        versionName = "0.2.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "EXPECTED_CONTRACT_COMMIT", "\"$expectedContractCommit\"")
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
        getByName("main").java.srcDir(generatedSecurityProto.absolutePath)
        getByName("test").resources.apply {
            srcDir("${rootDir}/contracts/provisioning/fixtures")
            srcDir("${rootDir}/contracts/provisioning/profiles")
            srcDir("${rootDir}/contracts/provisioning/schemas")
            srcDir("${rootDir}/contracts/provisioning/registry")
        }
    }
}

tasks.named("preBuild").configure { dependsOn(generateSecurityProto) }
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
    testImplementation(libs.snakeyaml)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.runner)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
