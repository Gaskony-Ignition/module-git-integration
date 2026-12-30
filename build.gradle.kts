import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

plugins {
    id("io.ia.sdk.modl") version("0.5.0")
}

// SDK jars to compile against (latest stable 8.3.x on IA Nexus).
val sdk_version = "8.3.11"
extra["sdk_version"] = sdk_version

// Minimum gateway the module installs on. Decoupled from sdk_version: the migration
// only uses APIs present since 8.3.0, so any 8.3.x gateway can load this module.
val min_ignition_version = "8.3.0"

// Two files per release from the same code and jars. The default build is the Ignition 8.3 file; -Ptarget2027 builds
// the Ignition 2027 file (-Ptarget2027=false does not). A gateway refuses a module whose required version is another major.
val target2027 = providers.gradleProperty("target2027").map { it != "false" }.getOrElse(false)

val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHH"))

// version.properties is the single source of truth, so release.sh and the build agree.
val releaseVersion = file("version.properties").readLines()
    .first { it.startsWith("version=") }.substringAfter("=").trim()

allprojects {
    version = "$releaseVersion.$timestamp"

    // Sources are UTF-8 (arrows and dashes in strings); without this javac reads them in the
    // platform charset, which under an unset or POSIX locale mangles them.
    tasks.withType<JavaCompile>().configureEach { options.encoding = "UTF-8" }
    tasks.withType<Javadoc>().configureEach { options.encoding = "UTF-8" }
}

// Checkstyle, as the other Gaskony modules run it (config/checkstyle/checkstyle.xml), wired into `check`.
subprojects {
    plugins.withType<JavaPlugin> {
        apply(plugin = "checkstyle")
        configure<CheckstyleExtension> {
            toolVersion = "14.4.0"
            configFile = rootProject.file("config/checkstyle/checkstyle.xml")
            isIgnoreFailures = false
            // The rules report at "warning" severity, which fails a build only with no warnings tolerated.
            maxWarnings = 0
        }
        // Checkstyle 11+ runs only on Java 21+. Compilation and the shipped bytecode stay on Java 17.
        val checkstyleLauncher = the<JavaToolchainService>().launcherFor {
            languageVersion.set(JavaLanguageVersion.of(21))
        }
        tasks.withType<Checkstyle>().configureEach {
            javaLauncher.set(checkstyleLauncher)
        }
    }
}

ignitionModule {
    name.set("Git Integration")
    fileName.set("GitIntegration-$releaseVersion" + (if (target2027) "-ignition2027" else "") + ".modl")
    // The id and the com.operametrix.* packages stay: changing them makes this a different module
    // to the gateway (uninstall/reinstall, config repo re-initialised) and every later merge from
    // upstream would conflict on paths that no longer match. The Beerware notice in license.html
    // is retained, as that licence requires.
    id.set("com.operametrix.ignition.git")
    moduleVersion.set("${project.version}")
    moduleDescription.set("Version-controls Ignition project resources and gateway config from the Designer and the gateway. Gaskony build of the OperaMetrix Git module.")
    license.set("license.html")
    requiredIgnitionVersion.set(if (target2027) "2027.2.0" else min_ignition_version)

    projectScopes.putAll(mapOf(
        ":common" to "DG",
        ":designer" to "D",
        ":gateway" to "G"
    ))

    // Ignition 8.3+ dependency declaration (replaces moduleDependencies). Empty: no module deps.
    moduleDependencySpecs { }

    hooks.putAll(mapOf(
        "com.operametrix.ignition.git.DesignerHook" to "D",
        "com.operametrix.ignition.git.GatewayHook" to "G"
    ))

    // -Punsigned builds GitIntegration-<ver>.unsigned.modl with no signing key, for a test gateway
    // started with -Dignition.allowunsignedmodules=true (test/regression/docker.sh).
    skipModlSigning.set(providers.gradleProperty("unsigned").isPresent)
}
