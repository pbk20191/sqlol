package org.example.sqlite.core.dylink

/**
 * `dylink.0` 커스텀 섹션 (wasm tool-conventions `DynamicLinking.md`).
 *
 * side module 이 로더에게 요구하는 것: 예약할 메모리/테이블 크기와 정렬, 의존 라이브러리 목록,
 * 그리고 심볼별 부가 플래그. 섹션은 **모듈의 첫 섹션**이라 전체를 훑지 않고도 side module 여부를
 * 판별할 수 있다.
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
        private const val SECTION_CUSTOM = 0
        private const val SUB_MEM_INFO = 1
        private const val SUB_NEEDED = 2
        private const val SUB_EXPORT_INFO = 3
        private const val SUB_IMPORT_INFO = 4

        /** `WASM_SYM_BINDING_WEAK` */
        private const val SYM_BINDING_WEAK = 0x01

        /** `WASM_SYM_TLS` */
        private const val SYM_TLS = 0x100

        /**
         * wasm 바이너리에서 `dylink.0` 를 읽는다. side module 이 아니면 null.
         *
         * 미지 서브섹션은 **건너뛴다** — 명세가 타입 코드를 계속 늘리고 있고(현재 5종),
         * 모르는 항목 때문에 로드가 실패하면 툴체인 업그레이드마다 깨진다.
         */
        fun parse(wasm: ByteArray): DylinkInfo? {
            val r = Reader(wasm)
            if (!r.magic()) return null
            // dylink.0 는 첫 섹션이어야 한다 — 없으면 side module 이 아니다.
            if (r.eof()) return null
            val id = r.u8()
            val size = r.u32()
            if (id != SECTION_CUSTOM) return null
            val end = r.pos + size
            if (r.string() != "dylink.0") return null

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

    /** LEB128 기반 최소 리더 — 섹션 헤더와 `dylink.0` 만 읽으면 되므로 전체 파서가 필요 없다. */
    private class Reader(private val b: ByteArray) {
        var pos = 0

        fun eof() = pos >= b.size

        fun magic(): Boolean {
            if (b.size < 8) return false
            val ok = b[0] == 0.toByte() && b[1] == 'a'.code.toByte() &&
                b[2] == 's'.code.toByte() && b[3] == 'm'.code.toByte()
            pos = 8
            return ok
        }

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
