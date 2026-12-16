plugins { application }

java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
application { mainClass = "io.rendergrid.worker.WorkerApplication" }

dependencies {
    implementation(project(":output-validation"))
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.1.2"))
    implementation("tools.jackson.core:jackson-databind")
    implementation("org.apache.commons:commons-compress:1.28.0")
    testImplementation(platform("org.springframework.boot:spring-boot-dependencies:4.1.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.mockito:mockito-core")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test { useJUnitPlatform { excludeTags("blender") } }

tasks.withType<Test>().configureEach {
    systemProperty("worker.runtime.classpath", sourceSets.main.get().runtimeClasspath.asPath)
}

tasks.register<Test>("blenderTest") {
    description = "실제 Blender의 CPU 렌더링과 출력 설정 및 실행 보고를 검증한다."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("blender") }
    shouldRunAfter(tasks.test)
    outputs.upToDateWhen { false }
    doFirst {
        require(!System.getenv("BLENDER_EXECUTABLE").isNullOrBlank()) { "BLENDER_EXECUTABLE 환경 변수를 설정해야 합니다." }
    }
}
