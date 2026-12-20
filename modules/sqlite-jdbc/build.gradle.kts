plugins {
    `java-library`
    kotlin("jvm")
}

group = "org.example"
version = "0.0.1-SNAPSHOT"

repositories {
    mavenCentral()
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

// §46 코어(:modules:sqlite, §39)와 같이 Java 21 에서 돈다 — 툴체인은 25, 바이트코드·API 는 21
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        freeCompilerArgs.add("-Xjdk-release=21")
    }
}
tasks.named<JavaCompile>("compileJava") { options.release.set(21) }
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    compilerOptions.freeCompilerArgs.set(emptyList())
}
tasks.named<JavaCompile>("compileTestJava") { options.release.set(21) }

dependencies {
    // sqlite4j(Apache-2.0) 벤더링 + WorkerDB — 실제 엔진은 :modules:sqlite 의 워커 아키텍처
    // api: JDBC 사용자가 코어 타입(가상 테이블 VirtualTableModule 등, BUILD §30)을 직접 구현한다
    api(project(":modules:sqlite"))
    // nullability 어노테이션 (Kotlin 리팩토링 준비) — CLASS 리텐션이라 런타임 불필요
    compileOnly("org.jspecify:jspecify:1.0.0")
    // 벤더링 원본의 optional 의존성 (util/LoggerFactory 가 reflection 으로 유무 감지)
    compileOnly("org.slf4j:slf4j-api:2.0.13")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testImplementation("org.assertj:assertj-core:3.26.3")   // xerial 테스트 코퍼스 사용
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation(kotlin("test"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // 코퍼스의 32-동시-DB 테스트 = 런타임 32개 (공유 linear memory 초기 32MB × 32) — 기본 힙으론 OOM
    maxHeapSize = "4g"
    // §27 테스트 전체를 한 메모리 모드로: -Dsqlol.memoryMode=PER_CONNECTION
    System.getProperty("sqlol.memoryMode")?.let { systemProperty("sqlol.memoryMode", it) }
    // §32 테스트 전체를 네이티브 호환 락으로: -Dsqlol.locking=NATIVE
    System.getProperty("sqlol.locking")?.let { systemProperty("sqlol.locking", it) }
}

// Java 21 런타임에서 전체 테스트 — 코어는 jar 로 들어와 Multi-Release 기본본(21)이 선택된다. `./gradlew :modules:sqlite-jdbc:test21`
val test21 by tasks.registering(Test::class) {
    group = "verification"
    description = "Java 21 런타임으로 전체 테스트"
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    shouldRunAfter(tasks.test)
}
