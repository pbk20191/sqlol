import run.endive.build.time.compiler.Config
import run.endive.build.time.compiler.Generator
import run.endive.compiler.InterpreterFallback
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

buildscript {
    repositories {
        mavenCentral()
    }
    dependencies {
        // 이 스크립트가 직접 호출하는 Config/Generator 를 buildscript classpath 에만 올린다
        // (project classpath 에는 안 실림 — 아래 dependencies 블록과 무관, 공개 API 오염 없음).
        classpath("run.endive:build-time-compiler:1.3.1")
    }
}

plugins {
    kotlin("jvm")
    `java-library`
}

group = "org.example"
version = "0.0.1-SNAPSHOT"

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
    // §39 최저 Java 21: 바이트코드 21 + JDK 21 API 만 (22+ 전용은 java22 소스셋 → Multi-Release JAR)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        freeCompilerArgs.add("-Xjdk-release=21")
    }
}
tasks.named<JavaCompile>("compileJava") { options.release.set(21) }

dependencies {
    // 라이브러리 공개 API에 endive 타입이 노출되지 않으므로 implementation 으로 충분
    // (2026-07 Chicory → endive: Bytecode Alliance 이관, com.dylibso.chicory → run.endive)
    implementation("run.endive:runtime:1.3.1")
    implementation("run.endive:wasi:1.3.1")
    // §28 런타임 로드 확장의 런타임 컴파일 (없으면 인터프리터) — 시제품이라 테스트에서만
    testImplementation("run.endive:compiler:1.3.1")
    // TempStore.JVM_HEAP 의 인메모리 "/tmp" 는 내장 HeapFileSystem (§40) — jimfs+guava 의존성 제거

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

val generatedJavaDir = layout.projectDirectory.dir("chicory-aot/build/sources")
val generatedClassDir = layout.projectDirectory.dir("chicory-aot/build/classes")
val generatedResourcesDir = layout.projectDirectory.dir("chicory-aot/build/resources")

/**
 * endive `build-time-compiler` 의 [Config]/[Generator] 를 **인프로세스로 직접 호출** —
 * 외부 `mvn` 서브프로세스(및 `chicory-aot/pom.xml`) 제거. Maven 플러그인(`EndiveCompilerGenMojo`)의
 * 바이트코드를 역어셈블해 확인한 정확한 호출 순서를 그대로 재현한다:
 * builder 체인 → generateResources(인터프리트 함수 집합 반환) → generateMetaWasm → generateSources
 * → generateModuleInterface (moduleInterface 가 설정된 경우).
 */
abstract class GenerateEndiveModules : DefaultTask() {
    /**
     * 단일 합성 모듈 — SQLite(wasi-sdk threads 빌드 + os_jvm VFS + helpers) 와 손으로 쓴 WasmGC 브리지(WAT)를
     * binaryen wasm-merge 로 합친 것 (wasm-lib/build.sh). GC/typed funcref/externref/multi-memory/threads.
     */
    @get:org.gradle.api.tasks.InputFile
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.NONE)
    abstract val sqliteJvmWasm: org.gradle.api.file.RegularFileProperty

    /**
     * endive 의 함수 쪼개기 (§59) — 바이트코드 8000 을 넘는 함수(VDBE 실행기 등)를 작은 메서드로 나눈다.
     * HotSpot 은 그보다 큰 메서드를 JIT 하지 않아 (`-XX:+DontCompileHugeMethods` 기본값) 안 나누면 인터프리터로만 돈다.
     */
    @get:org.gradle.api.tasks.Input
    abstract val methodSplitting: org.gradle.api.provider.Property<Boolean>

    /** 쪼갤 때 겨누는 조각 크기 (`endive.hugeMethodLimit`, endive 기본 8000). endive 는 크기를 어림하므로 8000 보다 낮춰 여유를 둔다. */
    @get:org.gradle.api.tasks.Input
    abstract val splitLimit: org.gradle.api.provider.Property<Int>

    @get:org.gradle.api.tasks.OutputDirectory
    abstract val outputClasses: org.gradle.api.file.DirectoryProperty

    @get:org.gradle.api.tasks.OutputDirectory
    abstract val outputSources: org.gradle.api.file.DirectoryProperty

    @get:org.gradle.api.tasks.OutputDirectory
    abstract val outputResources: org.gradle.api.file.DirectoryProperty

    @org.gradle.api.tasks.TaskAction
    fun generate() {
        // Compiler 클래스가 로드될 때 한 번 읽는다 — 데몬이 이미 다른 값으로 로드했으면 바뀌지 않으므로 아래 checkMethodSizes 가 지킨다
        System.setProperty("endive.hugeMethodLimit", splitLimit.get().toString())
        // 지운 모듈의 생성물이 남아 jar 에 실리지 않게 (§36: JvmVfsModuleSt 제거 후 실제로 남았다)
        listOf(outputClasses, outputSources, outputResources).forEach { d -> d.asFile.get().let { it.deleteRecursively(); it.mkdirs() } }
        generateOne(sqliteJvmWasm.asFile.get(), "com.example.wasm.JvmVfsModule")
    }

    private fun generateOne(wasmFile: File, name: String) {
        val config = Config.builder()
            .withWasmFile(wasmFile.toPath())
            .withName(name)
            .withTargetClassFolder(outputClasses.asFile.get().toPath())
            .withTargetSourceFolder(outputSources.asFile.get().toPath())
            .withTargetWasmFolder(outputResources.asFile.get().toPath())
            .withInterpreterFallback(InterpreterFallback.FAIL)
            .withInterpretedFunctions(emptySet())
            .withMethodSplitting(methodSplitting.get())
            .withModuleInterface(name)
            .build()
        val generator = Generator(config)
        val interpretedFunctions = generator.generateResources()
        generator.generateMetaWasm(interpretedFunctions)
        generator.generateSources()
        generator.generateModuleInterface(name)
        disableInterruptPolling(outputClasses.asFile.get(), name)
        patchWalChecksum(outputClasses.asFile.get(), name)
        if (methodSplitting.get()) checkMethodSizes(outputClasses.asFile.get())
    }

    /**
     * §60: 생성된 `walChecksumBytes` 맨 앞에 `if (WalChecksum.tryRun(...)) return;` 을 끼운다. 원래 본문은 그대로 남아 빠른 경로가 거절하면 돈다.
     * wasm 에 이름이 없어(§50) 시그니처와 **명령열의 SHA-256** 으로 찾는다 — 함수 번호가 바뀌어도 찾고, 본문이 한 명령이라도 다르면 건드리지 않는다.
     * 못 찾으면 느릴 뿐 틀리지 않으므로 경고만 한다 (`WalChecksumTest` 가 실패로 알린다). SQLite·clang·endive 를 올려 본문이 바뀌면
     * 경고에 찍힌 후보가 `walChecksumBytes` 인지 눈으로 확인하고 지문을 갱신한다.
     */
    private fun patchWalChecksum(classes: File, name: String) {
        val o = org.objectweb.asm.Opcodes.ASM9
        val desc = "(IIIIILrun/endive/runtime/Memory;Lrun/endive/runtime/Instance;)V"
        val candidates = ArrayList<String>(); var patched = 0
        classes.walk().filter { it.name.startsWith(name.substringAfterLast('.') + "MachineFuncGroup_") }.forEach { f ->
            val node = org.objectweb.asm.tree.ClassNode(o)
            val reader = org.objectweb.asm.ClassReader(f.readBytes())
            reader.accept(node, 0)
            val hits = node.methods.filter { it.desc == desc && it.name.startsWith("func_") }.filter { m ->
                val text = StringBuilder()
                val labels = HashMap<org.objectweb.asm.tree.LabelNode, Int>()
                for (i in m.instructions) if (i is org.objectweb.asm.tree.LabelNode) labels[i] = labels.size
                for (i in m.instructions) when (i) {
                    is org.objectweb.asm.tree.LabelNode -> text.append("L${labels[i]};")
                    is org.objectweb.asm.tree.VarInsnNode -> text.append("${i.opcode} ${i.`var`};")
                    is org.objectweb.asm.tree.IntInsnNode -> text.append("${i.opcode} ${i.operand};")
                    is org.objectweb.asm.tree.LdcInsnNode -> text.append("${i.opcode} ${i.cst};")
                    is org.objectweb.asm.tree.JumpInsnNode -> text.append("${i.opcode} ${labels[i.label]};")
                    is org.objectweb.asm.tree.IincInsnNode -> text.append("${i.opcode} ${i.`var`} ${i.incr};")
                    is org.objectweb.asm.tree.MethodInsnNode -> text.append("${i.opcode} ${i.name}${i.desc};")
                    else -> if (i.opcode >= 0) text.append("${i.opcode};")
                }
                val hash = MessageDigest.getInstance("SHA-256").digest(text.toString().toByteArray())
                    .joinToString("") { "%02x".format(it) }
                // 경고용 후보: int 를 16번 넘게 읽고 다른 wasm 함수를 부르지 않는 것
                val calls = m.instructions.filterIsInstance<org.objectweb.asm.tree.MethodInsnNode>()
                if (calls.count { it.name == "memoryReadInt" } > 16 && calls.none { it.name.startsWith("func_") }) candidates += "${m.name}=$hash"
                hash == WAL_CHECKSUM_SHA256
            }
            if (hits.isEmpty()) return@forEach
            val targets = hits.map { it.name }.toSet()
            val writer = org.objectweb.asm.ClassWriter(reader, 0)
            reader.accept(object : org.objectweb.asm.ClassVisitor(o, writer) {
                override fun visitMethod(access: Int, mName: String, d: String, sig: String?, ex: Array<String>?): org.objectweb.asm.MethodVisitor {
                    val mv = super.visitMethod(access, mName, d, sig, ex)
                    if (mName !in targets || d != desc) return mv
                    patched++
                    return object : org.objectweb.asm.MethodVisitor(o, mv) {
                        override fun visitCode() {
                            super.visitCode()
                            for (i in 0..4) super.visitVarInsn(org.objectweb.asm.Opcodes.ILOAD, i)
                            super.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 5)
                            super.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESTATIC, "org/example/sqlite/core/WalChecksum", "tryRun",
                                "(IIIIILrun/endive/runtime/Memory;)Z", false)
                            val slow = org.objectweb.asm.Label()
                            super.visitJumpInsn(org.objectweb.asm.Opcodes.IFEQ, slow)
                            super.visitInsn(org.objectweb.asm.Opcodes.RETURN)
                            super.visitLabel(slow)
                            super.visitFrame(org.objectweb.asm.Opcodes.F_SAME, 0, null, 0, null)
                        }
                        override fun visitMaxs(stack: Int, locals: Int) = super.visitMaxs(maxOf(stack, 6), locals)
                    }
                }
            }, 0)
            f.writeBytes(writer.toByteArray())
        }
        check(patched <= 1) { "walChecksumBytes 지문이 ${patched}개 메서드와 맞음" }
        if (patched == 0) logger.warn("경고: walChecksumBytes 를 못 찾아 빠른 경로를 끼우지 않았다 (느릴 뿐 결과는 같다). 후보: $candidates")
    }

    private companion object {
        /** `walChecksumBytes` 생성 코드의 지문 — SQLite 3.55.0, wasi-sdk 35 -O2, endive 1.3.1. */
        const val WAL_CHECKSUM_SHA256 = "51e7eace1ca658c68120144f9cf758def3b43b36ca706e3502ae47247e1df59b"
    }

    /**
     * §59: JIT 한도(8000)를 넘는 메서드가 남았으면 경고 — 그 메서드는 인터프리터로만 돈다. 정확성 문제는 아니라 실패시키지 않는다.
     * ASM 은 코드 길이를 알려 주지 않아 클래스 파일의 Code 속성(code_length)을 직접 읽는다.
     */
    private fun checkMethodSizes(classes: File) {
        val big = ArrayList<String>()
        classes.walk().filter { it.extension == "class" }.forEach { f ->
            DataInputStream(f.inputStream().buffered()).use { d ->
                d.readInt(); d.readInt()
                val n = d.readUnsignedShort(); val utf = HashMap<Int, String>()
                var i = 1
                while (i < n) {
                    when (val tag = d.readUnsignedByte()) {
                        1 -> utf[i] = d.readUTF()
                        5, 6 -> { d.readLong(); i++ }
                        7, 8, 16, 19, 20 -> d.readUnsignedShort()
                        15 -> { d.readUnsignedByte(); d.readUnsignedShort() }
                        3, 4, 9, 10, 11, 12, 17, 18 -> d.readInt()
                        else -> error("상수 풀 태그 $tag: $f")
                    }
                    i++
                }
                d.skipNBytes(6); d.skipNBytes(2L * d.readUnsignedShort())
                repeat(2) {   // 필드, 메서드 (필드에는 Code 가 없다)
                    repeat(d.readUnsignedShort()) {
                        d.readUnsignedShort(); val name = utf[d.readUnsignedShort()]; d.readUnsignedShort()
                        repeat(d.readUnsignedShort()) {
                            val attr = utf[d.readUnsignedShort()]; val body = d.readNBytes(d.readInt())
                            if (attr == "Code") {
                                val len = ByteBuffer.wrap(body).getInt(4)
                                if (len > 8000) big += "$name=$len"
                            }
                        }
                    }
                }
            }
        }
        if (big.isNotEmpty()) logger.warn("경고: JIT 한도(8000바이트)를 넘는 생성 메서드 ${big.size}개 — 인터프리터로만 돈다 (sqlol.splitLimit 을 낮춰 볼 것): $big")
    }

    /**
     * §49: 생성된 머신이 뒤로 가는 분기·호출마다 부르는 `checkInterruption()`(스레드가 인터럽트돼 있으면
     * `WasmInterruptedException`) 을 빈 메서드로 바꾼다. 그 예외는 게스트 C 코드를 아무 데서나 끊어 sqlite 뮤텍스·malloc 힙을
     * 쥔 채로 남기고, 그 뒤 같은 메모리를 쓰는 호출은 영원히 기다린다 (BUILD §48 "BUSY 창이 드러낸 것").
     * 대신 인터럽트는 progress handler 가 보고 문장을 SQLITE_INTERRUPT 로 깨끗이 끝낸다 ([JvmVfsRuntime.installProgress]).
     * endive 가 이름·시그니처를 바꾸면 여기서 빌드가 실패한다 (조용히 옛 동작으로 돌아가지 않게).
     */
    private fun disableInterruptPolling(classes: File, name: String) {
        val f = File(classes, name.replace('.', '/') + "MachineShaded.class")
        check(f.isFile) { "생성 클래스 없음: $f" }
        val reader = org.objectweb.asm.ClassReader(f.readBytes())
        val writer = org.objectweb.asm.ClassWriter(0)
        var patched = 0
        reader.accept(object : org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
            override fun visitMethod(access: Int, mName: String, desc: String, sig: String?, ex: Array<String>?): org.objectweb.asm.MethodVisitor? {
                val mv = super.visitMethod(access, mName, desc, sig, ex)
                if (mName != "checkInterruption" || desc != "()V") return mv
                patched++
                mv.visitCode()
                mv.visitInsn(org.objectweb.asm.Opcodes.RETURN)
                mv.visitMaxs(0, 0)
                mv.visitEnd()
                return null   // 원래 본문은 버린다
            }
        }, 0)
        check(patched == 1) { "checkInterruption()V 를 ${patched}개 찾음 (1개여야 함): $f" }
        f.writeBytes(writer.toByteArray())
    }
}

val generateWasmAot by tasks.registering(GenerateEndiveModules::class) {
    group = "code generation"
    description = "endive build-time-compiler 를 인프로세스로 실행해 wasm → Java/클래스 생성"

    sqliteJvmWasm.set(layout.projectDirectory.file("chicory-aot/sqlite3-jvm.wasm"))
    // 비교용으로 끄기: -Psqlol.methodSplitting=false
    splitLimit.set(providers.gradleProperty("sqlol.splitLimit").map { it.toInt() }.orElse(6600))
    methodSplitting.set(providers.gradleProperty("sqlol.methodSplitting").map { it.toBoolean() }.orElse(true))
    outputClasses.set(generatedClassDir)
    outputSources.set(generatedJavaDir)
    outputResources.set(generatedResourcesDir)
}

// endive 컴파일러가 생성한 AOT 머신(.class)은 소스가 아니라 바이트코드로만 존재한다.
// 정식 file 의존성으로 등록해야 컴파일 classpath 에 오르고, IntelliJ 도 라이브러리로 인식한다.
dependencies {
    implementation(files(generatedClassDir).builtBy(generateWasmAot))
}

sourceSets {
    named("main") {
        java.srcDirs(generatedJavaDir)
        // jar 에 머신 클래스를 포함시키기 위해 main output 에도 추가
        output.dir(generatedClassDir, "builtBy" to generateWasmAot)
        resources {
            // src/main/resources 는 기본 포함. 생성된 AOT 리소스만 추가.
            srcDir(generatedResourcesDir)
        }
    }
}

// 최저 JVM 을 낮춘 linear memory (PagedMemory, Page, BufferPage, ArrayPage — SegmentPage 만 main) — 모듈 나머지(JDK 25)와 따로
// --release 11 (= endive 최저) 로 컴파일. JDK 13/16+ 절대 벌크 API 는 MethodHandle 로 런타임에 찾는다.
val compat: SourceSet by sourceSets.creating {
    java.srcDir("src/compat/java")
}
dependencies {
    "compatImplementation"("run.endive:runtime:1.3.1")
    // Java 파일의 널 표시 (@NullMarked / @Nullable) — sqlite-jdbc 와 같은 JSpecify. 컴파일 전용 (런타임엔 없어도 됨)
    "compatCompileOnly"("org.jspecify:jspecify:1.0.0")
    compileOnly("org.jspecify:jspecify:1.0.0")
    testCompileOnly("org.jspecify:jspecify:1.0.0")
}
tasks.named<JavaCompile>("compileCompatJava") {
    options.release.set(11)
}
sourceSets {
    named("main") {
        compileClasspath += compat.output
        runtimeClasspath += compat.output
    }
    named("test") {
        compileClasspath += compat.output
        runtimeClasspath += compat.output
    }
}
// §39 Java 22+ 전용 (FFM: MemorySegment 힙 페이지, Arena 매핑) — jar 의 META-INF/versions/22. Java 21 은 main 의 같은 이름 기본본.
val java22: SourceSet by sourceSets.creating {
    java.srcDir("src/java22/java")
    compileClasspath += compat.output
}
dependencies {
    "java22CompileOnly"("org.jspecify:jspecify:1.0.0")
    "java22Implementation"("run.endive:runtime:1.3.1")
}
tasks.named<JavaCompile>("compileJava22Java") { options.release.set(22) }
sourceSets {
    named("test") {
        // JDK 25 테스트가 배포 jar 와 같은 판(22+)을 쓰게 — 같은 이름 클래스는 앞이 이긴다
        compileClasspath = java22.output + compileClasspath
        runtimeClasspath = java22.output + runtimeClasspath
    }
}
tasks.named<Jar>("jar") {
    from(compat.output)
    into("META-INF/versions/22") { from(java22.output) }
    manifest {
        attributes(
            "Multi-Release" to "true",
            // 다른 jar 가 이 패키지에 클래스를 끼워 넣지 못하게 (internal 클래스 보호)
            "Sealed" to "true",
        )
    }
}

// compat 클래스를 JDK 11/17/21 에서 실제로 돌리는 하네스 (BUILD §31) — JUnit 테스트(JDK 25 바이트코드)가 못 밟는
// heap/byte[] 원자 true 경로(11~21)와 절대 벌크 MethodHandle 없는 경로(11/12)를 덮는다. `./gradlew :modules:sqlite:compatHarness`
val compatHarness: SourceSet by sourceSets.creating {
    java.srcDir("src/compatHarness/java")
    compileClasspath += compat.output
    runtimeClasspath += compat.output
}
dependencies {
    "compatHarnessImplementation"("run.endive:runtime:1.3.1")
    "compatHarnessCompileOnly"("org.jspecify:jspecify:1.0.0")
}
tasks.named<JavaCompile>("compileCompatHarnessJava") {
    options.release.set(11)
}
val compatHarnessRuns = listOf(11, 17, 21).map { v ->
    tasks.register<JavaExec>("compatHarnessJdk$v") {
        group = "verification"
        description = "PagedMemory compat 하네스를 JDK $v 에서 실행"
        classpath = compatHarness.runtimeClasspath
        mainClass.set("org.example.sqlite.core.CompatHarness")
        javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(v)) })
    }
}
tasks.register("compatHarness") {
    group = "verification"
    description = "PagedMemory compat 하네스를 JDK 11, 17, 21 에서 실행"
    dependsOn(compatHarnessRuns)
}

kotlin {
    sourceSets {

    }
}

tasks.named("compileKotlin") {

    dependsOn(generateWasmAot)

}
tasks.named("compileJava") {
    dependsOn(generateWasmAot)
}
tasks.named("processResources") {
    dependsOn(generateWasmAot)
}

tasks.named("clean") {
    doLast {
        delete("chicory-aot/build")
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // 수동 벤치 스위치 (예: StringCodecBenchTest) — `-Dsqlol.bench=true` 를 테스트 JVM 으로 전달
    System.getProperty("sqlol.bench")?.let { systemProperty("sqlol.bench", it) }
    System.getProperty("sqlol.benchCells")?.let { systemProperty("sqlol.benchCells", it) }
    System.getProperty("sqlol.shmcheck")?.let { systemProperty("sqlol.shmcheck", it) }
    System.getProperty("sqlol.mem")?.let { systemProperty("sqlol.mem", it) }
    // 벤치용 힙 (기본 테스트 JVM 512MiB) — 예: -Dsqlol.benchHeap=2g
    System.getProperty("sqlol.mems")?.let { systemProperty("sqlol.mems", it) }
    System.getProperty("sqlol.memoryMode")?.let { systemProperty("sqlol.memoryMode", it) }
    System.getProperty("sqlol.locking")?.let { systemProperty("sqlol.locking", it) }
    // §32/§34 상호운용 테스트의 네이티브 CLI 위치 (없으면 PATH → 흔한 Unix 위치)
    System.getProperty("sqlol.sqlite3")?.let { systemProperty("sqlol.sqlite3", it) }
    System.getProperty("sqlol.benchHeap")?.let { maxHeapSize = it }
    // 가상 스레드 캐리어 수 — 코어가 적은 기계(예: Linux 4 vCPU)를 재현할 때. 예: -Djdk.virtualThreadScheduler.parallelism=4
    System.getProperty("jdk.virtualThreadScheduler.parallelism")?.let { systemProperty("jdk.virtualThreadScheduler.parallelism", it) }
}

// §39 Java 21 에서 전체 테스트 — **jar** 를 클래스패스에 (Multi-Release 선택은 jar 에서만 일어난다: 21 = 기본본).
// 테스트 클래스는 바이트코드 21 (JDK 22+ API 를 쓰는 테스트는 버전 가정으로 건너뜀). `./gradlew :modules:sqlite:test21`
// 같은 내용·같은 MR 구조, 봉인만 뺀 사본 — 테스트 클래스가 같은 패키지(org.example.sqlite.core)에 있어 봉인 jar 로는 로드가 거부된다
// (그 거부 자체가 봉인이 동작한다는 증거).
val jarForTest21 by tasks.registering(Jar::class) {
    archiveClassifier.set("test21")
    destinationDirectory.set(layout.buildDirectory.dir("test21-jar"))
    from(zipTree(tasks.named<Jar>("jar").flatMap { it.archiveFile })) { exclude("META-INF/MANIFEST.MF") }
    manifest { attributes("Multi-Release" to "true") }
}
val test21 by tasks.registering(Test::class) {
    group = "verification"
    description = "Java 21 런타임 + Multi-Release jar 로 전체 테스트"
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = files(jarForTest21) + sourceSets["test"].output + configurations["testRuntimeClasspath"]
    shouldRunAfter(tasks.test)
}
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    compilerOptions.freeCompilerArgs.set(emptyList())   // 테스트는 JDK 25 API 참조 허용 (실행은 버전 가정)
}
tasks.named<JavaCompile>("compileTestJava") { options.release.set(21) }
