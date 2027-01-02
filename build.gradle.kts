plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
}

// Unit-test coverage with Gradle's own JaCoCo plugin (no added dependency). Every JVM test task runs with the agent;
// `jacocoUnitTestReport` in each module writes XML + CSV for its own classes, crediting any module's tests that ran
// them (every module's .exec is read). Run it after the tests, in its own invocation. Reported, never a gate:
// docs/TESTING.md › Coverage. tools/test-report reads the CSVs.
subprojects {
    // LiteRT-LM 0.18+ (and the kotlin-stdlib / kotlin-reflect it brings) is compiled with Kotlin 2.4; this Kotlin reads
    // its classes once the metadata version check is off, as Google AI Edge Gallery builds the same library.
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
        compilerOptions.freeCompilerArgs.add("-Xskip-metadata-version-check")
    }

    fun wireCoverage(android: Boolean) {
        apply(plugin = "jacoco")
        extensions.configure<JacocoPluginExtension> { toolVersion = "0.8.13" }
        tasks.withType<Test>().configureEach {
            extensions.configure<JacocoTaskExtension> {
                // Robolectric loads the classes under test through its own class loader.
                isIncludeNoLocationClasses = true
                excludes = listOf("jdk.internal.*")
            }
        }
        val root = rootProject.layout.projectDirectory
        tasks.register<JacocoReport>("jacocoUnitTestReport") {
            group = "verification"
            description = "Unit-test coverage of this module's classes (XML + CSV)."
            executionData.from(
                rootProject.fileTree(root) { include("core/*/build/jacoco/*.exec", "feature/*/build/jacoco/*.exec", "app/build/jacoco/*.exec") },
            )
            val classes = if (android) "tmp/kotlin-classes/debug" else "classes/kotlin/main"
            classDirectories.from(
                fileTree(layout.buildDirectory.dir(classes)) {
                    exclude(
                        "**/R.class", "**/R$*.class", "**/BuildConfig.*", "**/*_Factory*", "**/*_HiltModules*", "**/Hilt_*",
                        "**/*_MembersInjector*", "**/*_Impl*", "**/dagger/**", "**/hilt_aggregated_deps/**", "**/*ComposableSingletons*",
                    )
                },
            )
            sourceDirectories.from(files("src/main/kotlin", "src/main/java"))
            reports {
                xml.required.set(true)
                csv.required.set(true)
                html.required.set(false)
            }
        }
    }
    pluginManager.withPlugin("com.android.library") { wireCoverage(android = true) }
    pluginManager.withPlugin("com.android.application") { wireCoverage(android = true) }
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") { wireCoverage(android = false) }
}

// Robolectric downloads its android-all runtime jars from Maven Central at test time, outside Gradle's
// cache, so one refused request on CI fails hundreds of tests before they start. Resolve the pinned jars
// through Gradle instead (cached by setup-gradle, retried by Gradle), copy them to one directory, and
// point every test JVM at it offline. Versions match Robolectric 4.14.1: SDK 34 (@Config level) and
// SDK 35 (targetSdk for tests without one) and SDK 31 (@Config level in some modules). Bump both with the Robolectric version in libs.versions.toml.
// One configuration per jar: both are the same module at different versions, so a single
// configuration would conflict-resolve down to only the newest.
val robolectricAndroidAll34 by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val robolectricAndroidAll35 by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val robolectricAndroidAll31 by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
dependencies {
    robolectricAndroidAll34("org.robolectric:android-all-instrumented:14-robolectric-10818077-i7")
    robolectricAndroidAll35("org.robolectric:android-all-instrumented:15-robolectric-12650502-i7")
    robolectricAndroidAll31("org.robolectric:android-all-instrumented:12-robolectric-7732740-i7")
}
val robolectricDepsDir = layout.buildDirectory.dir("robolectric-deps")
val prefetchRobolectricDeps = tasks.register<Sync>("prefetchRobolectricDeps") {
    from(robolectricAndroidAll31, robolectricAndroidAll34, robolectricAndroidAll35)
    into(robolectricDepsDir)
    doLast {
        val jars = robolectricDepsDir.get().asFile.listFiles()?.map { it.name } ?: emptyList()
        println("Robolectric android-all jars: $jars")
        check(jars.size == 3) { "Expected 3 android-all jars, got $jars" }
    }
}
subprojects {
    tasks.withType<Test>().configureEach {
        dependsOn(":prefetchRobolectricDeps")
        systemProperty("robolectric.offline", "true")
        systemProperty("robolectric.dependency.dir", robolectricDepsDir.get().asFile.absolutePath)
    }
}
