package run.endive.wasm.types

import org.example.sqlite.core.dylink.DylinkInfo

/**
 * `dylink.0` 커스텀 섹션의 **타입드** 표현 — `Parser.builder().withCustomParsers(...)` 로 등록한다.
 *
 * 등록해 두면 파서가 이 섹션을 직접 이 타입으로 만들어 [run.endive.wasm.WasmModule] 에 담아 준다.
 * 호출부는 `module.customSection("dylink.0") as? DylinkSection` 로 **이미 파싱된 값**을 받는다 —
 * `UnknownCustomSection` 경로처럼 나중에 `bytes()`(방어적 복사)를 다시 뜯을 필요가 없다.
 *
 * ### 왜 endive 의 패키지에 있나
 * [CustomSection] 의 생성자가 **package-private** 이라 같은 패키지에서만 상속할 수 있다.
 * (Kotlin 도 같은 패키지면 Java package-private 생성자를 호출할 수 있다 — 실측 확인.)
 *
 * **트레이드오프(알고 택함)**: 우리 jar 가 `run.endive.wasm.types` 에 클래스를 실으므로 endive 의
 * wasm jar 와 **split package** 가 된다. 클래스패스에서는 문제없지만 **JPMS 모듈 경로에서는
 * 불법**이다. 이 모듈은 `module-info.java` 가 없는 평범한 jar 라 우리 쪽에서 모듈을 쪼개지는
 * 않지만, 소비자가 두 jar 를 모듈 경로에 함께 올리면 깨진다. 그 경우 [DylinkInfo] 의
 * `UnknownCustomSection` 경로로 되돌리면 된다(파싱 로직은 그쪽에 그대로 있다).
 *
 * @property info 파싱된 dylink 메타데이터
 */
internal class DylinkSection(val info: DylinkInfo) : CustomSection() {
    override fun name(): String = NAME

    companion object {
        const val NAME = "dylink.0"
    }
}
