plugins { java; application }
repositories { mavenCentral() }
java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }
dependencies {
    implementation(platform("software.amazon.awssdk:bom:2.59.10"))
    implementation("software.amazon.awssdk:s3")
    implementation("software.amazon.awssdk:url-connection-client")
    testImplementation("org.junit.jupiter:junit-jupiter:5.14.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
application { mainClass.set("io.rendergrid.spike.S3Probe") }
tasks.test { useJUnitPlatform() }
tasks.register("probeClasspath") {
    dependsOn("classes")
    doLast {
        val target = project.layout.buildDirectory.file("classpath.txt").get().asFile
        target.writeText(sourceSets.main.get().runtimeClasspath.asPath)
    }
}
