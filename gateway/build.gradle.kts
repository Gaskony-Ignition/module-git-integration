plugins {
    `java-library`
}

java {
    toolchain {
        languageVersion.set(org.gradle.jvm.toolchain.JavaLanguageVersion.of(17))
    }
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

// The 2027 branches, which run only where Ignition 2027 removed an 8.3 method, driven against the
// real 2027.2.0-beta4 SDK: this module's classes, compiled against 8.3 as they ship, linked as a 2027
// gateway links them. The 2027 SDK needs Java 25 (what a 2027 gateway runs), so these compile and run
// on a Java 25 toolchain, in their own task (the unit2027 suite, docs/TESTING.md), not in `test`.
val sdk2027 = "2027.2.0-beta4"
val test2027Set = sourceSets.create("test2027") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}
dependencies {
    "test2027Implementation"("com.inductiveautomation.ignitionsdk:ignition-common:$sdk2027")
    "test2027Implementation"("com.inductiveautomation.ignitionsdk:gateway-api:$sdk2027")
    "test2027Implementation"("org.junit.jupiter:junit-jupiter-api:5.14.4")
    "test2027Implementation"("org.assertj:assertj-core:3.27.7")
    "test2027RuntimeOnly"("org.junit.jupiter:junit-jupiter-engine:5.14.4")
    "test2027RuntimeOnly"("org.junit.platform:junit-platform-launcher:1.14.4")
    "test2027RuntimeOnly"("org.slf4j:slf4j-simple:2.0.20")
}
val test2027 = tasks.register<Test>("test2027") {
    description = "Runs the 2027 branches against the Ignition 2027 SDK."
    group = "verification"
    testClassesDirs = test2027Set.output.classesDirs
    classpath = test2027Set.runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    useJUnitPlatform()
}
tasks.named<JavaCompile>("compileTest2027Java") {
    javaCompiler.set(javaToolchains.compilerFor { languageVersion.set(JavaLanguageVersion.of(25)) })
}
