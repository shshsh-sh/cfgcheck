plugins {
    java
    application
}

group = "cfgcheck"
version = "0.1.0"

repositories {
    mavenCentral()
}

dependencies {
    // Tai-e 发行版 fat jar（通过 tools/get-tai-e.sh 下载到 lib/）
    implementation(files("lib/tai-e-all-0.5.4.jar"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 17
    options.encoding = "UTF-8"
}

application {
    mainClass = "cfgcheck.Main"
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }
}
