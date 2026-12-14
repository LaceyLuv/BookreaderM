# 출시 후보 감사 — 진행 중, 2026-10-17

## 2026-12-14 · 0.8.5 후보 (코드 17)

[변경 사항 및 실기기 점검 목록](READER_0_8_5.md)과 [검증 기록](WORKLOG.md)을 따른다. 아래 이전 버전의 설치 파일과 검증 결과는 해당 버전에만 적용된다.


## 2026-11-28 최신 — `0.8.3` (code 15, Room 9) 4단계 열기·넘김 속도 최적화·R8·ART Baseline Profile 서명 Release APK 감사 완료 (공개 출시 판정: BLOCKED 유지)

- `main` 통합 소스 `fc4a72f06562601d77562fdfca2a49c446fbc917`([PR #17](https://github.com/LaceyLuv/BookreaderM/pull/17)·[PR #18](https://github.com/LaceyLuv/BookreaderM/pull/18)·[PR #19](https://github.com/LaceyLuv/BookreaderM/pull/19)·[PR #20](https://github.com/LaceyLuv/BookreaderM/pull/20), `0.8.3`/versionCode 15/Room 9 14개 테이블 유지)에서
  원격 빌드·실제 ENOSPC·R8/Baseline Profile 감사 **236/236 PASS**(`46159914914`·`46161430869`), API 26·34·36 기기 테스트 **connected 87/87 + host 8/8 PASS**(`46159914886`, 1차 시도 3/3 PASS),
  그리고 수동 서명 워크플로우 `46161754690`(아티팩트 `15269532979`, `BookreaderM-0.8.3-code15-signed.apk`, `11,084,630` bytes, `sha256:a6398fa0e35293e0bbe2561d9af4ae121e3f69287c00ab9f0c7a4ae09120b36c`)의 `scripts/audit-apk.py` 서명 필수 정적 감사·v2/v3 서명·인증서(`c86301d1...`) 일치·16KB ELF/ZIP 정렬·`r8_minified = true`·`dex_count = 1`·`assets/dexopt/baseline.prof`(`8,154` bytes)·핵심 7개 DEX 심볼·재다운로드 해시 대조까지 모두 **PASS**했다([설치 안내](INSTALLABLE_APK.md)).
- 공개 GitHub Release는 게시하지 않았으며, **공개 출시 판정은 `BLOCKED`를 유지한다.** 실제 스마트폰 업데이트 설치·실기기 체감 열기/넘김 프레임·TalkBack·16KB 실제 OS·OEM 백업·전체 corpus·공개 배포 승인은 `NOT_RUN`이다.
- 상세 근거와 보존된 중간 실패는 [작업 기록](WORKLOG.md), [QA 매트릭스](QA_MATRIX.md), [보안 검토](SECURITY.md)를 따른다. 아래 절은 이전 시점 이력이다.

## 2026-11-28 이전 — `0.8.2` (code 14, Room 9) 글자 굵기 세분화 조절 서명 Release APK 감사 완료 (공개 출시 판정: BLOCKED 유지)

- `main` 통합 소스 `3cf5558ff3914833c7e23cd14624b6b7a81a2195`([PR #15](https://github.com/LaceyLuv/BookreaderM/pull/15), `0.8.2`/versionCode 14/Room 9 14개 테이블 유지)에서
  원격 빌드·실제 ENOSPC **231/231 PASS**(`46139684473`·`46139680555`), API 26·34·36 기기 테스트 **connected 85/85 + host 8/8 PASS**(`46139684489`·`46139680540`),
  그리고 수동 서명 워크플로우 `46141382458`(아티팩트 `15262215920`, `BookreaderM-0.8.2-code14-signed.apk`, `sha256:bacd2ad3b3fe516097da3e80362eb833daa0fd259fc7d3b45fcdd428e444f830`)의 `scripts/audit-apk.py` 서명 필수 정적 감사·v2/v3 서명·인증서(`c86301d1...`) 일치·16KB ELF/ZIP 정렬·재다운로드 해시 대조까지 모두 **PASS**했다([설치 안내](INSTALLABLE_APK.md)).
- 공개 GitHub Release는 게시하지 않았으며, **공개 출시 판정은 `BLOCKED`를 유지한다.** 실제 스마트폰 업데이트 설치·실기기 성능/가변 글꼴 체감·TalkBack·16KB 실제 OS·OEM 백업·전체 corpus·공개 배포 승인은 `NOT_RUN`이다.
- 상세 근거는 [작업 기록](WORKLOG.md), [QA 매트릭스](QA_MATRIX.md), [보안 검토](SECURITY.md)를 따른다. 아래 절은 이전 시점 이력이다.

## 2026-11-28 이전 — `0.8.1` (code 13, Room 9) 집중 모드·스와이프·페이지 전환 개선 서명 Release APK 감사 완료 (공개 출시 판정: BLOCKED 유지)

- `main` 통합 소스 `75dbebebbae35f826f79ecd7dc361a40eda25c68`([PR #13](https://github.com/LaceyLuv/BookreaderM/pull/13), `0.8.1`/versionCode 13/Room 9 14개 테이블 유지)에서
  원격 빌드·실제 ENOSPC **229/229 PASS**(`46107229772`·`46107225533`), API 26·34·36 기기 테스트 **connected 83/83 + host 8/8 PASS**(`46107229837`·`46107225513`),
  그리고 수동 서명 워크플로우 `46108752293`(아티팩트 `15248324741`, `BookreaderM-0.8.1-code13-signed.apk`, `sha256:44ffe0ec36b6e97a5c101ce5662eedbce2e537e032925708a605c1be7ca0e4e6`)의 `scripts/audit-apk.py` 서명 필수 정적 감사·v2/v3 서명·인증서(`c86301d1...`) 일치·16KB ELF/ZIP 정렬·재다운로드 해시 대조까지 모두 **PASS**했다([설치 안내](INSTALLABLE_APK.md)).
- 공개 GitHub Release는 게시하지 않았으며, **공개 출시 판정은 `BLOCKED`를 유지한다.** 실제 스마트폰 업데이트 설치·실기기 성능/프레임·TalkBack·16KB 실제 OS·OEM 백업·전체 corpus·공개 배포 승인은 `NOT_RUN`이다.
- 상세 근거와 보존된 중간 실패는 [작업 기록](WORKLOG.md), [QA 매트릭스](QA_MATRIX.md), [보안 검토](SECURITY.md)를 따른다. 아래 절은 이전 시점 이력이다.

## 2026-11-28 이전 — `0.8.0` (code 12, Room 9) 서명 Release APK 생성·감사 완료 (공개 출시 판정: BLOCKED 유지)

- `main` 통합 소스 `9d17ea96a0544c5889a150ee97bfb6599044c725`(Phase 4-1·4-2 포함, `0.8.0`/versionCode 12/Room 9 14개 테이블 유지)에서
  원격 빌드·실제 ENOSPC 229/229 PASS(`46092124341`·`46096452943`), API 26·34·36 기기 테스트 connected 80/80 + host 8/8 PASS(`46092124338`·`46096452969`),
  그리고 수동 서명 워크플로우 `46098603675`(아티팩트 `15244029886`, `BookreaderM-0.8.0-code12-signed.apk`, `sha256:da04e525a2a3b9a28166f1f29d26e57fce2c7ce9e03094876e34ffd61d2ae99d`)의 `scripts/audit-apk.py` 서명 필수 정적 감사·v2/v3 서명·인증서 일치·16KB 정렬·재다운로드 해시 대조까지 모두 **PASS**했다([설치 안내](INSTALLABLE_APK.md)).
- 공개 GitHub Release는 게시하지 않았으며, **공개 출시 판정은 `BLOCKED`를 유지한다.** 실제 스마트폰 설치·대용량 백업 성능·TalkBack·16KB 실제 OS·OEM 백업·전체 corpus·공개 배포 승인은 `NOT_RUN`이다.
- 상세 근거와 미실행 항목은 [작업 기록](WORKLOG.md), [QA 매트릭스](QA_MATRIX.md), [보안 검토](SECURITY.md), [ADR 0013](adr/0013-resumable-asset-backup.md)을 따른다. 아래 절은 이전 시점 이력이다.

## 2026-11-27 최신 — 0.8.0-dev 통합 후보 상태 (출시 판정: BLOCKED 유지)

- `0.8.0-dev`(versionCode 11, Room 9, 14 테이블) 기준 검증 코드 `e8aa3c497785d7959845ee06ae0530016dddcb96`에서
  원격 빌드 222/222(PR `46005087945` · Push `46005073120`)과 API 26·34·36 기기 테스트(connected 79/79 + host 7/7, PR `46005087973` 1차 시도 3/3 · Push `46005073162` 3/3)의 원본 XML·SHA-256·강제 종료 PID 교체를 직접 대조해 통과했다.
- [PR #5](https://github.com/LaceyLuv/BookreaderM/pull/5)(UI 통합), [PR #6](https://github.com/LaceyLuv/BookreaderM/pull/6)(Issue #2 TXT 쪽수 타임아웃·`SnapshotStateObserver`·`TxtReaderToc` 경합 수정), [PR #7](https://github.com/LaceyLuv/BookreaderM/pull/7)(Compose IO 복귀 메인 스레드 고정 및 `main` 통합)이 준비 완료됐다.
- **출시 판정은 `BLOCKED`를 유지한다.** 실기기 성능·TalkBack·16KB 실제 OS·OEM 백업·전체 corpus·최신 0.8.0-dev 서명 APK/AAB 재생성 및 정적 감사·공개 배포 승인은 `NOT_RUN`이며, 마지막 전달 APK는 이전 `05ffd50`이다.
- 상세 근거와 미실행 항목은 [작업 기록](WORKLOG.md), [QA 매트릭스](QA_MATRIX.md), [보안 검토](SECURITY.md)를 따른다. 아래 절은 이전 시점 이력이다.

## 2026-10-22 현재: 검증된 소스 main 통합 및 unsigned 재생성 완료

`bb0f537`의 build 66/74/16 + 실제 ENOSPC 3, API26/34/36 각각 native 54 + 세 포맷 host 6이 모두 PASS다.
기존 `.03` 및 실제 `p179` 표시 assertion을 유지했고 ZIP digest·필수 XML·PID 교체 원본을 확인했다.
원격 main에 이력을 보존하여 반영했으며, 같은 소스로 unsigned APK/AAB 재생성·정적 감사도 PASS다.
[최종 결과·hash·원본·미완료 범위](RESUME_COMPLETION_2026-10-22.md)를 현재 기준으로 따른다.
API34의 과거 TXT 측정 재진입은 후속 두 소스에서 재발하지 않았으나 원인 미확정이다.
실기기 성능·TalkBack·16KB OS·OEM backup·전체 corpus·독립 리뷰·서명/출시 gate는 남아 있다.

아래 내용은 이전 검증 시점의 이력이다. 당시의 main 미통합·CI 대기 표시는 현재 상태가 아니다.


## 2026-10-22 현재: 환경 연결 복구, native 후속 검증

환경 연결과 Git/CI 다운로드를 실제 확인했다. `49d1a04` build 66/74/16 + ENOSPC 3 PASS.
Native는 API26/34 각각 54개 중 2 FAIL, API36 1 FAIL이며 host는 NOT_RUN이다.
probe의 기본 CSS 경로와 picker의 화면 밖 파일 탐색을 보완했다. API34 TXT 측정 재진입은 원인 미확정이다.
[현재 변경·실패 원본](NATIVE_UI_SYNCHRONIZATION.md)을 따른다. main 통합은 전체 native/host 통과 후 진행한다.
아래 절은 이전 검증 시점의 기록이다.


## 2026-10-18 최신: probe 설정 완료 신호와 picker 조회 교정

`9a96ac5` build는 66/74/16 + ENOSPC 3 PASS, 제품 EPUB/Comic 회귀는 세 API 모두 PASS다.
전체 suite는 API26 54개 중 2 FAIL, API34/36 각각 1 FAIL이며 host는 NOT_RUN이다.
추가했던 probe의 새 페이지 콜백 대기가 설정 변경 완료 신호로 부적합해 실제 textZoom/visual callback으로 교정했다.
API26 picker는 fixture 폴더 진입 후 파일 label 탐색 실패를 보완했다. 기존 전체 assertion과 54 + 6 검증 목록은 유지한다.
[변경과 원본](NATIVE_UI_SYNCHRONIZATION.md)을 따른다. main 통합은 전체 결과 확인 후 진행한다.

## 2026-10-18 최신: Native UI 비동기 경계 보완

`dc06d3e` build 원본은 66/74/16 + ENOSPC 3 PASS다. device는 API26 54개 중 2 FAIL,
API34/36 각각 54개 중 1 FAIL이며 세 API host는 NOT_RUN이다. API26의 제품 EPUB flow는 동일 viewport에서 PASS다.
새 실패는 Comic semantics 스레드 접근, SDK probe 전환, Readium 지연 위치 알림, 시스템 picker 탐색이다.
기존 assertion·54개 manifest·6개 host를 유지한 후속 변경과 원본은 [Native UI 동기화](NATIVE_UI_SYNCHRONIZATION.md)에 정리했다.
main 통합은 아직 하지 않았다. 아래 내용은 이전 시점 이력이다.

## 2026-10-18 현재 검증 상태

제품 수정 `98d7f0f`는 EPUB 검색 요청을 화면 교체 동안 보존한다.
원본 확인 결과 build는 Android 66/shared 74/EPUB 16/ENOSPC 3 PASS,
API36은 native 54 + TXT/EPUB/Comic host 6 PASS다. API26/34는 각각 native 1 FAIL이며 host는 NOT_RUN이다.
문서 조회 시점을 보완한 `1622bb6`의 build 및 API34/36 각각 native 54 + host 6은 PASS다. API26은 키보드 전후 viewport가 달라 .03 progression 비교가 실패했고, 동일 viewport에서 비교하도록 후속 테스트를 보완 중이다.
과거 artifact 접근 차단은 이번 원본 다운로드에서 해소됐으며 ZIP digest를 확인했다.
[현재 분석·원본·후속 CI](EPUB_REFLOW_NAVIGATION.md)를 우선한다. 아래 절은 이전 시점 이력이다.
main 통합과 출시 승인은 미완료다.

## 2026-10-18 최신: 설정 대기 보완 검증 및 실패 원본 접근 차단

검증 소스는 `8ca750efe07f12c5f7f0d79980868919ba9f88b7`, 현재 브랜치는 `codex/comic-product`다.
설정 테스트가 저장 완료·예상 설정·새 hostVersion·READY를 기다리며 실제 글자 크기 증가도 확인한다.
로컬 full CI **Android 66/shared 74/EPUB 16 + 실제 ENOSPC 3 PASS**, APK/test APK/lint/schema 5 PASS다.
원격 build 39100038796은 SUCCESS, device 39100038799는 **API26 FAIL / API34 FAIL / API36 SUCCESS**다.
이는 최신 job metadata이며 새 native XML의 건수/실패 원인은 아직 확인하지 못했다.
새 artifact 호스트 `productionresultssa0.blob.core.windows.net`(device),
`productionresultssa7.blob.core.windows.net`(build)의 프록시 403으로 원본 접근이 **BLOCKED_ENV**다.
두 호스트를 환경 초안에 추가했다. 환경 설정에서 검토·저장·게시한 뒤 다운로드를 다시 진행한다.

이전 `8bced5f`의 세 API 각각 **53 ordinary + 6 host PASS**는 원본 검증된 별도 성공 이력이다.
이번 실패를 이전 성공으로 덮어쓰지 않으며, 새 실패가 과거와 같은 원인이라고 단정하지 않는다.
`8ca750e` unsigned release APK/AAB 생성·APK 정적 감사 PASS, 실제 서명은 **NOT_SIGNED**다.
release 실행/물리 성능/16KB OS/TalkBack/출시 승인은 미완료다. **main 통합은 하지 않았다.**
[최신 summary](evidence/archive-resume-verified/summary-8ca750e.json),
[패키지 hash·감사](evidence/archive-resume-verified/release-8ca750e/),
[전체 검증 보고서](RESUME_VALIDATION_2026-10-18.md)를 따른다. 아래 절은 이전 시점 이력이다.

**판정: 출시 보류(BLOCKED).** 현재 버전은 내부 검증용이며 v1.0 완료/스토어 배포 승인 상태가 아니다.
사용자의 남은 계획 진행 요청에 따라 세 포맷 제품 구현과 자동 검증·패키지 준비를 진행했다.
서명키 업로드, 스토어 제출, 원격 배포는 수행하지 않았다.

## 검증 단위

- main 22526d3: EPUB 제품 통합, API36 ordinary 52/TXT host 2 PASS. 이후 문서 3940a35.
- Comic 후속 9dfb884: 세 포맷 제품 경로, 정확 EPUB anchor 보완, 목록 상태 캡처, markup/positions 한도,
  archive host 6단계 및 Android 26/34/36 검증. 원격 결과 확인 중.
- local 관련 검사: Android unit 66/shared 74/EPUB 16, APK/test APK compile 및 app/module lint PASS.
- 207d2a1/361b3f9/964f8cc native 전체 실패를 보존한다. 개별 Comic 통과와 전체 suite 통과를 구분한다.

## 패키징

14a79be에서 `:androidApp:assembleRelease :androidApp:bundleRelease`가 실제 성공했다.
c1ab039의 unsigned APK/AAB도 실제 빌드했고 [hash/서명](evidence/m10-package-audit/archive-c1ab039-artifacts.json)·[정적 감사](evidence/m10-package-audit/archive-c1ab039-release.json)를 보존했다. 이후 제품 보완 소스의 최종 패키지는 재생성 예정이다.
Gradle의 `signReleaseBundle` task 명칭만으로 서명됐다고 판단하지 않는다.
실제 apksigner/jarsigner 결과와 APK/AAB SHA256, source SHA, dependency graph를 함께 연결해야 한다.
debug 기기 테스트가 unsigned release APK의 실행 검증은 아니다. release minify/R8 사용·성능을 검증했다고 주장하지 않는다.

## 남은 출시 blocker

| 항목 | 이유 / 다음 완료 증거 |
|---|---|
| 전체 최신 native/외부 host | 강화한 exact EPUB 문단 검증 및 TXT/EPUB/Comic host 6단계의 source별 결과 확인 필요 |
| 지원 Android 매트릭스 | API26/34/36 실행 중; 나머지 OS/OEM/ABI는 대표 범위와 별도 미검증을 표시 |
| 실기기 성능/PSS/GPU | [성능 목표](PERFORMANCE.md)의 release/benchmark 30회 원자료 필요; 로컬 기기 없음 |
| 실제 16KB 실행 | APK ELF/ZIP 정렬 PASS와 구분하여 16KB OS 기기에서 세 포맷 실행 필요 |
| 실제 TalkBack/접근성 | 버튼 존재·font scale 테스트 외 읽기 순서/탐색/gesture의 물리 검증 필요 |
| backup/OEM D2D | manifest/XML 정적 제외 외 실제 OS 백업·복원 동작 확인 필요 |
| 전체 SAFE/공격 corpus | [QA](QA_MATRIX.md)의 포맷별 미실행 조합과 [보안](SECURITY.md)의 제품 host 범위 보완 필요 |
| 제품 계약 감사 | 9dfb884가 책 그리드·세 포맷 seek/메뉴·publisher style 기본값을 보완; 최신 native 결과 필요 |
| 독립 코드 리뷰 | 이번 source에 대한 새 독립 리뷰 NOT_RUN; 과거 알파 승인을 전용하지 않음 |
| 최종 배포 서명/설치/업데이트 | 사용자 승인 및 실제 서명 환경 필요; unsigned 준비와 배포를 구분 |

## 알려진 제한

암호화 없는 reflowable EPUB2/3, TXT, 정적 JPEG/PNG/WebP ZIP/CBZ만 지원한다.
DRM/FXL/RAR/CBR/animation/recursive archive는 지원하지 않는다. EPUB 전체 markup·검색 한도를 초과하면
명시적 오류이며 내용을 조용히 잘라내지 않는다. 긴 Comic은 다운샘플로 글자가 작아질 수 있다.
일반 cold start는 서재이며 Continue를 눌러 마지막 durable 위치로 이동한다.
앱 삭제/데이터 지우기는 내부 책과 기록을 지울 수 있고 앱 백업/동기화/복원 기능은 없다.

각 blocker를 실제 증거 없이 DONE으로 올리지 않는다. 최신 결과를 받으면 이 문서의 소스·패키지·판정을 갱신한다.

## 세션 종료 시 최신 발견

사용자가 2026-10-17 현재 작업까지만 정리하고 다음 세션으로 넘기도록 지시했다. 새 구현은 중단한다.
`a5a7a31` device run 39016613293은 ordinary 53개 중 52 PASS/1 FAIL이며 host 6단계는 NOT_RUN이다.
실패는 EPUB 제품 test의 `assertRenderedNear`: expected progression 0.9264910536779324,
actual 0.9565038378966562, tolerance 0.03이다. 정확 문단 표시 assertion보다 먼저 이 비교가 실패했다.
precise text locator의 복원과 progression 값 차이의 관계를 추가로 확인해야 하며 허용 오차만 넓혀 PASS를 만들지 않는다.
`9dfb884`의 최신 local full CI는 66/74/16 및 schema/lint/build PASS다.
원격 build 39017137521은 workflow SUCCESS지만 artifact 미회수이며 API26/34/36 device 39017137527은 아직 실행 중이다. 이전 c1ab039 matrix는 API26 job SUCCESS/API34·36 FAIL이며 원본 회수가 필요하다.
[전달서](SESSION_HANDOFF.md)를 먼저 읽고 재개한다.
