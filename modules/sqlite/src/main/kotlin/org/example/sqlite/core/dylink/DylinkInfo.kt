package org.example.sqlite.core.dylink

import run.endive.wasm.Parser
import run.endive.wasm.WasmModule
import run.endive.wasm.types.RawSection
import run.endive.wasm.types.SectionId
import run.endive.wasm.types.CustomSection
import run.endive.wasm.types.DylinkSection
import run.endive.wasm.types.NameCustomSection
import run.endive.wasm.types.UnknownCustomSection
import org.example.sqlite.core.LookupUnsafe
import java.lang.invoke.MethodHandle
import java.util.function.Function

/**
 * `dylink.0` 커스텀 섹션 (wasm tool-conventions `DynamicLinking.md`).
 *
 * side module 이 로더에게 요구하는 것: 예약할 메모리/테이블 크기와 정렬, 의존 라이브러리 목록,
 * 그리고 심볼별 부가 플래그. 이 섹션의 존재 여부가 곧 "side module 인가"의 판정이다.
 *
 * @property memorySize   `__memory_base` 부터 예약해야 하는 바이트 수. **data 세그먼트 총량보다 클 수
 *   있다** — 남는 부분이 `.bss` 이고, 명세는 예약 영역을 **0 으로 초기화**하라고 요구한다.
 *   ([SideModuleSpace] 참조 — zero-init 은 위생이 아니라 초기화 프로토콜의 전제다.)
 * @property memoryAlign  메모리 정렬 (2의 거듭제곱 지수).
 * @property tableSize    `__table_base` 부터 예약해야 하는 테이블 엔트리 수.
 * @property tableAlign   테이블 정렬 (2의 거듭제곱 지수).
 * @property needed       의존 공유 라이브러리 이름. **우리는 이 목록을 따르지 않는다** — 예컨대
 *   `libc.so` 를 별도 side module 로 로드하면 같은 linear memory 위에 힙이 둘이 생겨
 *   malloc 계열이 섞인다(BUILD.md 함정 4 의 최악 형태). 확장의 libc 심볼은 반드시 main 의
 *   export 로 해소한다. 채택 툴체인(wasi-sdk 34 threads-PIC)은 이 목록이 비어 있다.
 * @property weakImports  `binding-weak` 로 표시된 import `(module, name)`. **해소 실패가 정상**이며
 *   로더는 이를 오류로 취급하지 않는다.
 * @property tlsExports   `tls` 로 표시된 export 이름. 비어 있지 않으면 그 확장은 thread-local 을
 *   쓴다는 뜻이고, 우리 로더는 `__tls_base` 를 세팅하지 않으므로 **거부해야 한다**.
 */
internal data class DylinkInfo(
    val memorySize: Int,
    val memoryAlign: Int,
    val tableSize: Int,
    val tableAlign: Int,
    val needed: List<String>,
    val weakImports: Set<Pair<String, String>>,
    val tlsExports: Set<String>,
) {
    /** 정렬을 반영한 실제 예약 바이트 수 (`malloc` 결과를 정렬 올림할 여유분 포함). */
    val memoryReserveBytes: Int get() = memorySize + (1 shl memoryAlign) - 1

    companion object {
        /**
         * 섹션 이름. [DylinkSection.NAME] 과 같은 값이지만 **여기서 다시 선언한다** —
         * fallback 경로가 [DylinkSection] 을 이름 하나 때문에 로드하면 안 되기 때문이다.
         */
        const val SECTION_NAME = "dylink.0"

        private const val SUB_MEM_INFO = 1
        private const val SUB_NEEDED = 2
        private const val SUB_EXPORT_INFO = 3
        private const val SUB_IMPORT_INFO = 4

        /** `WASM_SYM_BINDING_WEAK` */
        private const val SYM_BINDING_WEAK = 0x01

        /** `WASM_SYM_TLS` */
        private const val SYM_TLS = 0x100

        /**
         * `dylink.0` 가 **첫 섹션**인지 검사한다 (명세 요구: *"should be the very first section ...
         * this allows detection of whether a binary is a dynamic library without having to scan
         * the entire contents"*).
         *
         * [WasmModule] 은 커스텀 섹션을 **맵**으로 들고 있어 **순서를 알 수 없다** — 이건
         * [ParserListener] 로만 볼 수 있다. `parseWithoutDecoding` 은 디코딩 없이
         * `RawSection(id, bytes)` 만 순서대로 흘려주므로, side module 이 아닌 입력(예: 평범한 wasm)을
         * **전체 디코딩 전에** 싸게 거를 수 있다.
         *
         * `RawSection.contents()` 는 커스텀 섹션의 경우 `name(vec) + payload` 다 — 이름만 읽는다.
         */
        fun isSideModuleBinary(wasm: ByteArray): Boolean {
            var firstName: String? = null
            var seen = false
            Parser.parseWithoutDecoding(wasm) { sec ->
                if (!seen) {
                    seen = true
                    if (sec.sectionId() == SectionId.CUSTOM && sec is RawSection) {
                        firstName = runCatching { Reader(sec.contents()).string() }.getOrNull()
                    }
                }
            }
            return firstName == "dylink.0"
        }

        /**
         * `dylink.0` 를 담은 [Parser] — 커스텀 파서로 [DylinkSection] 을 등록해 **파싱된 채로** 받는다.
         *
         * ⚠️ `withCustomParsers` 는 맵을 **교체**한다. 기본 맵의 `"name"` 파서를 같이 넣지 않으면
         *   name 섹션이 `UnknownCustomSection` 으로 떨어져 `module.nameSection()` 이 깨진다.
         *
         * [DylinkSection] 이 **로드되지 않을 수 있다**: 그 클래스는 endive 의 패키지에 있는데
         * (package-private 생성자를 상속하려면 다른 수가 없다), endive 가 module path 에 있고 우리
         * jar 가 classpath 에 있으면 `run.endive.wasm.types` 의 소유권은 named module 로 가고
         * unnamed module 쪽 같은 패키지 클래스는 **무시된다** → `NoClassDefFoundError`.
         * 그 경우 기본 파서로 물러나고 [from] 이 `UnknownCustomSection` 을 읽는다.
         */
        val PARSER: Parser = runCatching {
            Parser.builder()
                .withCustomParsers(
                    mapOf(
                        SECTION_NAME to Function { DylinkSection(parsePayload(it)) },
                        "name" to Function { NameCustomSection.parse(it) },
                    ),
                )
                .build()
        }.getOrElse { Parser.builder().build() }

        /**
         * `UnknownCustomSection.bytes` 의 **무복사** 게터. `bytes()` 는 `clone()` 을 걸므로
         * (실측: `getfield bytes:[B` → `invokevirtual "[B".clone`) dylink 페이로드가 통째로
         * 한 번 더 복사된다. 우리는 읽기만 하니 필드를 그대로 본다.
         *
         * 신뢰 lookup 이 없으면(`--add-opens` 도 `sun.misc.Unsafe` 도 없음) null 이고,
         * [from] 은 복사하는 `bytes()` 로 물러난다 — 정확성은 같고 복사 한 번이 더 붙을 뿐이다.
         */
        private val UNKNOWN_BYTES: MethodHandle? = runCatching {
            LookupUnsafe.lookupIn(UnknownCustomSection::class.java)
                .findGetter(UnknownCustomSection::class.java, "bytes", ByteArray::class.java)
        }.getOrNull()

        /**
         * [DylinkSection] 이 로드 가능한가. `is DylinkSection` **자체가 클래스를 로드**하므로
         * fallback 경로에서 그 검사에 닿으면 안 된다 — 먼저 여기서 한 번만 확인한다.
         */
        private val TYPED_AVAILABLE: Boolean =
            runCatching { DylinkSection::class.java.name; true }.getOrDefault(false)

        /** 파싱된 모듈에서 dylink 정보를 꺼낸다 ([PARSER] 로 파싱했을 때만 채워져 있다). */
        fun from(module: WasmModule): DylinkInfo? {
            val sec = module.customSection(SECTION_NAME) ?: return null
            if (TYPED_AVAILABLE && sec is DylinkSection) return sec.info   // 빠른 길 — 이미 파싱돼 있다
            if (sec is UnknownCustomSection) return parsePayload(payloadOf(sec))
            return null
        }

        /** 테스트/진단 — 어느 경로가 살아 있는가 (`"typed"` / `"unknown+share"` / `"unknown+copy"`). */
        internal val parseStrategy: String
            get() = when {
                TYPED_AVAILABLE -> "typed"
                UNKNOWN_BYTES != null -> "unknown+share"
                else -> "unknown+copy"
            }

        /** [UNKNOWN_BYTES] 가 있으면 필드를 공유하고, 없으면 복사본을 받는다. */
        private fun payloadOf(sec: UnknownCustomSection): ByteArray =
            UNKNOWN_BYTES?.let { runCatching { it.invokeExact(sec) as ByteArray }.getOrNull() } ?: sec.bytes()

        /**
         * `dylink.0` **페이로드**를 읽는다. 섹션 프레이밍(매직/섹션 헤더/이름)은 endive 파서가
         * 이미 처리했으므로 여기서는 서브섹션만 다룬다.
         *
         * 미지 **서브**섹션은 건너뛴다 — 명세가 타입 코드를 계속 늘리고 있고(현재 5종),
         * 모르는 항목 때문에 로드가 실패하면 툴체인 업그레이드마다 깨진다.
         */
        private fun parsePayload(payload: ByteArray): DylinkInfo {
            val r = Reader(payload)
            val end = payload.size

            var memorySize = 0
            var memoryAlign = 0
            var tableSize = 0
            var tableAlign = 0
            var needed = emptyList<String>()
            val weak = LinkedHashSet<Pair<String, String>>()
            val tls = LinkedHashSet<String>()

            while (r.pos < end) {
                val sub = r.u8()
                val len = r.u32()
                val subEnd = r.pos + len
                when (sub) {
                    SUB_MEM_INFO -> {
                        memorySize = r.u32(); memoryAlign = r.u32()
                        tableSize = r.u32(); tableAlign = r.u32()
                    }
                    SUB_NEEDED -> needed = List(r.u32()) { r.string() }
                    SUB_EXPORT_INFO -> repeat(r.u32()) {
                        val name = r.string()
                        if (r.u32() and SYM_TLS != 0) tls += name
                    }
                    SUB_IMPORT_INFO -> repeat(r.u32()) {
                        val mod = r.string(); val name = r.string()
                        if (r.u32() and SYM_BINDING_WEAK != 0) weak += (mod to name)
                    }
                    else -> Unit   // 미지 서브섹션 — 아래에서 통째로 스킵
                }
                r.pos = subEnd   // 서브섹션은 payload_len 이 권위 (부분 파싱해도 안전하게 복귀)
            }
            return DylinkInfo(memorySize, memoryAlign, tableSize, tableAlign, needed, weak, tls)
        }
    }

    /** `dylink.0` **페이로드** 전용 LEB128 리더. 섹션 프레이밍은 endive 파서가 이미 처리했다. */
    private class Reader(private val b: ByteArray) {
        var pos = 0

        fun u8(): Int = b[pos++].toInt() and 0xff

        fun u32(): Int {
            var result = 0
            var shift = 0
            while (true) {
                val x = u8()
                result = result or ((x and 0x7f) shl shift)
                if (x and 0x80 == 0) return result
                shift += 7
            }
        }

        fun string(): String {
            val n = u32()
            val s = String(b, pos, n, Charsets.UTF_8)
            pos += n
            return s
        }
    }
}
