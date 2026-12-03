// Pure Kotlin: the protocol, safety rules, simulator, flag detection and
// session files. No Android classes, so it all runs as plain JVM unit tests.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // Android ships org.json; the JVM tests need a real copy of it.
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    // Tests read the shared ID table from the Python package.
    systemProperty("idTable", rootProject.file("../ecureader/data/ktm690_ids.json").absolutePath)
}
