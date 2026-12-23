plugins {
    `java-library`
}

java {
    toolchain {
        languageVersion.set(org.gradle.jvm.toolchain.JavaLanguageVersion.of(rootProject.extra["jdk"] as Int))
    }
}

// The 2027 file (-Ptarget2027) has no SimpleORM: the legacy importer and its record classes are swapped
// for a stub that does nothing, and the files that use an API 2027 changed are swapped for copies (src/2027). The default 8.3 build compiles the real ones.
if (rootProject.extra["target2027"] == true) {
    sourceSets.main {
        java.exclude(
            "**/records/legacy/GitLegacyImporter.java",
            "**/records/legacy/LegacyProjectsConfig.java",
            "**/records/legacy/LegacyReposUsers.java",
            "**/records/legacy/LegacyRemoteCredentials.java",
            "**/records/legacy/LegacyUserSshKey.java",
            "**/records/legacy/LegacyUserHttpsCredential.java",
            // Replaced by src/2027 copies written against the 2027 SDK:
            "**/git/RouteActor.java",
            "**/automation/GitAudit.java",
            "**/automation/ProjectProps.java",
            "**/managers/GitTagManager.java"
        )
        java.srcDir("src/2027/java") // the stub sits outside its package path: the excludes above match by path
    }
}

if (rootProject.extra["target2027"] == true) {
    // Its stand-in for a Designer session's User implements an interface 2027 widened (getAuditActor):
    // not compiled for the 2027 file's unit tests, which run the rest. Listed in the report.
    sourceSets.test { java.exclude("**/GatewayWriteTest.java") }
}

dependencies {
    api(project(":common"))

    compileOnly("com.inductiveautomation.ignitionsdk:ignition-common:${rootProject.extra["sdk_version"]}")
    compileOnly("com.inductiveautomation.ignitionsdk:gateway-api:${rootProject.extra["sdk_version"]}")

    // Jython is the platform's and must NEVER be shipped: a second copy would not be the one
    // running project scripts, so the automation payload would be built from foreign PyObject
    // classes. compileOnly, at or below what the gateway bundles (8.3.x ships jython-ia 2.7.4.x).
    compileOnly("org.python:jython-ia:2.7.3.5")

    modlImplementation("org.eclipse.jgit:org.eclipse.jgit.ssh.apache:7.8.1.202611041320-r")
    // JGit's transitive pins lag their own releases; these lift them to the latest stable.
    // sshd brings jcl-over-slf4j 1.7.x, built for the slf4j 1.x API; aligned with slf4j-api 2.x.
    modlImplementation("org.apache.sshd:sshd-osgi:2.20.1")
    // As JGit declares it: sshd-osgi already holds sshd-core and sshd-common.
    modlImplementation("org.apache.sshd:sshd-sftp:2.20.1") {
        exclude(group = "org.apache.sshd", module = "sshd-core")
        exclude(group = "org.apache.sshd", module = "sshd-common")
    }
    modlImplementation("commons-codec:commons-codec:1.23.0")
    modlImplementation("org.slf4j:slf4j-api:2.0.20")
    modlImplementation("org.slf4j:jcl-over-slf4j:2.0.20")

    // Bundles the Config Versioning React page (built by :web-ui) into the gateway jar under mounted/.
    modlImplementation(project(":web-ui"))

    // Tests run outside a Gateway: JGit only, for the pure branch logic.
    testImplementation("org.eclipse.jgit:org.eclipse.jgit:7.8.1.202611041320-r")
    testImplementation("org.junit.jupiter:junit-jupiter-api:5.14.4")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.14.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.14.4")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.20")
    // IgnitionReformat parses JSON with the platform's shaded Gson; ModeStoreSingletonTest builds
    // real resources and codecs against a stand-in ConfigurationManager.
    testImplementation("com.inductiveautomation.ignitionsdk:ignition-common:${rootProject.extra["sdk_version"]}")
    testImplementation("com.inductiveautomation.ignitionsdk:gateway-api:${rootProject.extra["sdk_version"]}")
}

tasks.test {
    useJUnitPlatform()
    // JGit reads the developer's ~/.gitconfig (user.home) and XDG config: one with
    // commit.gpgsign=true made every test that commits fail. The tests get an empty home instead.
    val home = layout.buildDirectory.dir("test-home").get().asFile
    doFirst { home.mkdirs() }
    systemProperty("user.home", home.absolutePath)
    environment("XDG_CONFIG_HOME", home.absolutePath)
    environment("GIT_CONFIG_NOSYSTEM", "1")
}
