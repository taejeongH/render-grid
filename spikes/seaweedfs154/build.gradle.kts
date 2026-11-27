plugins { java; application }
repositories { mavenCentral() }
java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }
sourceSets.main { java.srcDir("../seaweedfs145/src/main/java") }
dependencies {
    implementation(platform("software.amazon.awssdk:bom:2.59.10"))
    implementation("software.amazon.awssdk:s3")
    implementation("software.amazon.awssdk:url-connection-client")
    testImplementation("org.junit.jupiter:junit-jupiter:5.14.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
tasks.test { useJUnitPlatform() }
application { mainClass.set("io.rendergrid.spike.MultipartPinProbe") }
tasks.register("probeClasspath") {
    dependsOn("classes")
    doLast { layout.buildDirectory.file("classpath.txt").get().asFile.writeText(sourceSets.main.get().runtimeClasspath.asPath) }
}
