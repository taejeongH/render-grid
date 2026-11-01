plugins {
    id("org.springframework.boot") version "4.1.2" apply false
}

subprojects {
    group = "io.rendergrid"
    version = "0.1.0-SNAPSHOT"
    repositories { mavenCentral() }
}
