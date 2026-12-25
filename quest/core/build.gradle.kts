plugins { id("org.jetbrains.kotlin.jvm") }
kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
dependencies {
    // Android ships org.json; only plain JVM tests need a copy.
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}
tasks.test {
    testLogging { events("passed", "failed", "skipped"); showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    inputs.file(rootProject.file("../protocol/vectors.json"))
    // The live test talks to a running Mac app, so its result must never be cached.
    if (System.getenv("QUESTMAC_LIVE") != null) outputs.upToDateWhen { false }
}
