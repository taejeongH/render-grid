plugins {
    java
    id("org.springframework.boot")
}

java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }

dependencies {
    implementation(project(":output-validation"))
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.1.2"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("software.amazon.awssdk:s3:2.59.10")
    implementation("software.amazon.awssdk:url-connection-client:2.59.10")
    compileOnly("org.projectlombok:lombok")
    annotationProcessor(platform("org.springframework.boot:spring-boot-dependencies:4.1.2"))
    annotationProcessor("org.projectlombok:lombok")
    runtimeOnly("org.postgresql:postgresql")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// 파일 정리의 시점은 통합 테스트가 직접 제어한다. 실제 서버에서는 기본 활성화다.
tasks.withType<Test>().configureEach { systemProperty("rendergrid.projects.deletion-enabled", "false"); systemProperty("rendergrid.metadata.queue.enabled", "false") }

tasks.test { useJUnitPlatform { excludeTags("postgres", "blender") } }

tasks.register<Test>("blenderTest") {
    description = "실제 Blender로 Scene 분석과 에셋 진단 및 프로세스 정리를 검증한다."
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

tasks.register<Test>("integrationTest") {
    description = "실제 PostgreSQL에서 스키마와 JPA 저장 계층을 검증한다."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("postgres") }
    shouldRunAfter(tasks.test)
    outputs.upToDateWhen { false }
    doFirst {
        require(!System.getenv("TEST_DB_URL").isNullOrBlank()) { "TEST_DB_URL 환경 변수를 설정해야 합니다." }
        require(!System.getenv("TEST_DB_USERNAME").isNullOrBlank()) { "TEST_DB_USERNAME 환경 변수를 설정해야 합니다." }
        require(!System.getenv("TEST_DB_PASSWORD").isNullOrBlank()) { "TEST_DB_PASSWORD 환경 변수를 설정해야 합니다." }
    }
}
