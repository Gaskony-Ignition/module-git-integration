import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

plugins {
    id("io.ia.sdk.modl") version("0.5.0")
}

// -Ptarget2027 builds the Ignition 2027 file instead: required version 2027.2.0, named
// GitIntegration-<ver>-ignition2027.modl, compiled against the 2027 SDK on Java 25, with the legacy SimpleORM config importer left out (2027
// no longer ships simple-orm). The default build is the 8.3 file, unchanged. The platform refuses a
// module whose required version is another major, so each file installs on its own version only.
val target2027 = providers.gradleProperty("target2027").isPresent
extra["target2027"] = target2027

// SDK jars to compile against (latest stable 8.3.x on IA Nexus; 2027's SDK for the 2027 file).
val sdk_version = if (target2027) "2027.2.0-beta1" else "8.3.6"
extra["sdk_version"] = sdk_version
// 2027 gateways run Java 25 and their jars are Java 25 class files, which javac 17 cannot read.
extra["jdk"] = if (target2027) 25 else 17

// Minimum gateway the module installs on. Decoupled from sdk_version: the migration
// only uses APIs present since 8.3.0, so any 8.3.x gateway can load this module.
val min_ignition_version = "8.3.0"

val required_ignition_version = if (target2027) "2027.2.0" else min_ignition_version

val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHH"))

// version.properties is the single source of truth, so release.sh and the build agree.
val releaseVersion = file("version.properties").readLines()
    .first { it.startsWith("version=") }.substringAfter("=").trim()

allprojects {
    version = "$releaseVersion.$timestamp"
}

ignitionModule {
    name.set("Git Integration")
    fileName.set(if (target2027) "GitIntegration-$releaseVersion-ignition2027.modl" else "GitIntegration-$releaseVersion.modl")
    // The id and the com.operametrix.* packages stay: changing them makes this a different module
    // to the gateway (uninstall/reinstall, config repo re-initialised) and every later merge from
    // upstream would conflict on paths that no longer match. The Beerware notice in license.html
    // is retained, as that licence requires.
    id.set("com.operametrix.ignition.git")
    moduleVersion.set("${project.version}")
    moduleDescription.set("Version-controls Ignition project resources and gateway config from the Designer and the gateway. Gaskony build of the OperaMetrix Git module.")
    license.set("license.html")
    requiredIgnitionVersion.set(required_ignition_version)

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

    // -Punsigned builds GitIntegration-<ver>[-ignition2027].unsigned.modl with no signing key, for a test gateway
    // started with -Dignition.allowunsignedmodules=true (test/regression/docker.sh).
    skipModlSigning.set(providers.gradleProperty("unsigned").isPresent)
}
