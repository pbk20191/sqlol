package org.example.sqlite.core

import org.junit.jupiter.api.Disabled
import kotlin.test.Test

/**
 * **실물 서드파티 확장 프로브** — sqlite-vec v0.1.9 를 로더에 먹여 어디까지 가는지 본다.
 *
 * 여태 로더를 검증한 자산(`ext_state`/`ext_got`/`ext_thr34`/`pdata34`)은 **전부 우리가 만든 것**이라,
 * "우리가 상정한 모양의 확장은 통과한다"만 증명했다. 이 프로브가 그 갭을 잰다.
 *
 * ### 지금까지 통과한 것
 *  - `dylink.0` 파싱: `mem_size=16428 mem_align=4 table_size=47`, `needed=[libc.so]`(무시 — 정책대로
 *    libc 는 main 의 export 로 해소한다)
 *  - **GOT 해소**: `GOT.func.sqlite3_free` → main 함수, `GOT.mem.errno` → main 글로벌. 즉 **첫 실물
 *    확장이 GOT 을 요구한다** — 참고 구현 스펙을 전부 맞춘 것이 투기가 아니었다.
 *  - 메모리 import 호환성 (아래 패치 후)
 *
 * ### 남은 블로커 하나
 * `env.strtod` / `strtol` / `atoi` / `__assert_fail` / `bsearch` — sqlite 가 안 쓰는 libc 심볼이라
 * main 에 링크돼 있지 않다. 정공법은 main 을 `-Wl,-u,strtod,...` 로 재빌드하는 것이고, 그것이
 * 문서화된 정책이다. 체크인된 wasm 이 바뀌므로 별도 결정 사항.
 *
 * ### 툴체인 실측 (BUILD.md §14 의 "sdk34 threads 로 고정" 을 정정한다)
 *  - `wasm32-wasip1-threads` + `-fPIC -shared`: **libc 를 한 줄이라도 쓰면 링크 실패.**
 *    sdk34 의 threads libc.a 가 `-fPIC` 로 빌드돼 있지 않다 (`floatscan`/`intscan`/`qsort_nr`/
 *    `assert`/`__init_tls`/`__lock`/`preopens` 전부 `R_WASM_MEMORY_ADDR_*` 오류).
 *    우리 fixture 들은 libc 를 안 건드려서 여태 안 걸렸을 뿐이다.
 *  - `wasm32-wasip1`(non-threads) + `-fPIC -shared`: **성공**. `libc.so` 로 링크되어 심볼이 import 로
 *    빠지고 GOT 이 나온다. 다만 `env.memory` 를 **non-shared `[1,max]`** 로 선언해 공유 메모리 호스트가
 *    거부한다(`UnlinkableException: ... host shared: true`).
 *  - non-threads + `-matomics -mbulk-memory -Wl,--shared-memory`: `errno` 가 TLS 가 되는데 non-threads
 *    `libc.so` 는 non-TLS 로 선언 → `R_WASM_MEMORY_ADDR_TLS_SLEB cannot be used against non-TLS symbol`.
 *
 * 그래서 이 자산(`vec_probe.wasm`)은 non-threads 산출물의 **메모리 import limits 만** 바이너리 패치한
 * 것이다(`flags 0x00 min=1` → `0x03 min=1 max=32767`). wat 왕복과 달리 `dylink.0` 가 보존된다.
 *
 * **결론**: 남은 장벽은 로더가 아니라 **툴체인**이다. 로더는 스펙을 다 구현했고 실물 확장의 요구
 * (GOT 포함)를 실제로 만족시킨다.
 */
@Disabled("실물 확장 프로브 — main 재빌드(-u,libc 심볼 5종)가 선행돼야 완주한다")
class VecProbeTest {

    @Test
    fun `sqlite-vec 을 로더에 먹여 본다`() {
        JvmVfsRuntime().use { rt ->
            val wasm = javaClass.getResourceAsStream("/vec_probe.wasm").use { it!!.readBytes() }
            try {
                rt.loadExtension("vec", wasm)
                println("[vec] 로드 성공 — main 재빌드가 끝났다는 뜻이다. 이 테스트를 승격할 것")
            } catch (t: Throwable) {
                println("[vec] 막힌 지점: ${t::class.simpleName}: ${t.message}")
            }
        }
    }
}
