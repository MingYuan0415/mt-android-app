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
            "contracts/device_link",
        )
        val gitlink = GITLINK_PATTERN.matchEntire(gitlinkEntry)?.groupValues?.get(1)
            ?: error("contracts/device_link is not a single staged gitlink: $gitlinkEntry")
        val headGitlinkEntry = gitOutput(
            repository,
            "ls-tree",
            "HEAD",
            "--",
            "contracts/device_link",
        )
        val headGitlink = HEAD_GITLINK_PATTERN.matchEntire(headGitlinkEntry)?.groupValues?.get(1)
            ?: error("contracts/device_link is not a single HEAD gitlink: $headGitlinkEntry")
        val checkout = try {
            gitOutput(contract, "rev-parse", "HEAD")
        } catch (error: RuntimeException) {
            /* The repository-side git calls above already succeeded, so any
             * failure here means the checkout is absent or not a git repo. */
            error(
                "contract checkout is missing or not a git repository at " +
                    "$contract; run `git submodule update --init contracts/device_link`",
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

        val checkerOutput = ByteArrayOutputStream()
        execOperations.exec {
            workingDir(repository)
            commandLine("python", "contracts/device_link/tooling/check.py")
            standardOutput = checkerOutput
        }.assertNormalExitValue()
        val computedDigest = Regex("schema_digest=([0-9a-f]{64})")
            .find(checkerOutput.toString(Charsets.UTF_8))
            ?.groupValues
            ?.get(1)
            ?: error("contract checker did not report schema_digest")
        check(computedDigest == expectedDigest) {
            "computed contract digest $computedDigest does not match expected $expectedDigest"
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
            "profile" to "device-link/v1",
            "schema_format" to "fixed-binary/1",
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
        val readmeDigestMarker = "expectedContractSchemaDigest=$expectedDigest"
        check(readmeText.split("\r\n", "\n").any { it.trim() == readmeDigestMarker }) {
            "README missing exact marker line: $readmeDigestMarker"
        }

        /* The generated BuildConfig source is the authoritative App artifact
         * for the pinned contract commit and schema digest. */
        val buildConfigText = buildConfigFile.get().asFile.readText()
        val buildConstant = Regex(
            """EXPECTED_CONTRACT_COMMIT\s*=\s*"([0-9a-f]{40})"""",
        ).find(buildConfigText)?.groupValues?.get(1)
        check(buildConstant == gitlink) {
            "BuildConfig.EXPECTED_CONTRACT_COMMIT is missing or does not match the pinned commit"
        }
        val digestConstant = Regex(
            """EXPECTED_CONTRACT_SCHEMA_DIGEST\s*=\s*"([0-9a-f]{64})""",
        ).find(buildConfigText)?.groupValues?.get(1)
        check(digestConstant == expectedDigest) {
            "BuildConfig.EXPECTED_CONTRACT_SCHEMA_DIGEST is missing or does not match the lock"
        }
    }

    private companion object {
        val GITLINK_PATTERN = Regex(
            """160000 ([0-9a-f]{40}) 0\tcontracts/device_link""",
        )
        val HEAD_GITLINK_PATTERN = Regex(
            """160000 commit ([0-9a-f]{40})\tcontracts/device_link""",
        )
    }
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val expectedContractCommit = "0bbb552fe8781f4a973d1ef6e0fd88c09159b742"
val expectedContractDigest = "465bdc3dd09cb8b053a63d778d3e80d2f06fe3957a5e466f564fedc24353e5ed"

val verifyContractPin = tasks.register<VerifyContractPin>("verifyContractPin") {
    group = "verification"
    description = "Verifies the Device Link v1 checkout, computed digest, lock, docs, and App constants."
    expectedCommit.set(expectedContractCommit)
    expectedDigest.set(expectedContractDigest)
    repositoryDirectory.set(rootProject.layout.projectDirectory)
    contractDirectory.set(rootProject.layout.projectDirectory.dir("contracts/device_link"))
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
        buildConfigField("String", "EXPECTED_CONTRACT_SCHEMA_DIGEST", "\"$expectedContractDigest\"")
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
        getByName("main").java.directories.apply {
            clear()
            add("${projectDir}/src/main/java")
        }
        getByName("test").java.directories.apply {
            clear()
            add("${projectDir}/src/test/java")
        }
        getByName("test").resources.directories.add(
            "${rootDir}/contracts/device_link/vectors",
        )
    }
}

tasks.named("check").configure { dependsOn(verifyContractPin) }

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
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
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.kotlinx.coroutines.android)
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
