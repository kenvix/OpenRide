plugins { id("org.jetbrains.kotlin.jvm") }
kotlin { jvmToolchain(17) }
val coreCheck by tasks.registering(JavaExec::class) {
    dependsOn(tasks.testClasses)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.openride.core.CoreChecksKt")
}
tasks.check { dependsOn(coreCheck) }
tasks.test { failOnNoDiscoveredTests = false }
