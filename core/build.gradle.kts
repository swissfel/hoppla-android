plugins {
    id("org.jetbrains.kotlin.jvm")
}

java { toolchain { languageVersion.set(JavaLanguageVersion.of(17)) } }

dependencies {
    api("com.github.mwiede:jsch:0.2.20")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    // The simulation test talks to tools/fake_hopx.py of the desktop project when it runs.
    systemProperty("hoppla.fakeHop", System.getProperty("hoppla.fakeHop") ?: "")
    testLogging { events("passed", "skipped", "failed"); showStandardStreams = true }
}
