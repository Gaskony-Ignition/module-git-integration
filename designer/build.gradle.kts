plugins {
    `java-library`
}

java {
    toolchain {
        languageVersion.set(org.gradle.jvm.toolchain.JavaLanguageVersion.of(rootProject.extra["jdk"] as Int))
    }
}

dependencies {
    api(project(":common"))

    modlImplementation("com.intellij:forms_rt:7.0.3")

    compileOnly("com.inductiveautomation.ignitionsdk:ignition-common:${rootProject.extra["sdk_version"]}")
    compileOnly("com.inductiveautomation.ignitionsdk:client-api:${rootProject.extra["sdk_version"]}")
    compileOnly("com.inductiveautomation.ignitionsdk:designer-api:${rootProject.extra["sdk_version"]}")
    compileOnly("com.inductiveautomation.ignitionsdk:vision-designer-api:${rootProject.extra["sdk_version"]}")

    compileOnly("org.projectlombok:lombok:1.18.48")
    annotationProcessor("org.projectlombok:lombok:1.18.48")

    // Unit tests run the panels, popups and actions against a mocked GitScriptInterface: no gateway.
    testImplementation("com.inductiveautomation.ignitionsdk:ignition-common:${rootProject.extra["sdk_version"]}")
    testImplementation("com.inductiveautomation.ignitionsdk:client-api:${rootProject.extra["sdk_version"]}")
    testImplementation("com.inductiveautomation.ignitionsdk:designer-api:${rootProject.extra["sdk_version"]}")
    testImplementation("org.junit.jupiter:junit-jupiter-api:5.14.4")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("org.mockito:mockito-core:5.25.0")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.14.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.14.4")
}

// Headless, as Gradle starts test JVMs (and this VM's JDK has no X11 AWT): panels and tables are
// built for real; dialogs are stood in for by Mockito construction and static mocks on the EDT.
tasks.test {
    useJUnitPlatform()
    systemProperty("java.awt.headless", "true")
    // Mockito's inline mock maker attaches itself as an agent; say so rather than have the JDK warn.
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}
