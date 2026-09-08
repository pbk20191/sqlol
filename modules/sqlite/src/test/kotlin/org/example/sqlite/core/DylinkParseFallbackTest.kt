package org.example.sqlite.core

import org.example.sqlite.core.dylink.DylinkInfo
import run.endive.wasm.Parser
import run.endive.wasm.types.UnknownCustomSection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `dylink.0` 파싱의 **두 경로가 같은 값을 낸다**는 것과, fallback 이 페이로드를 **복사하지 않는다**는 것.
 *
 * ### 왜 두 경로가 필요한가
 * 빠른 길은 `run.endive.wasm.types.DylinkSection` 이다 — `CustomSection` 의 생성자가
 * package-private 이라 endive 의 패키지에 둘 수밖에 없었다. 그런데 endive 가 **module path** 에 있고
 * 우리 jar 가 classpath 에 있으면 그 패키지의 소유권은 named module 로 가고 unnamed module 쪽
 * 동명 패키지 클래스는 무시된다 → `NoClassDefFoundError`. 그래서 기본 파서(`UnknownCustomSection`)
 * 경로가 배선돼 있어야 하고, 그게 **같은 값을 내는지**는 실측해야 한다.
 *
 * ### 왜 무복사인가
 * `UnknownCustomSection.bytes()` 는 `clone()` 을 건다(바이트코드 실측). 우리는 읽기만 하므로
 * [LookupUnsafe] 로 필드를 그대로 본다.
 */
class DylinkParseFallbackTest {

    private fun bytes(res: String) = javaClass.getResourceAsStream(res)!!.use { it.readBytes() }

    @Test
    fun `기본 파서 경로가 커스텀 파서 경로와 같은 DylinkInfo 를 낸다`() {
        for (res in listOf("/ext_state.wasm", "/ext_got.wasm", "/ext_thr34.wasm", "/pdata34.wasm")) {
            val wasm = bytes(res)

            val typed = DylinkInfo.from(DylinkInfo.PARSER.parse { wasm.inputStream() })
            assertNotNull(typed, "$res: 빠른 길이 dylink 를 못 읽었다 (전략=${DylinkInfo.parseStrategy})")

            // 기본 파서 = DylinkSection 이 없을 때 로더가 쓰게 되는 바로 그 파서
            val plainModule = Parser.builder().build().parse { wasm.inputStream() }
            val plain = plainModule.customSection(DylinkInfo.SECTION_NAME)
            assertTrue(plain is UnknownCustomSection, "$res: 기본 파서는 UnknownCustomSection 이어야 한다")
            val viaFallback = DylinkInfo.from(plainModule)

            assertEquals(typed, viaFallback, "$res: 두 경로의 DylinkInfo 가 다르다")
        }
    }

    @Test
    fun `fallback 은 페이로드를 복사하지 않고 공유한다`() {
        val sec = Parser.builder().build()
            .parse { bytes("/ext_got.wasm").inputStream() }
            .customSection(DylinkInfo.SECTION_NAME) as UnknownCustomSection

        val ucs = UnknownCustomSection::class.java
        println("[dylink] 파싱 전략 = ${DylinkInfo.parseStrategy}, lookup = ${LookupUnsafe.strategyFor(ucs)}")

        // 전제: bytes() 는 매번 새 배열이다 (복사한다는 증거)
        assertTrue(sec.bytes() !== sec.bytes(), "bytes() 가 복사하지 않는다면 이 최적화는 무의미하다")

        // endive 가 classpath = unnamed module 이고 우리도 거기 있으므로, 대상 패키지는 우리에게
        // 열려 있다 → 플래그 0개로 스펙 정상 경로. 여기가 "unsafe" 로 뒤집히면 JDK 24+ 에서
        // terminal-deprecation 경고가 stderr 로 나가기 시작한다는 뜻이므로 알아야 한다.
        assertEquals(
            "opened", LookupUnsafe.strategyFor(ucs),
            "endive 가 열린 모듈에 있는데도 Unsafe 로 떨어졌다 — 프로브가 다시 엉뚱한 걸 묻고 있는지 확인",
        )

        if (!LookupUnsafe.isSupported(ucs)) {
            println("[dylink] 신뢰 lookup 없음 — 복사 경로로 물러난 것이 정상이다")
            return
        }
        val get = LookupUnsafe.lookupIn(ucs)
            .findGetter(ucs, "bytes", ByteArray::class.java)
        val a = get.invokeExact(sec) as ByteArray
        val b = get.invokeExact(sec) as ByteArray
        assertSame(a, b, "필드를 직접 읽었는데 같은 배열이 아니다")
        assertTrue(a.contentEquals(sec.bytes()), "공유한 배열의 내용이 bytes() 와 달라선 안 된다")
    }
}
